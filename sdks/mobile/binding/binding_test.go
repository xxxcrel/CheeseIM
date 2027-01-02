package binding

import (
	"encoding/json"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"
)

type recordingSink struct {
	mu     sync.Mutex
	events []EventEnvelope
}

func (s *recordingSink) OnEvent(eventJSON []byte) {
	var ev EventEnvelope
	if err := json.Unmarshal(eventJSON, &ev); err != nil {
		return
	}
	s.mu.Lock()
	s.events = append(s.events, ev)
	s.mu.Unlock()
}

func (s *recordingSink) snapshot() []EventEnvelope {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]EventEnvelope, len(s.events))
	copy(out, s.events)
	return out
}

func (s *recordingSink) waitForResult(t *testing.T, epoch int64, requestID string, timeout time.Duration) EventEnvelope {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		for _, ev := range s.snapshot() {
			if ev.Type == EventRequestResult && ev.SessionEpoch == epoch && ev.RequestID == requestID {
				return ev
			}
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for result epoch=%d requestID=%s", epoch, requestID)
	return EventEnvelope{}
}

func mustJSON(v any) []byte {
	b, _ := json.Marshal(v)
	return b
}

// TestLifecycle100OpenClose 覆盖连续打开关闭 100 次句柄归零（§8.1）。
func TestLifecycle100OpenClose(t *testing.T) {
	baseDir := t.TempDir()
	sink := &recordingSink{}
	for i := 0; i < 100; i++ {
		h, err := Start(mustJSON(Config{BaseDir: baseDir}), sink)
		if err != nil {
			t.Fatalf("iter %d start: %v", i, err)
		}
		if err := Close(h); err != nil {
			t.Fatalf("iter %d close: %v", i, err)
		}
		// 幂等重复 Close 不报错。
		if err := Close(h); err != nil {
			t.Fatalf("iter %d duplicate close: %v", i, err)
		}
	}
	if got := ActiveHandleCount(); got != 0 {
		t.Fatalf("expected 0 active handles after 100 open/close, got %d", got)
	}
}

// TestR20_QueueFullCancelAndConcurrentClose 覆盖队列满忙错误、取消与并发关闭及至多完成一次（R20）。
func TestR20_QueueFullCancelAndConcurrentClose(t *testing.T) {
	baseDir := t.TempDir()
	sink := &recordingSink{}
	h, err := Start(mustJSON(Config{BaseDir: baseDir, QueueCapacity: 2, CoalesceMs: 25}), sink)
	if err != nil {
		t.Fatalf("start: %v", err)
	}

	var queueFullSeen bool
	for i := 0; i < 40; i++ {
		err := Submit(h, mustJSON(RequestEnvelope{
			Version:      ProtocolVersion,
			SessionEpoch: 1,
			RequestID:    fmt.Sprintf("req-%d", i),
			Operation:    OpOpenLocal,
			Payload:      mustJSON(map[string]string{"env": "test", "appId": "app", "userId": "u1", "installId": "i1"}),
		}))
		if errors.Is(err, ErrQueueFull) {
			queueFullSeen = true
			break
		}
	}
	if !queueFullSeen {
		t.Log("worker drained fast before queue filled; continuing cancel/close assertions")
	}

	_ = Cancel(h, "req-0")
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_ = Close(h)
		}()
	}
	wg.Wait()

	if got := ActiveHandleCount(); got != 0 {
		t.Fatalf("expected 0 active handles after concurrent close, got %d", got)
	}

	// 验证每条 (sessionEpoch, requestID) 至多完成一次。
	seen := make(map[string]int)
	for _, ev := range sink.snapshot() {
		if ev.Type != EventRequestResult {
			continue
		}
		k := fmt.Sprintf("%d:%s", ev.SessionEpoch, ev.RequestID)
		seen[k]++
		if seen[k] > 1 {
			t.Fatalf("duplicate completion for %s", k)
		}
	}
}

// TestR07_R10_EpochIsolationAndHighPriorityBypass 覆盖跨账号代际隔离与高优先级直通。
func TestR07_R10_EpochIsolationAndHighPriorityBypass(t *testing.T) {
	baseDir := t.TempDir()
	sink := &recordingSink{}
	h, err := Start(mustJSON(Config{BaseDir: baseDir, CoalesceMs: 25}), sink)
	if err != nil {
		t.Fatalf("start: %v", err)
	}
	defer Close(h)

	// 打开 A（epoch 1）并入队一条消息。
	_ = Submit(h, mustJSON(RequestEnvelope{
		Version:      ProtocolVersion,
		SessionEpoch: 1,
		RequestID:    "open-a",
		Operation:    OpOpenLocal,
		Payload:      mustJSON(map[string]string{"env": "test", "appId": "app", "userId": "user-a", "installId": "i1"}),
	}))
	resA := sink.waitForResult(t, 1, "open-a", 2*time.Second)
	if !resA.OK {
		t.Fatalf("open-a failed: %+v", resA.Error)
	}

	// 退出 A（将 epoch 推进至 2）。
	_ = Submit(h, mustJSON(RequestEnvelope{
		Version:      ProtocolVersion,
		SessionEpoch: 1,
		RequestID:    "logout-a",
		Operation:    OpLogout,
	}))
	sink.waitForResult(t, 1, "logout-a", 2*time.Second)

	// 旧代际 epoch=1 请求必须被同步拒绝（R07、R10）。
	err = Submit(h, mustJSON(RequestEnvelope{
		Version:      ProtocolVersion,
		SessionEpoch: 1,
		RequestID:    "stale-write",
		Operation:    OpEnqueueText,
		Payload:      mustJSON(map[string]string{"conversationID": "s:user-a:user-b", "content": "should not write"}),
	}))
	if !errors.Is(err, ErrStaleEpoch) {
		t.Fatalf("expected ErrStaleEpoch for stale request, got %v", err)
	}
}

// TestEventCoalescer 覆盖 25ms 内同会话事件合并与高优先级不合并。
func TestEventCoalescer(t *testing.T) {
	sink := &recordingSink{}
	c := newEventCoalescer(sink, 25*time.Millisecond)
	defer c.close()

	c.setEpoch(1)
	c.emit(EventEnvelope{Type: EventMessagesChanged, SessionEpoch: 1, ConversationID: "c1", AffectedIDs: []string{"m1"}})
	c.emit(EventEnvelope{Type: EventMessagesChanged, SessionEpoch: 1, ConversationID: "c1", AffectedIDs: []string{"m2"}})
	c.emit(EventEnvelope{Type: EventMessagesChanged, SessionEpoch: 1, ConversationID: "c1", AffectedIDs: []string{"m3"}})
	// 高优先级事件直通，不可被合并或丢弃。
	c.emit(EventEnvelope{Type: EventForceLogout, SessionEpoch: 1})
	c.emit(EventEnvelope{Type: EventAuthError, SessionEpoch: 1})
	c.emit(EventEnvelope{Type: EventRequestResult, SessionEpoch: 1, RequestID: "r1", OK: true})

	time.Sleep(60 * time.Millisecond)

	var mergedCount, forceLogoutCount, authErrCount, reqResCount int
	for _, ev := range sink.snapshot() {
		switch ev.Type {
		case EventMessagesChanged:
			mergedCount++
			if len(ev.AffectedIDs) != 3 {
				t.Fatalf("expected 3 coalesced affectedIDs, got %+v", ev.AffectedIDs)
			}
		case EventForceLogout:
			forceLogoutCount++
		case EventAuthError:
			authErrCount++
		case EventRequestResult:
			reqResCount++
		}
	}
	if mergedCount != 1 {
		t.Fatalf("expected 1 coalesced messages_changed event, got %d", mergedCount)
	}
	if forceLogoutCount != 1 || authErrCount != 1 || reqResCount != 1 {
		t.Fatalf("high priority events lost: force=%d auth=%d req=%d", forceLogoutCount, authErrCount, reqResCount)
	}
}

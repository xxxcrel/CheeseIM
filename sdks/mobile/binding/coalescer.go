package binding

import (
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"
)

// eventCoalescer 对同会话消息变更事件在窗口内合并，高优先级事件（force_logout/auth_error/request_result）直通不合并。
// 内部单 goroutine 串行调用 sink.OnEvent，确保 Close 返回前所有回调已完全退出。
type eventCoalescer struct {
	sink   EventSink
	window time.Duration

	mu      sync.Mutex
	closed  bool
	epoch   int64
	rev     atomic.Int64
	pending map[string]*EventEnvelope
	timer   *time.Timer
	highQ   chan EventEnvelope
	stopCh  chan struct{}
	doneCh  chan struct{}
}

func newEventCoalescer(sink EventSink, window time.Duration) *eventCoalescer {
	if window <= 0 {
		window = CoalesceWindowMs * time.Millisecond
	}
	c := &eventCoalescer{
		sink:    sink,
		window:  window,
		pending: make(map[string]*EventEnvelope),
		highQ:   make(chan EventEnvelope, 256),
		stopCh:  make(chan struct{}),
		doneCh:  make(chan struct{}),
	}
	go c.loop()
	return c
}

func (c *eventCoalescer) setEpoch(epoch int64) {
	c.mu.Lock()
	c.epoch = epoch
	// 切换代际时丢弃旧代际尚未冲刷的合并消息事件（R07、R10）。
	for k, ev := range c.pending {
		if ev.SessionEpoch < epoch {
			delete(c.pending, k)
		}
	}
	c.mu.Unlock()
}

func (c *eventCoalescer) emit(ev EventEnvelope) {
	ev.Version = ProtocolVersion
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return
	}
	// 非高优先级事件严格丢弃旧代际；request_result / force_logout / auth_error 不得合并丢弃。
	if !isHighPriorityEvent(ev.Type) && ev.SessionEpoch < c.epoch {
		c.mu.Unlock()
		return
	}
	ev.Revision = c.rev.Add(1)

	if isHighPriorityEvent(ev.Type) {
		c.mu.Unlock()
		c.sendHighPriority(ev)
		return
	}

	if ev.Type == EventMessagesChanged && ev.ConversationID != "" {
		if existing, ok := c.pending[ev.ConversationID]; ok {
			existing.Revision = ev.Revision
			existing.AffectedIDs = mergeUniqueStrings(existing.AffectedIDs, ev.AffectedIDs)
			if len(ev.Payload) > 0 {
				existing.Payload = ev.Payload
			}
			c.mu.Unlock()
			return
		}
		cp := ev
		c.pending[ev.ConversationID] = &cp
		if c.timer == nil {
			c.timer = time.AfterFunc(c.window, c.flush)
		}
		c.mu.Unlock()
		return
	}
	c.mu.Unlock()
	c.sendHighPriority(ev)
}

func (c *eventCoalescer) sendHighPriority(ev EventEnvelope) {
	select {
	case c.highQ <- ev:
	case <-c.stopCh:
	}
}

func (c *eventCoalescer) flush() {
	c.mu.Lock()
	c.timer = nil
	if c.closed || len(c.pending) == 0 {
		c.mu.Unlock()
		return
	}
	batch := make([]EventEnvelope, 0, len(c.pending))
	for k, ev := range c.pending {
		if ev.SessionEpoch >= c.epoch {
			batch = append(batch, *ev)
		}
		delete(c.pending, k)
	}
	c.mu.Unlock()

	for _, ev := range batch {
		c.deliver(ev)
	}
}

func (c *eventCoalescer) loop() {
	defer close(c.doneCh)
	for {
		select {
		case ev := <-c.highQ:
			c.deliver(ev)
		case <-c.stopCh:
			// 退出前尽量投递已入队的高优先级结果，确保每个等待者完成通知不丢失。
			for {
				select {
				case ev := <-c.highQ:
					c.deliver(ev)
				default:
					return
				}
			}
		}
	}
}

func (c *eventCoalescer) deliver(ev EventEnvelope) {
	if c.sink == nil {
		return
	}
	c.mu.Lock()
	currentEpoch := c.epoch
	c.mu.Unlock()
	// force_logout / request_result 允许携带对应代际，其余普通事件严格丢弃旧代际。
	if !isHighPriorityEvent(ev.Type) && ev.SessionEpoch < currentEpoch {
		return
	}
	raw, err := json.Marshal(ev)
	if err != nil {
		return
	}
	c.sink.OnEvent(raw)
}

func (c *eventCoalescer) close() {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		<-c.doneCh
		return
	}
	c.closed = true
	if c.timer != nil {
		c.timer.Stop()
		c.timer = nil
	}
	c.pending = make(map[string]*EventEnvelope)
	close(c.stopCh)
	c.mu.Unlock()
	<-c.doneCh
}

func mergeUniqueStrings(a, b []string) []string {
	if len(b) == 0 {
		return a
	}
	seen := make(map[string]struct{}, len(a)+len(b))
	out := make([]string, 0, len(a)+len(b))
	for _, s := range a {
		if _, ok := seen[s]; !ok {
			seen[s] = struct{}{}
			out = append(out, s)
		}
	}
	for _, s := range b {
		if _, ok := seen[s]; !ok {
			seen[s] = struct{}{}
			out = append(out, s)
		}
	}
	return out
}

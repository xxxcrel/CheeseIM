package sync

import (
	"context"
	"errors"
	"fmt"
	"reflect"
	"testing"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestSyncerHandleRealtimeReturnsMergedMessagesAfterGapRepair(t *testing.T) {
	store := NewMemoryStore()
	store.SetMessages("s:user-1:user-2", []sdktypes.Message{
		{Sequence: 1, SenderID: "user-1", ReceiverID: "user-2", ChatType: 1, Content: []byte("one")},
	})
	puller := &fakePuller{
		pulled: []sdktypes.PulledConversationMessages{
			{
				ConversationID: "s:user-1:user-2",
				Messages: []sdktypes.Message{
					{Sequence: 2, SenderID: "user-2", ReceiverID: "user-1", ChatType: 1, Content: []byte("two")},
				},
			},
		},
	}
	syncer := NewSyncer(store, puller, func(string) int64 { return 1 }, func(string, int64) {})

	result, err := syncer.HandleRealtime(context.Background(), sdktypes.Message{
		Sequence:   3,
		SenderID:   "user-2",
		ReceiverID: "user-1",
		ChatType:   1,
		Content:    []byte("three"),
	})
	if err != nil {
		t.Fatalf("HandleRealtime() error = %v", err)
	}

	if !result.Repaired {
		t.Fatal("HandleRealtime() Repaired = false, want true")
	}
	if result.ConversationID != "s:user-1:user-2" {
		t.Fatalf("ConversationID = %q", result.ConversationID)
	}
	if len(result.Messages) != 3 {
		t.Fatalf("messages = %#v", result.Messages)
	}
	for i, want := range []int64{1, 2, 3} {
		if result.Messages[i].Sequence != want {
			t.Fatalf("messages[%d].Sequence = %d, want %d", i, result.Messages[i].Sequence, want)
		}
	}
}

func TestSyncerEmptyStoreLiveSeq101ThenOpenCatchesUp1To100WithHoles(t *testing.T) {
	const convID = "s:user-1:user-2"
	store := NewMemoryStore()
	// 服务端只保留合法非空洞 seq（故意缺少 13 与 77），每次拉取上限 35 条以触发多页补拉。
	holes := map[int64]bool{13: true, 77: true}
	server := make(map[int64]sdktypes.Message, 100)
	for seq := int64(1); seq <= 100; seq++ {
		if holes[seq] {
			continue
		}
		server[seq] = sdktypes.Message{
			Sequence:    seq,
			ServerMsgID: fmt.Sprintf("srv-%d", seq),
			SenderID:    "user-2",
			ReceiverID:  "user-1",
			ChatType:    1,
			Content:     []byte(fmt.Sprintf("msg-%d", seq)),
		}
	}
	puller := &pagedFakePuller{server: server, maxPerPage: 35}
	var syncedMax int64
	syncer := NewSyncer(store, puller, func(string) int64 { return 100 }, func(_ string, seq int64) { syncedMax = seq })

	// 空库先到实时消息 seq=101：RecordRealtime 不触发网络请求，仅记录 [101,101]。
	rec := syncer.RecordRealtime(convID, sdktypes.Message{
		Sequence:    101,
		ServerMsgID: "srv-101",
		SenderID:    "user-2",
		ReceiverID:  "user-1",
		ChatType:    1,
		Content:     []byte("msg-101"),
	})
	if puller.calls != 0 {
		t.Fatalf("RecordRealtime triggered %d pull calls, want 0", puller.calls)
	}
	if rec.GapBegin != 0 || rec.GapEnd != 0 {
		t.Fatalf("unexpected immediate gap on empty store: [%d,%d]", rec.GapBegin, rec.GapEnd)
	}

	msgs, err := syncer.OpenConversation(context.Background(), convID, 120)
	if err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}
	if puller.calls < 3 {
		t.Fatalf("expected multi-page catch-up (>=3 calls), got %d", puller.calls)
	}
	// 1..100 共 98 条有效消息 + live 101 = 99 条。
	if len(msgs) != 99 {
		t.Fatalf("len(msgs) = %d, want 99", len(msgs))
	}
	covered, _ := store.GetCoveredRanges(convID)
	wantCovered := []imsync.SeqInterval{{Start: 1, End: 101}}
	if !reflect.DeepEqual(covered, wantCovered) {
		t.Fatalf("covered = %#v, want %#v", covered, wantCovered)
	}
	if syncedMax != 101 {
		t.Fatalf("syncedMax = %d, want 101", syncedMax)
	}
}

func TestSyncerRepairGapPartialFailurePreservesUncoveredRange(t *testing.T) {
	const convID = "s:user-1:user-2"
	store := NewMemoryStore()
	server := make(map[int64]sdktypes.Message, 80)
	for seq := int64(1); seq <= 80; seq++ {
		server[seq] = sdktypes.Message{
			Sequence:    seq,
			ServerMsgID: fmt.Sprintf("srv-%d", seq),
			SenderID:    "user-2",
			ReceiverID:  "user-1",
			ChatType:    1,
			Content:     []byte("x"),
		}
	}
	puller := &pagedFakePuller{server: server, maxPerPage: 30, failOnCall: 2}
	syncer := NewSyncer(store, puller, func(string) int64 { return 80 }, nil)

	_, _, err := syncer.RepairGap(context.Background(), convID, 1, 80)
	if err == nil {
		t.Fatal("expected partial failure on page 2")
	}
	coveredAfterFail, _ := store.GetCoveredRanges(convID)
	wantPartial := []imsync.SeqInterval{{Start: 1, End: 30}}
	if !reflect.DeepEqual(coveredAfterFail, wantPartial) {
		t.Fatalf("covered after partial fail = %#v, want %#v", coveredAfterFail, wantPartial)
	}

	// 清除故障后重跑，能够从未覆盖区间 [31, 80] 收敛完成。
	puller.failOnCall = 0
	msgs, res, err := syncer.RepairGap(context.Background(), convID, 1, 80)
	if err != nil {
		t.Fatalf("retry RepairGap() error = %v", err)
	}
	if !res.Completed || len(msgs) != 80 {
		t.Fatalf("completed=%v len(msgs)=%d, want true and 80", res.Completed, len(msgs))
	}
}

type fakePuller struct {
	pulled []sdktypes.PulledConversationMessages
}

func (f *fakePuller) PullMessages(context.Context, []sdktypes.SeqRange, int64) ([]sdktypes.PulledConversationMessages, error) {
	return f.pulled, nil
}

type pagedFakePuller struct {
	server     map[int64]sdktypes.Message
	maxPerPage int
	failOnCall int
	calls      int
}

func (p *pagedFakePuller) PullMessages(_ context.Context, ranges []sdktypes.SeqRange, limit int64) ([]sdktypes.PulledConversationMessages, error) {
	p.calls++
	if p.failOnCall > 0 && p.calls == p.failOnCall {
		return nil, errors.New("injected page failure")
	}
	pageCap := p.maxPerPage
	if int(limit) > 0 && (pageCap <= 0 || int(limit) < pageCap) {
		pageCap = int(limit)
	}
	out := make([]sdktypes.PulledConversationMessages, 0, len(ranges))
	for _, r := range ranges {
		var page []sdktypes.Message
		completed := true
		var endSeq int64
		for seq := r.BeginSeq; seq <= r.EndSeq; seq++ {
			msg, ok := p.server[seq]
			if !ok {
				continue
			}
			if len(page) == pageCap {
				completed = false
				break
			}
			page = append(page, msg)
			endSeq = seq
		}
		if completed {
			endSeq = r.EndSeq
		}
		out = append(out, sdktypes.PulledConversationMessages{
			ConversationID: r.ConversationID,
			Messages:       page,
			EndSeq:         endSeq,
			Completed:      completed,
		})
	}
	return out, nil
}

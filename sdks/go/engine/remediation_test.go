package engine

import (
	"context"
	"fmt"
	"testing"
	"time"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type refreshingFakeSDK struct {
	*fakeSDK
	maxSeqSnapshots []sdktypes.ReadSnapshot
	pullCalls       []sdktypes.SeqRange
}

func (r *refreshingFakeSDK) GetConversationMaxSeqs(_ context.Context) ([]sdktypes.ReadSnapshot, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := append([]sdktypes.ReadSnapshot(nil), r.maxSeqSnapshots...)
	for _, snap := range out {
		if snap.MaxSeq > r.serverMaxSeq[snap.ConversationID] {
			r.serverMaxSeq[snap.ConversationID] = snap.MaxSeq
		}
	}
	return out, nil
}

func (r *refreshingFakeSDK) PullMessages(ctx context.Context, ranges []sdktypes.SeqRange, limit int64) ([]sdktypes.PulledConversationMessages, error) {
	r.mu.Lock()
	r.pullCalls = append(r.pullCalls, ranges...)
	r.mu.Unlock()
	return r.fakeSDK.PullMessages(ctx, ranges, limit)
}

func TestEngineOverflowRecoversTailMessageWithNoSubsequentSeq(t *testing.T) {
	base := newFakeSDK("u1")
	base.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: "s:u1:u2", Title: "u2"}},
		MaxSeqs:       map[string]int64{"s:u1:u2": 5},
	}
	base.serverMaxSeq["s:u1:u2"] = 5
	base.pulledByRange["s:u1:u2"] = []sdktypes.Message{
		{Sequence: 5, ServerMsgID: "srv-5", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("m5"), SendTime: 500},
		{Sequence: 6, ServerMsgID: "srv-6", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("tail-6"), SendTime: 600},
	}
	sdk := &refreshingFakeSDK{
		fakeSDK: base,
		maxSeqSnapshots: []sdktypes.ReadSnapshot{
			{ConversationID: "s:u1:u2", MaxSeq: 6},
		},
	}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.Login(context.Background(), "u1", "assertion"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}
	// 先落盘 seq=5，此后 seq=6 在队列溢出时丢失且没有 seq=7 到达。
	eng.handleRealtimeMessage("s:u1:u2", sdktypes.Message{
		Sequence: 5, ServerMsgID: "srv-5", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("m5"), SendTime: 500,
	})

	// 触发显式 EventKindOverflow，验证通过 GetConversationMaxSeqs + PullMessages 恢复尾消息 seq=6。
	sdk.events <- sdktypes.Event{Kind: sdktypes.EventKindOverflow, DroppedCount: 1}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		msgs, _ := memStore.ListMessages("s:u1:u2", 0, 20)
		if len(msgs) == 2 && msgs[1].Sequence == 6 && msgs[1].Content == "tail-6" {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	msgs, _ := memStore.ListMessages("s:u1:u2", 0, 20)
	t.Fatalf("tail message seq=6 not recovered after EventKindOverflow, local msgs = %+v", msgs)
}

func TestEngineEmptyStoreLiveSeq101ThenOpenConversationCatchesUp1To100(t *testing.T) {
	base := newFakeSDK("u1")
	base.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: "s:u1:u2", Title: "u2"}},
		MaxSeqs:       map[string]int64{"s:u1:u2": 100},
	}
	base.serverMaxSeq["s:u1:u2"] = 100
	history := make([]sdktypes.Message, 0, 100)
	for seq := int64(1); seq <= 100; seq++ {
		history = append(history, sdktypes.Message{
			Sequence:    seq,
			ServerMsgID: fmt.Sprintf("srv-%d", seq),
			SenderID:    "u2",
			ReceiverID:  "u1",
			ChatType:    1,
			Content:     []byte("hist"),
			SendTime:    seq * 10,
		})
	}
	base.pulledByRange["s:u1:u2"] = history
	sdk := &refreshingFakeSDK{fakeSDK: base}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.Login(context.Background(), "u1", "assertion"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}

	// 空库 + bootstrap maxSeq=100 后，先收到实时 seq=101。
	eng.handleRealtimeMessage("s:u1:u2", sdktypes.Message{
		Sequence: 101, ServerMsgID: "srv-101", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("live-101"), SendTime: 1010,
	})
	coveredAfterLive, _ := memStore.GetCoveredRanges("s:u1:u2")
	if len(coveredAfterLive) != 1 || coveredAfterLive[0] != (imsync.SeqInterval{Start: 101, End: 101}) {
		t.Fatalf("covered after live 101 = %+v, want [{101 101}]", coveredAfterLive)
	}

	// 打开会话，必须补拉 1..100（不能因 localMax=101 被误判为已同步）。
	msgs, err := eng.OpenConversation(context.Background(), "s:u1:u2", 120)
	if err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}
	if len(msgs) != 101 || msgs[0].Sequence != 1 || msgs[100].Sequence != 101 {
		t.Fatalf("OpenConversation() returned %d msgs (first=%d last=%d), want 101 msgs [1..101]",
			len(msgs), msgs[0].Sequence, msgs[len(msgs)-1].Sequence)
	}
	coveredAfterOpen, _ := memStore.GetCoveredRanges("s:u1:u2")
	if len(coveredAfterOpen) != 1 || coveredAfterOpen[0] != (imsync.SeqInterval{Start: 1, End: 101}) {
		t.Fatalf("covered after open = %+v, want [{1 101}]", coveredAfterOpen)
	}
}

func TestEngineOfflineControlFiltersSelfEventsAndPreservesPeerWatermarksAcrossFullSync(t *testing.T) {
	sdk := newFakeSDK("u1")
	sdk.controlPages[0] = sdktypes.ControlEventSyncResult{
		Events: []sdktypes.ControlEvent{
			{
				Type: sdktypes.ControlEventReadAdvanced,
				Read: &sdktypes.ReadUpdate{ConversationID: "s:u1:u2", ReaderID: "u1", ReadSeq: 99}, // 自身已读，不得污染对端水位
			},
			{
				Type: sdktypes.ControlEventReadAdvanced,
				Read: &sdktypes.ReadUpdate{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 7},
			},
			{
				Type:     sdktypes.ControlEventDeliveryAdvanced,
				Delivery: &sdktypes.DeliveryUpdate{ConversationID: "s:u1:u2", RecipientID: "u1", DeliveredSeq: 99}, // 自身送达，不得污染对端水位
			},
			{
				Type:     sdktypes.ControlEventDeliveryAdvanced,
				Delivery: &sdktypes.DeliveryUpdate{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 9},
			},
		},
		NextCursor: 15,
		HasMore:    false,
	}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.Login(context.Background(), "u1", "assertion"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}

	// 全量会话同步删除会话后重新收到原消息，独立持久化控制水位仍必须生效。
	_ = memStore.DeleteConversation("s:u1:u2")
	saved, err := memStore.UpsertMessages("s:u1:u2", []MessageRecord{
		{ConversationID: "s:u1:u2", Sequence: 7, ServerMsgID: "m7", Self: true, Content: "read-me"},
		{ConversationID: "s:u1:u2", Sequence: 9, ServerMsgID: "m9", Self: true, Content: "deliver-me"},
		{ConversationID: "s:u1:u2", Sequence: 10, ServerMsgID: "m10", Self: true, Content: "sent-only", DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted)},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq=7 state = %q, want read", saved[0].DeliveryState)
	}
	if saved[1].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq=9 state = %q, want delivered", saved[1].DeliveryState)
	}
	if saved[2].DeliveryState != string(sdktypes.MessageDeliveryBrokerAccepted) {
		t.Fatalf("seq=10 state = %q, want broker_accepted (self control events must not corrupt peer watermark)", saved[2].DeliveryState)
	}
}

func TestEngineLogoutNeverDeadlocksWhenEventsFull(t *testing.T) {
	sdk := newFakeSDK("u1")
	eng := New(sdk, Config{EventBufferSize: 2})
	if _, err := eng.Login(context.Background(), "u1", "assertion"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}
	for i := 0; i < 100; i++ {
		eng.emit(Event{Kind: EventConversationUpdated, ConversationID: "s:u1:u2"})
	}
	done := make(chan error, 1)
	go func() {
		done <- eng.Logout()
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Logout() error = %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Engine.Logout() deadlocked when Events() channel was full and unread")
	}
}

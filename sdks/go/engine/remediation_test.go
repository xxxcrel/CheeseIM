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

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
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

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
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

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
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
	if saved[2].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("seq=10 state = %q, want committed (self control events must not corrupt peer watermark)", saved[2].DeliveryState)
	}
}

func TestMemoryStoreMergesCommittedStateAcrossSendAckAndChatRecv(t *testing.T) {
	store := NewMemoryStore()
	convID := "s:u1:u2"

	// 1. 正常顺序：sending -> CHAT_SEND_ACK (broker_accepted) -> CHAT_RECV 回显 (committed)
	if _, err := store.UpsertMessages(convID, []MessageRecord{{
		ID:            "cli-1",
		ConversationID: convID,
		ClientMsgID:   "cli-1",
		SenderID:      "u1",
		Self:          true,
		Content:       "hello",
		DeliveryState: string(sdktypes.MessageDeliverySending),
	}}); err != nil {
		t.Fatalf("UpsertMessages(sending) error = %v", err)
	}
	acked, ok, err := store.ApplySendAck("cli-1", "srv-1")
	if err != nil || !ok {
		t.Fatalf("ApplySendAck() ok=%v err=%v", ok, err)
	}
	if acked.DeliveryState != string(sdktypes.MessageDeliveryBrokerAccepted) {
		t.Fatalf("after ApplySendAck state = %q, want broker_accepted", acked.DeliveryState)
	}
	committed, err := store.UpsertMessages(convID, []MessageRecord{{
		ID:            "srv-1",
		ConversationID: convID,
		Sequence:      12,
		ClientMsgID:   "cli-1",
		ServerMsgID:   "srv-1",
		SenderID:      "u1",
		Self:          true,
		Content:       "hello",
		DeliveryState: string(sdktypes.MessageDeliveryCommitted),
	}})
	if err != nil {
		t.Fatalf("UpsertMessages(committed) error = %v", err)
	}
	if committed[0].DeliveryState != string(sdktypes.MessageDeliveryCommitted) || committed[0].Sequence != 12 {
		t.Fatalf("after CHAT_RECV echo got %+v, want committed seq=12", committed[0])
	}

	// 2. 乱序到达：CHAT_RECV 回显先于 CHAT_SEND_ACK 到达，ApplySendAck 不得回退为 broker_accepted
	if _, err := store.UpsertMessages(convID, []MessageRecord{
		{
			ID:            "cli-2",
			ConversationID: convID,
			ClientMsgID:   "cli-2",
			SenderID:      "u1",
			Self:          true,
			Content:       "early-echo",
			DeliveryState: string(sdktypes.MessageDeliverySending),
		},
		{
			ID:            "srv-2",
			ConversationID: convID,
			Sequence:      15,
			ServerMsgID:   "srv-2",
			SenderID:      "u1",
			Self:          true,
			Content:       "early-echo",
			DeliveryState: string(sdktypes.MessageDeliveryCommitted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages(out-of-order) error = %v", err)
	}
	mergedAck, ok, err := store.ApplySendAck("cli-2", "srv-2")
	if err != nil || !ok {
		t.Fatalf("ApplySendAck(out-of-order) ok=%v err=%v", ok, err)
	}
	if mergedAck.Sequence != 15 || mergedAck.DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("out-of-order ApplySendAck got %+v, want committed seq=15", mergedAck)
	}
}

func TestMemoryStoreKeepsDistinctSendersWithSameClientMsgID(t *testing.T) {
	store := NewMemoryStore()
	convID := "g:team-1"

	// 成员 u2 与自己 u1 在同一群聊使用了相同的 clientMsgId="same-cid"，严禁互相覆盖。
	if _, err := store.UpsertMessages(convID, []MessageRecord{
		{
			ID:             "srv-peer-1",
			ConversationID: convID,
			Sequence:       10,
			ClientMsgID:    "same-cid",
			ServerMsgID:    "srv-peer-1",
			SenderID:       "u2",
			Self:           false,
			Content:        "from peer",
		},
		{
			ID:             "same-cid",
			ConversationID: convID,
			ClientMsgID:    "same-cid",
			SenderID:       "u1",
			Self:           true,
			Content:        "from self",
			DeliveryState:  string(sdktypes.MessageDeliverySending),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	// CHAT_SEND_ACK 必须只命中己方消息，不得覆写 u2 的 serverMsgId。
	acked, ok, err := store.ApplySendAck("same-cid", "srv-self-1")
	if err != nil || !ok {
		t.Fatalf("ApplySendAck() ok=%v err=%v", ok, err)
	}
	if !acked.Self || acked.ServerMsgID != "srv-self-1" {
		t.Fatalf("ApplySendAck() matched wrong message: %+v", acked)
	}

	// 服务端回显己方消息后，两条消息均应保留。
	if _, err := store.UpsertMessages(convID, []MessageRecord{{
		ID:             "srv-self-1",
		ConversationID: convID,
		Sequence:       11,
		ClientMsgID:    "same-cid",
		ServerMsgID:    "srv-self-1",
		SenderID:       "u1",
		Self:           true,
		Content:        "from self",
		DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
	}}); err != nil {
		t.Fatalf("UpsertMessages(self echo) error = %v", err)
	}

	msgs, err := store.ListMessages(convID, 0, 10)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(msgs) != 2 {
		t.Fatalf("ListMessages() len = %d, want 2 (distinct senders must not collide): %+v", len(msgs), msgs)
	}
	if msgs[0].ServerMsgID != "srv-peer-1" || msgs[0].SenderID != "u2" {
		t.Fatalf("msgs[0] = %+v, want peer u2 srv-peer-1", msgs[0])
	}
	if msgs[1].ServerMsgID != "srv-self-1" || msgs[1].SenderID != "u1" || msgs[1].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("msgs[1] = %+v, want self u1 srv-self-1 committed", msgs[1])
	}
}

func TestEngineLogoutNeverDeadlocksWhenEventsFull(t *testing.T) {
	sdk := newFakeSDK("u1")
	eng := New(sdk, Config{EventBufferSize: 2})
	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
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

func TestEngineRestartMultiPageAndRealtimeGapInterleaving(t *testing.T) {
	const convID = "s:u1:u2"
	sharedStore := NewMemoryStore()

	buildHistory := func(maxSeq int64) []sdktypes.Message {
		out := make([]sdktypes.Message, 0, maxSeq)
		for seq := int64(1); seq <= maxSeq; seq++ {
			out = append(out, sdktypes.Message{
				Sequence:    seq,
				ServerMsgID: fmt.Sprintf("srv-%d", seq),
				SenderID:    "u2",
				ReceiverID:  "u1",
				ChatType:    1,
				Content:     []byte(fmt.Sprintf("msg-%d", seq)),
				SendTime:    seq * 100,
			})
		}
		return out
	}

	// 第一次会话：打开最新 5 条 [6..10]，再向上翻页 [1..5]。
	sdk1 := newFakeSDK("u1")
	sdk1.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 10},
	}
	sdk1.serverMaxSeq[convID] = 10
	sdk1.pulledByRange[convID] = buildHistory(10)

	eng1 := New(sdk1, Config{
		StoreFactory: func(string) (Store, error) { return sharedStore, nil },
	})
	if _, err := eng1.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("first Login() error = %v", err)
	}
	latest, err := eng1.OpenConversation(context.Background(), convID, 5)
	if err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}
	if len(latest) != 5 || latest[0].Sequence != 6 || latest[4].Sequence != 10 {
		t.Fatalf("initial window = %+v, want [6..10]", latest)
	}
	older, err := eng1.LoadOlderMessages(context.Background(), convID, 6, 5)
	if err != nil {
		t.Fatalf("LoadOlderMessages() error = %v", err)
	}
	if len(older) != 5 || older[0].Sequence != 1 || older[4].Sequence != 5 {
		t.Fatalf("older page = %+v, want [1..5]", older)
	}
	if err := eng1.Logout(); err != nil {
		t.Fatalf("Logout() error = %v", err)
	}

	// 模拟进程重启：复用同一 Store 重新登录，随后跳号实时到达 seq=14，要求补齐 11..13 并将 [11,12,13,14] 一并推送给 UI。
	sdk2 := newFakeSDK("u1")
	sdk2.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 13},
	}
	sdk2.serverMaxSeq[convID] = 13
	sdk2.pulledByRange[convID] = buildHistory(13)

	eng2 := New(sdk2, Config{
		StoreFactory: func(string) (Store, error) { return sharedStore, nil },
	})
	defer eng2.Logout()

	if _, err := eng2.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("second Login() error = %v", err)
	}
	// 清空登录阶段事件。
	drain := true
	for drain {
		select {
		case <-eng2.Events():
		default:
			drain = false
		}
	}

	sdk2.events <- sdktypes.Event{
		Kind:           sdktypes.EventKindRealtime,
		ConversationID: convID,
		Message: &sdktypes.Message{
			Sequence:    14,
			ServerMsgID: "srv-14",
			SenderID:    "u2",
			ReceiverID:  "u1",
			ChatType:    1,
			Content:     []byte("msg-14"),
			SendTime:    1400,
		},
	}

	var emittedSeqs []int64
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && len(emittedSeqs) == 0 {
		select {
		case ev := <-eng2.Events():
			if ev.Kind == EventMessagesUpserted && ev.ConversationID == convID {
				for _, m := range ev.Messages {
					emittedSeqs = append(emittedSeqs, m.Sequence)
				}
			}
		case <-time.After(10 * time.Millisecond):
		}
	}
	if len(emittedSeqs) != 4 || emittedSeqs[0] != 11 || emittedSeqs[3] != 14 {
		t.Fatalf("emitted seqs after realtime gap repair = %v, want [11 12 13 14]", emittedSeqs)
	}

	allMsgs, err := eng2.Messages(convID, 0, 20)
	if err != nil {
		t.Fatalf("Messages() error = %v", err)
	}
	if len(allMsgs) != 14 || allMsgs[0].Sequence != 1 || allMsgs[13].Sequence != 14 {
		t.Fatalf("persisted msgs after restart+multipage+realtime = %d [%d..%d], want 14 [1..14]",
			len(allMsgs), allMsgs[0].Sequence, allMsgs[len(allMsgs)-1].Sequence)
	}
	covered, _ := sharedStore.GetCoveredRanges(convID)
	if len(covered) != 1 || covered[0] != (imsync.SeqInterval{Start: 1, End: 14}) {
		t.Fatalf("covered ranges = %+v, want [{1 14}]", covered)
	}
}

func TestEnginePeerReadReconcilesPendingSentMessageSeq(t *testing.T) {
	const convID = "s:u1:u2"
	sdk := newFakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 1},
	}
	sdk.serverMaxSeq[convID] = 1
	sdk.pulledByRange[convID] = []sdktypes.Message{
		{Sequence: 1, ServerMsgID: "srv-1", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("hi"), SendTime: 1000},
	}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{StoreFactory: func(string) (Store, error) { return memStore, nil }})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}
	if _, err := eng.OpenConversation(context.Background(), convID, 20); err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}

	sent, err := eng.SendText(convID, "hello-peer")
	if err != nil {
		t.Fatalf("SendText() error = %v", err)
	}
	eng.handleSendAck(sdktypes.SendAck{ClientMsgID: sent.ClientMsgID, ServerMsgID: "srv-2"})

	// 模拟服务端已为该发送消息分配 seq=2，但发件端尚未收到新消息；此时对端点击聊天上报 readSeq=2。
	sdk.pulledByRange[convID] = append(sdk.pulledByRange[convID], sdktypes.Message{
		Sequence:    2,
		ClientMsgID: sent.ClientMsgID,
		ServerMsgID: "srv-2",
		SenderID:    "u1",
		ReceiverID:  "u2",
		ChatType:    1,
		Content:     []byte("hello-peer"),
		SendTime:    2000,
	})

	eng.handleReadUpdate(sdktypes.ReadUpdate{
		ConversationID: convID,
		ReaderID:       "u2",
		ReadSeq:        2,
		UpdatedAt:      2500,
	})

	msgs, err := eng.Messages(convID, 0, 20)
	if err != nil {
		t.Fatalf("Messages() error = %v", err)
	}
	if len(msgs) != 2 {
		t.Fatalf("len(msgs) = %d, want 2: %+v", len(msgs), msgs)
	}
	if msgs[1].Sequence != 2 || msgs[1].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("sent msg after peer read = (seq=%d, state=%q), want (seq=2, state=read)", msgs[1].Sequence, msgs[1].DeliveryState)
	}
}

func TestEnginePeerReadRetriesWhenHistoryLagsWithoutPoisoningCoverage(t *testing.T) {
	const convID = "s:u1:u2"
	sdk := newFakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 1},
	}
	sdk.serverMaxSeq[convID] = 1
	sdk.pulledByRange[convID] = []sdktypes.Message{
		{Sequence: 1, ServerMsgID: "srv-1", SenderID: "u2", ReceiverID: "u1", ChatType: 1, Content: []byte("hi"), SendTime: 1000},
	}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{StoreFactory: func(string) (Store, error) { return memStore, nil }})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}
	if _, err := eng.OpenConversation(context.Background(), convID, 20); err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}

	sent, err := eng.SendText(convID, "async-history-msg")
	if err != nil {
		t.Fatalf("SendText() error = %v", err)
	}
	eng.handleSendAck(sdktypes.SendAck{ClientMsgID: sent.ClientMsgID, ServerMsgID: "srv-2"})

	// 第一次对端已读到达时，Mongo 历史尚未落盘（pulledByRange 仍只有 seq=1）。
	eng.handleReadUpdate(sdktypes.ReadUpdate{
		ConversationID: convID,
		ReaderID:       "u2",
		ReadSeq:        2,
		UpdatedAt:      2500,
	})

	// 覆盖区间不得被空结果污染为 [1..2]
	covered, _ := memStore.GetCoveredRanges(convID)
	if len(covered) != 1 || covered[0] != (imsync.SeqInterval{Start: 1, End: 1}) {
		t.Fatalf("covered ranges after lagging pull = %+v, want [{1 1}]", covered)
	}

	// 模拟 40ms 后 HistoryEventListener 完成落盘，后台短退避重试必须自动回填 seq=2 并标记 read。
	time.Sleep(40 * time.Millisecond)
	sdk.mu.Lock()
	sdk.pulledByRange[convID] = append(sdk.pulledByRange[convID], sdktypes.Message{
		Sequence:    2,
		ClientMsgID: sent.ClientMsgID,
		ServerMsgID: "srv-2",
		SenderID:    "u1",
		ReceiverID:  "u2",
		ChatType:    1,
		Content:     []byte("async-history-msg"),
		SendTime:    2000,
	})
	sdk.mu.Unlock()

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		msgs, _ := eng.Messages(convID, 0, 20)
		if len(msgs) == 2 && msgs[1].Sequence == 2 && msgs[1].DeliveryState == string(sdktypes.MessageDeliveryRead) {
			return
		}
		time.Sleep(30 * time.Millisecond)
	}
	msgs, _ := eng.Messages(convID, 0, 20)
	t.Fatalf("expected async history retry to reconcile seq=2 read, got %+v", msgs)
}

func TestReconnectDiscoversViewlessSuperGroupFromWatermarksAndPullsLastMessage(t *testing.T) {
	superConvID := "g:mega-100k"
	sdk := newFakeSDK("member-100000")
	// 超级群无持久化 UserConversation 行，因此 Conversations 与 Full 增量同步均不含该会话，
	// 仅通过 MaxSeqs / ReadSnapshots 暴露已授权水位。
	sdk.bootstrap = sdktypes.BootstrapData{
		Groups: []sdktypes.Group{
			{GroupID: "mega-100k", GroupName: "Mega Super Group"},
		},
		Conversations: nil,
		MaxSeqs:       map[string]int64{superConvID: 1},
		ReadSnapshots: map[string]sdktypes.ReadSnapshot{
			superConvID: {ConversationID: superConvID, ReadSeq: 0, MaxSeq: 1, UnreadCount: 1},
		},
	}
	sdk.syncConvResult = sdktypes.ConversationSyncResult{
		Full: true,
		ConversationSyncCursor: sdktypes.ConversationSyncCursor{
			VersionID: "v1",
			Version:   1,
		},
	}
	sdk.serverMaxSeq[superConvID] = 1
	sdk.pulledByRange[superConvID] = []sdktypes.Message{
		{
			Sequence:    1,
			ClientMsgID: "c-mega-1",
			ServerMsgID: "srv-mega-1",
			SenderID:    "member-1",
			GroupID:     "mega-100k",
			ChatType:    2,
			Content:     []byte("only-last-message"),
			SendTime:    1000,
		},
	}

	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "token-super"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	conv, ok, err := memStore.GetConversation(superConvID)
	if err != nil || !ok {
		t.Fatalf("expected viewless super group %s in store after Full sync, ok=%v err=%v", superConvID, ok, err)
	}
	if conv.ServerMaxSeq != 1 || conv.UnreadCount != 1 {
		t.Fatalf("super group record = %+v, want ServerMaxSeq=1 UnreadCount=1", conv)
	}
	if conv.Title != "Mega Super Group" {
		t.Fatalf("super group title = %q, want %q", conv.Title, "Mega Super Group")
	}

	pulled, err := eng.OpenConversation(context.Background(), superConvID, 20)
	if err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}
	if len(pulled) != 1 || pulled[0].ServerMsgID != "srv-mega-1" {
		t.Fatalf("pulled super group messages = %+v, want [srv-mega-1]", pulled)
	}
}

func TestEngineOnlineMessageSendRejectedConvergesWithoutPersistingControlFrame(t *testing.T) {
	const convID = "g:group1"
	sdk := newFakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Group 1"}},
		MaxSeqs:       map[string]int64{convID: 5},
	}
	sdk.serverMaxSeq[convID] = 5

	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	// 先落盘一条对端消息（与己方消息共用同一 clientMsgId，用于校验跨发送方隔离）及一条已受理的己方消息。
	_, err := memStore.UpsertMessages(convID, []MessageRecord{
		{
			ID:             "srv-peer-5",
			ConversationID: convID,
			Sequence:       5,
			ClientMsgID:    "cmsg_shared",
			ServerMsgID:    "srv-peer-5",
			SenderID:       "u2",
			Self:           false,
			ContentType:    sdktypes.ContentTypeText,
			Content:        "peer msg",
			SendTime:       1000,
			Status:         sdktypes.MessageStatusDelivered,
		},
		{
			ID:             "cmsg_shared",
			ConversationID: convID,
			Sequence:       0,
			ClientMsgID:    "cmsg_shared",
			ServerMsgID:    "smsg_1",
			SenderID:       "u1",
			Self:           true,
			ContentType:    sdktypes.ContentTypeText,
			Content:        "self msg",
			SendTime:       2000,
			Status:         sdktypes.MessageStatusAccepted,
			DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
		},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if err := memStore.SaveCoveredRanges(convID, []imsync.SeqInterval{{Start: 1, End: 5}}); err != nil {
		t.Fatalf("SaveCoveredRanges() error = %v", err)
	}
	sdk.UpdateSyncedMaxSeq(convID, 5)

	// 清空登录阶段事件。
	for len(eng.Events()) > 0 {
		<-eng.Events()
	}

	// 收到在线 CHAT_RECV (ContentType=7004)，即使外层 conversationID 为空或携带非零 seq，也必须按 JSON payload 收敛且不推进 syncedMaxSeq。
	payload := `{"conversationId":"g:group1","serverMsgId":"smsg_1","clientMsgId":"cmsg_shared","senderId":"u1","code":1103,"permission":"NOT_MEMBER","reason":"not a member","rejectedAt":1735368000000}`
	eng.handleRealtimeMessage("", sdktypes.Message{
		Sequence:    99,
		ServerMsgID: "ctrl-frame-7004",
		SenderID:    "system",
		ChatType:    3,
		ContentType: sdktypes.ContentTypeMessageSendRejected,
		Content:     []byte(payload),
		SendTime:    1735368000000,
	})

	msgs, err := memStore.ListMessages(convID, 0, 20)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(msgs) != 2 {
		t.Fatalf("len(msgs) = %d, want 2 (7004 frame must not be persisted as chat message): %+v", len(msgs), msgs)
	}
	var peerMsg, selfMsg *MessageRecord
	for i := range msgs {
		if msgs[i].ContentType == sdktypes.ContentTypeMessageSendRejected {
			t.Fatalf("7004 control frame persisted into chat history: %+v", msgs[i])
		}
		if msgs[i].SenderID == "u2" {
			peerMsg = &msgs[i]
		} else if msgs[i].SenderID == "u1" {
			selfMsg = &msgs[i]
		}
	}
	if peerMsg == nil || peerMsg.DeliveryState == string(sdktypes.MessageDeliveryFailed) || peerMsg.Status == sdktypes.MessageStatusFailed {
		t.Fatalf("peer message with same clientMsgId must not be touched: %+v", peerMsg)
	}
	if selfMsg == nil ||
		selfMsg.DeliveryState != string(sdktypes.MessageDeliveryFailed) ||
		selfMsg.Status != sdktypes.MessageStatusFailed ||
		selfMsg.ErrorCode != 1103 ||
		selfMsg.ErrorReason != "not a member" {
		t.Fatalf("self message = %+v, want failed status=4 code=1103 reason='not a member'", selfMsg)
	}
	if got := sdk.GetSyncedMaxSeq(convID); got != 5 {
		t.Fatalf("syncedMaxSeq = %d, want 5 (must not advance on 7004 frame)", got)
	}
	if len(sdk.ackCalls) != 0 {
		t.Fatalf("delivery ack calls = %+v, want none for 7004 control frame", sdk.ackCalls)
	}

	// 验证发射了 UI 刷新事件与结构化拒收事件。
	var sawUpsert, sawRejected bool
	for len(eng.Events()) > 0 {
		ev := <-eng.Events()
		if ev.Kind == EventMessagesUpserted && ev.ConversationID == convID && len(ev.Messages) == 1 && ev.Messages[0].DeliveryState == string(sdktypes.MessageDeliveryFailed) {
			sawUpsert = true
		}
		if ev.Kind == EventMessageSendRejected && ev.ConversationID == convID && ev.SendRejected != nil && ev.SendRejected.Code == 1103 {
			sawRejected = true
		}
	}
	if !sawUpsert || !sawRejected {
		t.Fatalf("expected EventMessagesUpserted(%v) and EventMessageSendRejected(%v)", sawUpsert, sawRejected)
	}
}

func TestEngineOfflineControlEventMessageSendRejectedConvergesIdempotently(t *testing.T) {
	const convID = "g:group1"
	memStore := NewMemoryStore()
	_, err := memStore.UpsertMessages(convID, []MessageRecord{{
		ID:             "cmsg_offline",
		ConversationID: convID,
		Sequence:       0,
		ClientMsgID:    "cmsg_offline",
		ServerMsgID:    "smsg_offline",
		SenderID:       "u1",
		Self:           true,
		ContentType:    sdktypes.ContentTypeText,
		Content:        "pending offline",
		SendTime:       1000,
		Status:         sdktypes.MessageStatusAccepted,
		DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
	}})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	sdk := newFakeSDK("u1")
	sdk.controlPages[0] = sdktypes.ControlEventSyncResult{
		Events: []sdktypes.ControlEvent{
			{
				EventID:        "ev-rej-1",
				Cursor:         10,
				ConversationID: convID,
				Type:           sdktypes.ControlEventMessageSendRejected,
				SendRejected: &sdktypes.MessageSendRejectedUpdate{
					ConversationID: convID,
					ServerMsgID:    "smsg_offline",
					ClientMsgID:    "cmsg_offline",
					SenderID:       "u1",
					Code:           1103,
					Permission:     "NOT_MEMBER",
					Reason:         "kicked from group",
					RejectedAt:     1735368000000,
				},
			},
			// 重复投递同一控制事件，验证幂等。
			{
				EventID:        "ev-rej-2",
				Cursor:         11,
				ConversationID: convID,
				Type:           sdktypes.ControlEventMessageSendRejected,
				SendRejected: &sdktypes.MessageSendRejectedUpdate{
					ConversationID: convID,
					ServerMsgID:    "smsg_offline",
					ClientMsgID:    "cmsg_offline",
					SenderID:       "u1",
					Code:           1103,
					Permission:     "NOT_MEMBER",
					Reason:         "kicked from group",
					RejectedAt:     1735368000000,
				},
			},
		},
		NextCursor: 11,
		HasMore:    false,
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	msgs, err := memStore.ListMessages(convID, 0, 10)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(msgs) != 1 {
		t.Fatalf("len(msgs) = %d, want 1: %+v", len(msgs), msgs)
	}
	if msgs[0].DeliveryState != string(sdktypes.MessageDeliveryFailed) ||
		msgs[0].Status != sdktypes.MessageStatusFailed ||
		msgs[0].ErrorCode != 1103 ||
		msgs[0].ErrorReason != "kicked from group" {
		t.Fatalf("offline rejected msg = %+v, want failed status=4 code=1103", msgs[0])
	}
	cursor, _ := memStore.GetControlEventCursor()
	if cursor != 11 {
		t.Fatalf("controlEventCursor = %d, want 11", cursor)
	}
}

func TestEngineMessageSendRejectedNeverDowngradesCommittedMessage(t *testing.T) {
	const convID = "g:group1"
	memStore := NewMemoryStore()
	_, err := memStore.UpsertMessages(convID, []MessageRecord{{
		ID:             "smsg_committed",
		ConversationID: convID,
		Sequence:       42,
		ClientMsgID:    "cmsg_committed",
		ServerMsgID:    "smsg_committed",
		SenderID:       "u1",
		Self:           true,
		ContentType:    sdktypes.ContentTypeText,
		Content:        "already committed",
		SendTime:       1000,
		Status:         sdktypes.MessageStatusDelivered,
		DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
	}})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	sdk := newFakeSDK("u1")
	sdk.controlPages[0] = sdktypes.ControlEventSyncResult{
		Events: []sdktypes.ControlEvent{{
			EventID:        "ev-stale-rej",
			Cursor:         20,
			ConversationID: convID,
			Type:           sdktypes.ControlEventMessageSendRejected,
			SendRejected: &sdktypes.MessageSendRejectedUpdate{
				ConversationID: convID,
				ServerMsgID:    "smsg_committed",
				ClientMsgID:    "cmsg_committed",
				SenderID:       "u1",
				Code:           1103,
				Permission:     "NOT_MEMBER",
				Reason:         "stale rejection",
				RejectedAt:     1735368000000,
			},
		}},
		NextCursor: 20,
		HasMore:    false,
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	// 再叠加一次在线 7004 过时拒收通知，同样不得降级。
	eng.handleRealtimeMessage(convID, sdktypes.Message{
		ContentType: sdktypes.ContentTypeMessageSendRejected,
		Content:     []byte(`{"conversationId":"g:group1","serverMsgId":"smsg_committed","clientMsgId":"cmsg_committed","senderId":"u1","code":1103,"permission":"NOT_MEMBER","reason":"stale online","rejectedAt":1735368000000}`),
	})

	msgs, err := memStore.ListMessages(convID, 0, 10)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(msgs) != 1 || msgs[0].Sequence != 42 || msgs[0].DeliveryState != string(sdktypes.MessageDeliveryCommitted) || msgs[0].Status == sdktypes.MessageStatusFailed {
		t.Fatalf("committed msg must not be downgraded by stale rejection: %+v", msgs)
	}
}

func TestEngineReconnectRecoversPeerDeliveredSeqFromReadSnapshotsWithoutOnlineDeliveryNotify(t *testing.T) {
	const convID = "s:u1:u2"
	memStore := NewMemoryStore()
	sdk := newFakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 12},
		ReadSnapshots: map[string]sdktypes.ReadSnapshot{
			convID: {ConversationID: convID, ReadSeq: 10, MaxSeq: 12, UnreadCount: 0, PeerDeliveredSeq: 0},
		},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	// 本地已有两条已定序自发消息（seq=11, seq=12），发送方随后离线，期间对端签收了 seq=11（无在线 CHAT_DELIVERY、无 DELIVERY_ADVANCED Outbox）。
	if _, err := memStore.UpsertMessages(convID, []MessageRecord{
		{
			ID:             "srv-11",
			ConversationID: convID,
			Sequence:       11,
			ClientMsgID:    "cli-11",
			ServerMsgID:    "srv-11",
			SenderID:       "u1",
			Self:           true,
			ContentType:    sdktypes.ContentTypeText,
			Content:        "offline-11",
			SendTime:       1100,
			Status:         sdktypes.MessageStatusAccepted,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
		{
			ID:             "srv-12",
			ConversationID: convID,
			Sequence:       12,
			ClientMsgID:    "cli-12",
			ServerMsgID:    "srv-12",
			SenderID:       "u1",
			Self:           true,
			ContentType:    sdktypes.ContentTypeText,
			Content:        "offline-12",
			SendTime:       1200,
			Status:         sdktypes.MessageStatusAccepted,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	// 重连：SyncConversations 返回 Full=true（模拟会话全量刷新不含 peerDeliveredSeq），ReadSnapshots 返回 PeerDeliveredSeq=11。
	sdk.mu.Lock()
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 12},
		ReadSnapshots: map[string]sdktypes.ReadSnapshot{
			convID: {ConversationID: convID, ReadSeq: 12, MaxSeq: 12, UnreadCount: 0, PeerDeliveredSeq: 11},
		},
	}
	sdk.syncConvResult = sdktypes.ConversationSyncResult{
		Full:   true,
		Update: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		ConversationSyncCursor: sdktypes.ConversationSyncCursor{
			VersionID: "v1",
			Version:   2,
		},
	}
	sdk.mu.Unlock()

	if _, err := eng.Reconnect(context.Background()); err != nil {
		t.Fatalf("Reconnect() error = %v", err)
	}

	conv, ok, err := memStore.GetConversation(convID)
	if err != nil || !ok {
		t.Fatalf("GetConversation() ok=%v err=%v", ok, err)
	}
	if conv.PeerDeliveredSeq != 11 {
		t.Fatalf("conv.PeerDeliveredSeq = %d, want 11", conv.PeerDeliveredSeq)
	}

	msgs, err := memStore.ListMessages(convID, 0, 10)
	if err != nil || len(msgs) != 2 {
		t.Fatalf("ListMessages() = %+v, err=%v", msgs, err)
	}
	if msgs[0].Sequence != 11 || msgs[0].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("msg seq=11 = %+v, want delivered", msgs[0])
	}
	if msgs[1].Sequence != 12 || msgs[1].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("msg seq=12 = %+v, want committed", msgs[1])
	}

	// 单调性保护：后续重连若返回较低 PeerDeliveredSeq=5，不得回退会话水位与已送达消息态。
	sdk.mu.Lock()
	sdk.bootstrap.ReadSnapshots = map[string]sdktypes.ReadSnapshot{
		convID: {ConversationID: convID, ReadSeq: 12, MaxSeq: 12, UnreadCount: 0, PeerDeliveredSeq: 5},
	}
	sdk.mu.Unlock()
	if _, err := eng.Reconnect(context.Background()); err != nil {
		t.Fatalf("second Reconnect() error = %v", err)
	}
	convAfter, _, _ := memStore.GetConversation(convID)
	if convAfter.PeerDeliveredSeq != 11 {
		t.Fatalf("conv.PeerDeliveredSeq regressed to %d, want 11", convAfter.PeerDeliveredSeq)
	}
}

package engine

import (
	"context"
	"sync"
	"testing"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type r4FakeSDK struct {
	*fakeSDK
	mu                sync.Mutex
	mutationPages     map[string][]sdktypes.MessageMutationSyncResult
	mutationCalls     []sdktypes.MessageMutationSyncCursor
	sendStatusByConv  map[string]sdktypes.PendingSendStatusResponse
	sendStatusCalls   [][]string
}

func newR4FakeSDK(userID string) *r4FakeSDK {
	return &r4FakeSDK{
		fakeSDK:          newFakeSDK(userID),
		mutationPages:    make(map[string][]sdktypes.MessageMutationSyncResult),
		sendStatusByConv: make(map[string]sdktypes.PendingSendStatusResponse),
	}
}

func (f *r4FakeSDK) SyncConversationMutations(
	_ context.Context,
	conversationID string,
	cursor sdktypes.MessageMutationSyncCursor,
	_ int,
) (sdktypes.MessageMutationSyncResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.mutationCalls = append(f.mutationCalls, cursor)
	pages := f.mutationPages[conversationID]
	if len(pages) == 0 {
		return sdktypes.MessageMutationSyncResult{}, nil
	}
	res := pages[0]
	f.mutationPages[conversationID] = pages[1:]
	return res, nil
}

func (f *r4FakeSDK) CheckPendingSendStatus(
	_ context.Context,
	conversationID string,
	clientMsgIDs []string,
) (sdktypes.PendingSendStatusResponse, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	copied := append([]string(nil), clientMsgIDs...)
	f.sendStatusCalls = append(f.sendStatusCalls, copied)
	if resp, ok := f.sendStatusByConv[conversationID]; ok {
		return resp, nil
	}
	return sdktypes.PendingSendStatusResponse{ConversationID: conversationID}, nil
}

func TestEngineOpenConversationSyncsMutationsWhenMaxSeqUnchanged(t *testing.T) {
	convID := "s:u1:u2"
	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 10},
	}
	sdk.serverMaxSeq[convID] = 10

	store := NewMemoryStore()
	_, _ = store.UpsertMessages(convID, []MessageRecord{{
		ID:             "srv-10",
		ConversationID: convID,
		Sequence:       10,
		ServerMsgID:    "srv-10",
		SenderID:       "u2",
		Content:        "secret",
		SendTime:       1000,
	}})

	sdk.mutationPages[convID] = []sdktypes.MessageMutationSyncResult{
		{
			Mutations: []sdktypes.MessageMutation{{
				MutationID:      "mut-1",
				ConversationID:  convID,
				ServerMsgID:     "srv-10",
				OperatorUserID:  "u2",
				OperatorName:    "Bob",
				RevokedAt:       2000,
				MutationVersion: 1,
			}},
			NextCreatedAt:  2000,
			NextMutationID: "mut-1",
			HasMore:        false,
		},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	msgs, err := eng.OpenConversation(context.Background(), convID, 50)
	if err != nil {
		t.Fatalf("OpenConversation() error = %v", err)
	}
	if len(msgs) != 1 || !msgs[0].Revoked || msgs[0].Content != RevokedPlaceholder {
		t.Fatalf("expected revoked message, got %+v", msgs)
	}
	cursor, err := store.GetMutationCursor(convID)
	if err != nil {
		t.Fatalf("GetMutationCursor() error = %v", err)
	}
	if cursor.AfterCreatedAt != 2000 || cursor.AfterMutationID != "mut-1" {
		t.Fatalf("unexpected mutation cursor = %+v", cursor)
	}
}

func TestEngineRevokeTombstoneInterceptsDelayedOriginalMessage(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
	}
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	// 撤回先到达
	eng.handleRevokeUpdate(sdktypes.RevokeUpdate{
		ConversationID:  convID,
		ServerMsgID:     "srv-77",
		OperatorUserID:  "u2",
		OperatorName:    "Bob",
		RevokedAt:       7700,
		MutationVersion: 2,
	})

	// 原消息随后到达
	eng.handleRealtimeMessage(convID, sdktypes.Message{
		Sequence:    77,
		ServerMsgID: "srv-77",
		ClientMsgID: "c-77",
		SenderID:    "u2",
		ReceiverID:  "u1",
		ContentType: 101,
		ChatType:    1,
		Content:     []byte("delayed secret"),
		SendTime:    7000,
	})

	msgs, err := store.ListMessages(convID, 0, 20)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(msgs) != 1 || !msgs[0].Revoked || msgs[0].Content != RevokedPlaceholder {
		t.Fatalf("delayed message was not hidden by tombstone: %+v", msgs)
	}
}

func TestEngineReconnectReconcilesPendingSendStatus(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	_ = store.UpsertConversations([]ConversationRecord{{ConversationID: convID, Title: "u2"}})
	_, _ = store.UpsertMessages(convID, []MessageRecord{
		{ID: "c-rej", ConversationID: convID, ClientMsgID: "c-rej", ServerMsgID: "s-rej", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted), Status: sdktypes.MessageStatusAccepted, Content: "rejected"},
		{ID: "c-com", ConversationID: convID, ClientMsgID: "c-com", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted), Status: sdktypes.MessageStatusAccepted, Content: "committed"},
		{ID: "c-pen", ConversationID: convID, ClientMsgID: "c-pen", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted), Status: sdktypes.MessageStatusAccepted, Content: "pending"},
	})

	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
	}
	sdk.sendStatusByConv[convID] = sdktypes.PendingSendStatusResponse{
		ConversationID: convID,
		Items: []sdktypes.PendingSendStatusItem{
			{ClientMsgID: "c-rej", Status: sdktypes.PendingSendStatusRejected, ServerMsgID: "s-rej", ErrorCode: 2001, RejectedAt: 9000},
			{ClientMsgID: "c-com", Status: sdktypes.PendingSendStatusCommitted, ServerMsgID: "s-com", Seq: 42},
			{ClientMsgID: "c-pen", Status: sdktypes.PendingSendStatusPending},
		},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	msgs, err := store.ListMessages(convID, 0, 20)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	byClient := make(map[string]MessageRecord, len(msgs))
	for _, m := range msgs {
		byClient[m.ClientMsgID] = m
	}

	if got := byClient["c-rej"]; got.DeliveryState != string(sdktypes.MessageDeliveryFailed) || got.ErrorCode != 2001 {
		t.Fatalf("expected c-rej failed with 2001, got %+v", got)
	}
	if got := byClient["c-com"]; got.DeliveryState != string(sdktypes.MessageDeliveryCommitted) || got.ServerMsgID != "s-com" || got.Sequence != 42 {
		t.Fatalf("expected c-com committed seq=42, got %+v", got)
	}
	if got := byClient["c-pen"]; got.DeliveryState != string(sdktypes.MessageDeliveryBrokerAccepted) {
		t.Fatalf("expected c-pen still broker_accepted, got %+v", got)
	}
}

func TestEngineRecoversPeerReadSeqFromReadSnapshotsMonotonically(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	_, _ = store.UpsertMessages(convID, []MessageRecord{
		{ID: "srv-8", ConversationID: convID, Sequence: 8, ServerMsgID: "srv-8", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryCommitted), Content: "m8"},
		{ID: "srv-9", ConversationID: convID, Sequence: 9, ServerMsgID: "srv-9", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryCommitted), Content: "m9"},
	})

	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
		MaxSeqs:       map[string]int64{convID: 10},
		ReadSnapshots: map[string]sdktypes.ReadSnapshot{
			convID: {ConversationID: convID, MaxSeq: 10, PeerDeliveredSeq: 9, PeerReadSeq: 8},
		},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	conv, ok, err := store.GetConversation(convID)
	if err != nil || !ok {
		t.Fatalf("GetConversation() ok=%v err=%v", ok, err)
	}
	if conv.PeerReadSeq != 8 || conv.PeerDeliveredSeq != 9 {
		t.Fatalf("unexpected watermarks: %+v", conv)
	}
	msgs, _ := store.ListMessages(convID, 0, 20)
	if msgs[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("expected seq=8 read, got %+v", msgs[0])
	}
	if msgs[1].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("expected seq=9 delivered, got %+v", msgs[1])
	}

	// 单调合并：旧快照 peerReadSeq=3 不得回退水位 8。
	if err := eng.mergeWatermarkConversations(store, nil, map[string]sdktypes.ReadSnapshot{
		convID: {ConversationID: convID, MaxSeq: 10, PeerReadSeq: 3},
	}); err != nil {
		t.Fatalf("mergeWatermarkConversations() error = %v", err)
	}
	conv, _, _ = store.GetConversation(convID)
	if conv.PeerReadSeq != 8 {
		t.Fatalf("peerReadSeq regressed to %d, want 8", conv.PeerReadSeq)
	}
}

func TestEngineReconcilePendingSendStatusChunksOver100(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	_ = store.UpsertConversations([]ConversationRecord{{ConversationID: convID, Title: "u2"}})
	msgs := make([]MessageRecord, 0, 125)
	for i := 0; i < 125; i++ {
		id := "c-" + string(rune('a'+(i%26))) + "-" + string(rune('0'+(i/26)))
		msgs = append(msgs, MessageRecord{
			ID:             id,
			ConversationID: convID,
			ClientMsgID:    id,
			SenderID:       "u1",
			Self:           true,
			DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
			Status:         sdktypes.MessageStatusAccepted,
			Content:        "pending",
			SendTime:       int64(i + 1),
		})
	}
	_, _ = store.UpsertMessages(convID, msgs)

	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	sdk.mu.Lock()
	calls := append([][]string(nil), sdk.sendStatusCalls...)
	sdk.mu.Unlock()
	if len(calls) != 2 || len(calls[0]) != 100 || len(calls[1]) != 25 {
		t.Fatalf("expected chunks [100, 25], got %d chunks: %v", len(calls), func() []int {
			out := make([]int, len(calls))
			for i, c := range calls {
				out[i] = len(c)
			}
			return out
		}())
	}
}

func TestEngineReconcilePendingSendStatusDoesNotAdvanceSyncedMaxSeqOverGap(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	_ = store.UpsertConversations([]ConversationRecord{{ConversationID: convID, Title: "u2"}})
	// 本地已连续覆盖 [1..10]
	_, _ = recordCoveredSeq(store, convID, 1)
	if err := store.SaveCoveredRanges(convID, append(mustCovered(t, store, convID), mustInterval(1, 10))); err != nil {
		t.Fatalf("SaveCoveredRanges() error = %v", err)
	}
	_, _ = store.UpsertMessages(convID, []MessageRecord{
		{ID: "c-42", ConversationID: convID, ClientMsgID: "c-42", SenderID: "u1", Self: true, DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted), Status: sdktypes.MessageStatusAccepted, Content: "gap-commit"},
	})

	sdk := newR4FakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "u2"}},
	}
	sdk.sendStatusByConv[convID] = sdktypes.PendingSendStatusResponse{
		ConversationID: convID,
		Items: []sdktypes.PendingSendStatusItem{
			{ClientMsgID: "c-42", Status: sdktypes.PendingSendStatusCommitted, ServerMsgID: "s-42", Seq: 42},
		},
	}

	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "tok-u1"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}

	if got := sdk.GetSyncedMaxSeq(convID); got != 10 {
		t.Fatalf("syncedMaxSeq jumped over gap to %d, want 10", got)
	}
}

func mustCovered(t *testing.T, store *MemoryStore, convID string) []imsync.SeqInterval {
	t.Helper()
	ranges, err := store.GetCoveredRanges(convID)
	if err != nil {
		t.Fatalf("GetCoveredRanges() error = %v", err)
	}
	return ranges
}

func mustInterval(begin, end int64) imsync.SeqInterval {
	return imsync.SeqInterval{Start: begin, End: end}
}

func TestEngineSetMutationCursorIsMonotonic(t *testing.T) {
	convID := "s:u1:u2"
	store := NewMemoryStore()
	eng := New(newR4FakeSDK("u1"), Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
	})
	if err := eng.ensureUserStore("u1"); err != nil {
		t.Fatalf("ensureUserStore() error = %v", err)
	}
	eng.setMutationCursor(store, convID, sdktypes.MessageMutationSyncCursor{AfterCreatedAt: 200, AfterMutationID: "m-2"})
	eng.setMutationCursor(store, convID, sdktypes.MessageMutationSyncCursor{AfterCreatedAt: 150, AfterMutationID: "m-9"})
	eng.setMutationCursor(store, convID, sdktypes.MessageMutationSyncCursor{AfterCreatedAt: 200, AfterMutationID: "m-1"})

	got, err := store.GetMutationCursor(convID)
	if err != nil {
		t.Fatalf("GetMutationCursor() error = %v", err)
	}
	if got.AfterCreatedAt != 200 || got.AfterMutationID != "m-2" {
		t.Fatalf("mutation cursor regressed: %+v", got)
	}
	if err := store.SetMutationCursor(convID, sdktypes.MessageMutationSyncCursor{AfterCreatedAt: 200, AfterMutationID: "m-3"}); err != nil {
		t.Fatalf("SetMutationCursor() error = %v", err)
	}
	got, _ = store.GetMutationCursor(convID)
	if got.AfterMutationID != "m-3" {
		t.Fatalf("expected m-3, got %+v", got)
	}
}

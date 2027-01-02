package engine

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type failingMutationCursorStore struct {
	*MemoryStore
	failErr error
}

func (s *failingMutationCursorStore) SetMutationCursor(string, sdktypes.MessageMutationSyncCursor) error {
	return s.failErr
}

type batchRecordingSendStatusSDK struct {
	*fakeSDK
	batches []int
}

func (b *batchRecordingSendStatusSDK) CheckPendingSendStatus(_ context.Context, conversationID string, clientMsgIDs []string) (sdktypes.PendingSendStatusResponse, error) {
	b.batches = append(b.batches, len(clientMsgIDs))
	items := make([]sdktypes.PendingSendStatusItem, 0, len(clientMsgIDs))
	for idx, id := range clientMsgIDs {
		switch idx {
		case 0:
			items = append(items, sdktypes.PendingSendStatusItem{
				ClientMsgID: id,
				Status:      sdktypes.PendingSendStatusCommitted,
				ServerMsgID: "srv-" + id,
				Seq:         int64(len(b.batches)*100 + idx + 1),
			})
		case 1:
			items = append(items, sdktypes.PendingSendStatusItem{
				ClientMsgID: id,
				Status:      sdktypes.PendingSendStatusRejected,
				ErrorCode:   4003,
			})
		default:
			items = append(items, sdktypes.PendingSendStatusItem{
				ClientMsgID: id,
				Status:      sdktypes.PendingSendStatusPending,
			})
		}
	}
	return sdktypes.PendingSendStatusResponse{
		ConversationID: conversationID,
		Items:          items,
	}, nil
}

type fakeMutationSDK struct {
	*fakeSDK
	calls int
}

func (m *fakeMutationSDK) SyncConversationMutations(_ context.Context, _ string, _ sdktypes.MessageMutationSyncCursor, _ int) (sdktypes.MessageMutationSyncResult, error) {
	m.calls++
	return sdktypes.MessageMutationSyncResult{
		Mutations:      []sdktypes.MessageMutation{{MutationID: "m-1", ServerMsgID: "srv-1", MutationVersion: 1}},
		NextCreatedAt:  1000,
		NextMutationID: "m-1",
		HasMore:        true,
	}, nil
}

func TestOpenLocalAllowsReadAndOfflineEnqueueWithoutNetwork(t *testing.T) {
	sdk := newFakeSDK("u1")
	store := NewMemoryStore()
	_ = store.UpsertConversations([]ConversationRecord{{
		ConversationID: "s:u1:u2",
		Title:          "Bob",
		ServerMaxSeq:   10,
		UnreadCount:    3,
	}})
	eng := New(sdk, Config{StoreFactory: func(string) (Store, error) { return store, nil }})

	if err := eng.OpenLocal("u1"); err != nil {
		t.Fatalf("OpenLocal() error = %v", err)
	}
	if got := eng.Session().State; got != ConnectionDisconnected {
		t.Fatalf("state = %s, want %s", got, ConnectionDisconnected)
	}
	convs, err := eng.Conversations()
	if err != nil || len(convs) != 1 || convs[0].Title != "Bob" {
		t.Fatalf("Conversations() = %+v, err = %v", convs, err)
	}
	if _, err := eng.SendText("s:u1:u2", "hi"); !errors.Is(err, ErrOfflineLocalOnly) {
		t.Fatalf("expected ErrOfflineLocalOnly on SendText, got %v", err)
	}
	if err := eng.MarkRead(context.Background(), "s:u1:u2", 5); !errors.Is(err, ErrOfflineLocalOnly) {
		t.Fatalf("expected ErrOfflineLocalOnly on MarkRead, got %v", err)
	}
	if err := eng.RevokeMessage("s:u1:u2", "srv-1", ""); !errors.Is(err, ErrOfflineLocalOnly) {
		t.Fatalf("expected ErrOfflineLocalOnly on RevokeMessage, got %v", err)
	}
	if err := eng.SendTyping("s:u1:u2", sdktypes.TypingActionStart); !errors.Is(err, ErrOfflineLocalOnly) {
		t.Fatalf("expected ErrOfflineLocalOnly on SendTyping, got %v", err)
	}

	msg, err := eng.EnqueueText(context.Background(), "s:u1:u2", "offline hello", "intent-1")
	if err != nil {
		t.Fatalf("EnqueueText() error = %v", err)
	}
	if len(msg.ClientMsgID) != 16 {
		t.Fatalf("ClientMsgID len = %d, want 16 (%q)", len(msg.ClientMsgID), msg.ClientMsgID)
	}
	if msg.DeliveryState != string(OutboxQueued) {
		t.Fatalf("DeliveryState = %q, want %q", msg.DeliveryState, OutboxQueued)
	}
	// 相同 intentID 与正文幂等返回同一条记录。
	dup, err := eng.EnqueueText(context.Background(), "s:u1:u2", "offline hello", "intent-1")
	if err != nil {
		t.Fatalf("duplicate EnqueueText() error = %v", err)
	}
	if dup.ClientMsgID != msg.ClientMsgID {
		t.Fatalf("expected same ClientMsgID for same intentID, got %q vs %q", dup.ClientMsgID, msg.ClientMsgID)
	}
	// 相同 intentID 不同正文必须拒绝复用。
	if _, err := eng.EnqueueText(context.Background(), "s:u1:u2", "different text", "intent-1"); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("expected ErrInvalidArgument for conflicting intentID payload, got %v", err)
	}
	// 超过 16 KiB 正文拒绝。
	tooLarge := strings.Repeat("a", maxTextMessageBytes+1)
	if _, err := eng.EnqueueText(context.Background(), "s:u1:u2", tooLarge, "intent-big"); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("expected ErrInvalidArgument for >16KiB text, got %v", err)
	}
	// 非法 UTF-8 正文拒绝。
	if _, err := eng.EnqueueText(context.Background(), "s:u1:u2", string([]byte{0xff, 0xfe}), "intent-utf8"); !errors.Is(err, ErrInvalidArgument) {
		t.Fatalf("expected ErrInvalidArgument for invalid UTF-8, got %v", err)
	}
}

func TestMarkReadPartialAdvancesReadSeqWithoutClearingUnread(t *testing.T) {
	sdk := newFakeSDK("u1")
	store := NewMemoryStore()
	eng := New(sdk, Config{StoreFactory: func(string) (Store, error) { return store, nil }})
	if _, err := eng.LoginWithToken(context.Background(), "tok"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}
	defer eng.Logout()

	_ = store.UpsertConversations([]ConversationRecord{{
		ConversationID: "s:u1:u2",
		ServerMaxSeq:   10,
		ReadSeq:        2,
		UnreadCount:    8,
	}})

	if err := eng.MarkRead(context.Background(), "s:u1:u2", 5); err != nil {
		t.Fatalf("MarkRead(5) error = %v", err)
	}
	conv, _, _ := store.GetConversation("s:u1:u2")
	if conv.ReadSeq != 5 {
		t.Fatalf("ReadSeq = %d, want 5", conv.ReadSeq)
	}
	if conv.UnreadCount != 8 {
		t.Fatalf("partial MarkRead must not clear unreadCount, got %d", conv.UnreadCount)
	}

	if err := eng.MarkRead(context.Background(), "s:u1:u2", 10); err != nil {
		t.Fatalf("MarkRead(10) error = %v", err)
	}
	conv, _, _ = store.GetConversation("s:u1:u2")
	if conv.ReadSeq != 10 || conv.UnreadCount != 0 {
		t.Fatalf("full MarkRead conv = %+v, want ReadSeq=10 UnreadCount=0", conv)
	}
}

func TestSyncConversationMutationsStopsOnCursorPersistError(t *testing.T) {
	baseSDK := newFakeSDK("u1")
	mutSDK := &fakeMutationSDK{fakeSDK: baseSDK}
	failStore := &failingMutationCursorStore{
		MemoryStore: NewMemoryStore(),
		failErr:     errors.New("disk full"),
	}
	eng := New(mutSDK, Config{StoreFactory: func(string) (Store, error) { return failStore, nil }})
	if _, err := eng.LoginWithToken(context.Background(), "tok"); err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}
	defer eng.Logout()

	err := eng.syncConversationMutations(context.Background(), failStore, "s:u1:u2")
	if err == nil || !strings.Contains(err.Error(), "disk full") {
		t.Fatalf("expected disk full error, got %v", err)
	}
	if mutSDK.calls != 1 {
		t.Fatalf("expected loop to stop after 1 failed cursor persist, got %d calls", mutSDK.calls)
	}
}

func TestReconcilePendingSendStatusUsesOutboxInBatchesOf100(t *testing.T) {
	baseSDK := newFakeSDK("u1")
	batchSDK := &batchRecordingSendStatusSDK{fakeSDK: baseSDK}
	store := NewMemoryStore()
	eng := New(batchSDK, Config{
		StoreFactory: func(string) (Store, error) { return store, nil },
		Now:          func() time.Time { return time.Unix(1700000000, 0) },
	})
	if err := eng.OpenLocal("u1"); err != nil {
		t.Fatalf("OpenLocal() error = %v", err)
	}
	const total = 101
	for i := 0; i < total; i++ {
		clientID := fmt.Sprintf("c%015d", i)
		entry := OutboxEntry{
			LocalID:        clientID,
			IntentID:       fmt.Sprintf("i-%d", i),
			ConversationID: "s:u1:u2",
			SenderID:       "u1",
			ClientMsgID:    clientID,
			ContentType:    101,
			Content:        fmt.Sprintf("msg-%d", i),
			State:          OutboxBrokerAccepted,
			CreatedAt:      int64(i + 1),
			UpdatedAt:      int64(i + 1),
		}
		msg := MessageRecord{
			ID:             clientID,
			ConversationID: "s:u1:u2",
			ClientMsgID:    clientID,
			SenderID:       "u1",
			ContentType:    101,
			Content:        entry.Content,
			Self:           true,
			DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
		}
		if _, _, err := store.EnqueueOutboxAtomic(msg, entry, false); err != nil {
			t.Fatalf("EnqueueOutboxAtomic(%d) error = %v", i, err)
		}
	}

	eng.reconcilePendingSendStatus(context.Background(), store)
	if len(batchSDK.batches) != 2 || batchSDK.batches[0] != 100 || batchSDK.batches[1] != 1 {
		t.Fatalf("batches = %v, want [100 1]", batchSDK.batches)
	}

	pending, err := store.ListPendingOutbox(0)
	if err != nil {
		t.Fatalf("ListPendingOutbox() error = %v", err)
	}
	// 101 条拆为 100+1 两批：第 1 批 1 条 committed、1 条 rejected、98 条 pending_confirm；第 2 批 1 条 committed。
	if len(pending) != 98 {
		t.Fatalf("remaining pending outbox = %d, want 98", len(pending))
	}
	for _, entry := range pending {
		if entry.State != OutboxPendingConfirm {
			t.Fatalf("expected remaining entry state %q, got %q", OutboxPendingConfirm, entry.State)
		}
	}
}

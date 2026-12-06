package engine

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type ackCall struct {
	opID   string
	convID string
	seq    int64
}

type fakeSDK struct {
	mu                     sync.Mutex
	events                 chan sdktypes.Event
	userID                 string
	bootstrap              sdktypes.BootstrapData
	syncConvResult         sdktypes.ConversationSyncResult
	controlPages           map[int64]sdktypes.ControlEventSyncResult
	pulledByRange          map[string][]sdktypes.Message
	serverMaxSeq           map[string]int64
	syncedMaxSeq           map[string]int64
	convCursor             sdktypes.ConversationSyncCursor
	ackCalls               []ackCall
	typingCalls            []sdktypes.TypingAction
	deleteConvErr          error
	deletedConvs           []string
	friends                []sdktypes.Friend
	incomingReqs           []sdktypes.FriendRequest
	outgoingReqs           []sdktypes.FriendRequest
	groups                 []sdktypes.Group
	closed                 bool
	controlSyncRequestedAt []int64
}

func newFakeSDK(userID string) *fakeSDK {
	return &fakeSDK{
		events:        make(chan sdktypes.Event, 32),
		userID:        userID,
		controlPages:  make(map[int64]sdktypes.ControlEventSyncResult),
		pulledByRange: make(map[string][]sdktypes.Message),
		serverMaxSeq:  make(map[string]int64),
		syncedMaxSeq:  make(map[string]int64),
	}
}

func (f *fakeSDK) Events() <-chan sdktypes.Event { return f.events }
func (f *fakeSDK) CurrentUserID() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.userID
}
func (f *fakeSDK) LoginWithToken(_ context.Context, _ string) (sdktypes.BootstrapData, error) {
	f.mu.Lock()
	data := f.bootstrap
	f.mu.Unlock()
	return data, nil
}
func (f *fakeSDK) Reconnect(_ context.Context) (sdktypes.BootstrapData, error) {
	f.mu.Lock()
	data := f.bootstrap
	f.mu.Unlock()
	return data, nil
}
func (f *fakeSDK) Close() error {
	f.mu.Lock()
	f.closed = true
	f.mu.Unlock()
	return nil
}
func (f *fakeSDK) GetConversationCursor() sdktypes.ConversationSyncCursor {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.convCursor
}
func (f *fakeSDK) UpdateConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	f.mu.Lock()
	f.convCursor = cursor
	f.mu.Unlock()
}
func (f *fakeSDK) SyncConversations(_ context.Context) (sdktypes.ConversationSyncResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.syncConvResult, nil
}
func (f *fakeSDK) SyncControlEvents(_ context.Context, cursor int64, _ int) (sdktypes.ControlEventSyncResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.controlSyncRequestedAt = append(f.controlSyncRequestedAt, cursor)
	return f.controlPages[cursor], nil
}
func (f *fakeSDK) DeleteConversation(_ context.Context, conversationID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.deleteConvErr != nil {
		return f.deleteConvErr
	}
	f.deletedConvs = append(f.deletedConvs, conversationID)
	return nil
}
func (f *fakeSDK) PullMessages(_ context.Context, ranges []sdktypes.SeqRange, _ int64) ([]sdktypes.PulledConversationMessages, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []sdktypes.PulledConversationMessages
	for _, r := range ranges {
		msgs := f.pulledByRange[r.ConversationID]
		var matched []sdktypes.Message
		for _, m := range msgs {
			if m.Sequence >= r.BeginSeq && m.Sequence <= r.EndSeq {
				matched = append(matched, m)
			}
		}
		out = append(out, sdktypes.PulledConversationMessages{
			ConversationID: r.ConversationID,
			EndSeq:         r.EndSeq,
			Completed:      true,
			Messages:       matched,
		})
	}
	return out, nil
}
func (f *fakeSDK) GetSyncedMaxSeq(conversationID string) int64 {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.syncedMaxSeq[conversationID]
}
func (f *fakeSDK) GetServerMaxSeq(conversationID string) int64 {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.serverMaxSeq[conversationID]
}
func (f *fakeSDK) UpdateSyncedMaxSeq(conversationID string, seq int64) {
	f.mu.Lock()
	f.syncedMaxSeq[conversationID] = seq
	f.mu.Unlock()
}
func (f *fakeSDK) SendText(requestID, conversationID, text string) (sdktypes.Message, error) {
	f.mu.Lock()
	uid := f.userID
	f.mu.Unlock()
	return sdktypes.Message{
		ClientMsgID: requestID,
		SenderID:    uid,
		Content:     []byte(text),
		ContentType: 101,
		SendTime:    time.Now().UnixMilli(),
	}, nil
}
func (f *fakeSDK) MarkRead(_ context.Context, _ string, _ int64) error { return nil }
func (f *fakeSDK) AckDeliveredWithOperationID(opID, conversationID string, deliveredSeq int64) error {
	f.mu.Lock()
	f.ackCalls = append(f.ackCalls, ackCall{opID: opID, convID: conversationID, seq: deliveredSeq})
	f.mu.Unlock()
	return nil
}
func (f *fakeSDK) RevokeMessage(_, _, _ string) error { return nil }
func (f *fakeSDK) SendTyping(_ string, action sdktypes.TypingAction) error {
	f.mu.Lock()
	f.typingCalls = append(f.typingCalls, action)
	f.mu.Unlock()
	return nil
}
func (f *fakeSDK) AddFriend(_ context.Context, _, _ string) error { return nil }
func (f *fakeSDK) ListFriends(_ context.Context) ([]sdktypes.Friend, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.friends, nil
}
func (f *fakeSDK) ListGroups(_ context.Context) ([]sdktypes.Group, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.groups, nil
}
func (f *fakeSDK) ListIncomingFriendRequests(_ context.Context) ([]sdktypes.FriendRequest, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.incomingReqs, nil
}
func (f *fakeSDK) ListOutgoingFriendRequests(_ context.Context) ([]sdktypes.FriendRequest, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.outgoingReqs, nil
}
func (f *fakeSDK) AcceptFriendRequest(_ context.Context, _ string) error { return nil }
func (f *fakeSDK) RejectFriendRequest(_ context.Context, _ string) error { return nil }
func (f *fakeSDK) CancelFriendRequest(_ context.Context, _ string) error { return nil }

func TestEnginePersistBeforeDeliveryAckAndReconnectReplay(t *testing.T) {
	sdk := newFakeSDK("u1")
	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(userID string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}

	// 实时收到对端消息，先原子落盘再发 delivery ACK。
	sdk.events <- sdktypes.Event{
		Kind:           sdktypes.EventKindRealtime,
		ConversationID: "s:u1:u2",
		Message: &sdktypes.Message{
			Sequence:    5,
			ServerMsgID: "srv-5",
			SenderID:    "u2",
			ReceiverID:  "u1",
			ChatType:    1,
			Content:     []byte("hello"),
			SendTime:    1000,
		},
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sdk.mu.Lock()
		n := len(sdk.ackCalls)
		sdk.mu.Unlock()
		if n > 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	sdk.mu.Lock()
	if len(sdk.ackCalls) != 1 {
		t.Fatalf("ackCalls = %d, want 1", len(sdk.ackCalls))
	}
	firstAck := sdk.ackCalls[0]
	sdk.mu.Unlock()

	if firstAck.convID != "s:u1:u2" || firstAck.seq != 5 || firstAck.opID == "" {
		t.Fatalf("unexpected ack call: %+v", firstAck)
	}
	pendings, _ := memStore.PendingDeliveryAcks()
	if len(pendings) != 1 || pendings[0].OperationID != firstAck.opID {
		t.Fatalf("pending acks = %+v, want opID=%s", pendings, firstAck.opID)
	}

	// 重连必须使用同一个 OperationID 重放未完成确认。
	if _, err := eng.Reconnect(context.Background()); err != nil {
		t.Fatalf("Reconnect() error = %v", err)
	}
	sdk.mu.Lock()
	if len(sdk.ackCalls) != 2 || sdk.ackCalls[1].opID != firstAck.opID {
		t.Fatalf("replayed ackCalls = %+v, want same opID %s", sdk.ackCalls, firstAck.opID)
	}
	sdk.mu.Unlock()

	// 收到服务端回执后删除 pending。
	sdk.events <- sdktypes.Event{
		Kind:           sdktypes.EventKindDeliveryUpdated,
		RequestID:      firstAck.opID,
		ConversationID: "s:u1:u2",
		Delivery: &sdktypes.DeliveryUpdate{
			ConversationID: "s:u1:u2",
			RecipientID:    "u1",
			DeliveredSeq:   5,
		},
	}
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		p, _ := memStore.PendingDeliveryAcks()
		if len(p) == 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	pendings, _ = memStore.PendingDeliveryAcks()
	if len(pendings) != 0 {
		t.Fatalf("pending acks after completion = %+v, want empty", pendings)
	}
}

func TestEngineRevokeTombstoneAppliedWhenMessageArrivesLater(t *testing.T) {
	sdk := newFakeSDK("u1")
	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}

	// 撤回通知先于原消息到达。
	eng.handleRevokeUpdate(sdktypes.RevokeUpdate{
		ConversationID:  "s:u1:u2",
		ServerMsgID:     "srv-10",
		OperatorUserID:  "u2",
		OperatorName:    "Bob",
		RevokedAt:       2000,
		MutationVersion: 2,
	})

	// 原消息随后到达，必须被 tombstone 隐藏原内容。
	eng.handleRealtimeMessage("s:u1:u2", sdktypes.Message{
		Sequence:    10,
		ServerMsgID: "srv-10",
		SenderID:    "u2",
		ReceiverID:  "u1",
		ChatType:    1,
		Content:     []byte("secret text"),
		SendTime:    1500,
	})

	msgs, err := memStore.ListMessages("s:u1:u2", 0, 20)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("ListMessages() = %+v, err=%v", msgs, err)
	}
	if !msgs[0].Revoked || msgs[0].Content != RevokedPlaceholder || msgs[0].RevokedBy != "Bob" {
		t.Fatalf("expected revoked message hidden by tombstone, got %+v", msgs[0])
	}
}

type failingControlStore struct {
	*MemoryStore
	failCursor int64
}

func (s *failingControlStore) ApplyControlEventPage(nextCursor int64, reads []sdktypes.ReadUpdate, deliveries []sdktypes.DeliveryUpdate, revokes []sdktypes.RevokeUpdate) error {
	if nextCursor == s.failCursor {
		return errors.New("disk full")
	}
	return s.MemoryStore.ApplyControlEventPage(nextCursor, reads, deliveries, revokes)
}

func TestEngineOfflineControlEventsStopPaginationOnStoreFailure(t *testing.T) {
	sdk := newFakeSDK("u1")
	sdk.controlPages[0] = sdktypes.ControlEventSyncResult{
		Events: []sdktypes.ControlEvent{
			{
				Type: sdktypes.ControlEventReadAdvanced,
				Read: &sdktypes.ReadUpdate{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 3},
			},
		},
		NextCursor: 10,
		HasMore:    true,
	}
	sdk.controlPages[10] = sdktypes.ControlEventSyncResult{
		NextCursor: 20,
		HasMore:    true,
	}
	sdk.controlPages[20] = sdktypes.ControlEventSyncResult{
		NextCursor: 30,
		HasMore:    false,
	}

	st := &failingControlStore{MemoryStore: NewMemoryStore(), failCursor: 20}
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return st, nil },
	})

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err == nil {
		t.Fatal("Login() error = nil, want control event store error")
	}
	cursor, _ := st.GetControlEventCursor()
	if cursor != 10 {
		t.Fatalf("controlCursor = %d, want 10", cursor)
	}
	if len(sdk.controlSyncRequestedAt) != 2 {
		t.Fatalf("pagination did not stop after failure: requested cursors = %v", sdk.controlSyncRequestedAt)
	}
}

func TestEngineDeleteConversationRequiresServerSuccess(t *testing.T) {
	sdk := newFakeSDK("u1")
	sdk.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: "s:u1:u2", Title: "u2"}},
	}
	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})
	defer eng.Logout()

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}

	sdk.deleteConvErr = errors.New("server rejected")
	if err := eng.DeleteConversation(context.Background(), "s:u1:u2"); err == nil {
		t.Fatal("DeleteConversation() expected error")
	}
	if _, ok, _ := memStore.GetConversation("s:u1:u2"); !ok {
		t.Fatal("conversation must not be removed locally when server fails")
	}

	sdk.deleteConvErr = nil
	if err := eng.DeleteConversation(context.Background(), "s:u1:u2"); err != nil {
		t.Fatalf("DeleteConversation() error = %v", err)
	}
	if _, ok, _ := memStore.GetConversation("s:u1:u2"); ok {
		t.Fatal("conversation should be removed locally after server confirmation")
	}
}

func TestEngineForcedLogoutClearsMemoryAndPreservesStore(t *testing.T) {
	sdk := newFakeSDK("u1")
	memStore := NewMemoryStore()
	eng := New(sdk, Config{
		StoreFactory: func(string) (Store, error) { return memStore, nil },
	})

	if _, err := eng.LoginWithToken(context.Background(), "im-token-u1"); err != nil {
		t.Fatalf("Login() error = %v", err)
	}
	_, _ = memStore.UpsertMessages("s:u1:u2", []MessageRecord{{ConversationID: "s:u1:u2", Sequence: 1, ServerMsgID: "m1", Content: "keep"}})

	eng.handleForcedLogout(&sdktypes.ForceLogout{Reason: "kicked"})

	snap := eng.Session()
	if snap.State != ConnectionLoggedOut || snap.UserID != "" {
		t.Fatalf("session after force logout = %+v, want logged_out", snap)
	}
	if eng.Store() != nil {
		t.Fatal("engine store handle should be detached after force logout")
	}
	msgs, _ := memStore.ListMessages("s:u1:u2", 0, 10)
	if len(msgs) != 1 || msgs[0].Content != "keep" {
		t.Fatalf("persisted history must not be deleted on force logout: %+v", msgs)
	}
}

func TestEngineTypingThrottleAndMemoryOnly(t *testing.T) {
	sdk := newFakeSDK("u1")
	now := time.Unix(1000, 0)
	eng := New(sdk, Config{
		TypingThrottle: 2 * time.Second,
		Now:            func() time.Time { return now },
	})

	_ = eng.SendTyping("s:u1:u2", sdktypes.TypingActionStart)
	_ = eng.SendTyping("s:u1:u2", sdktypes.TypingActionStart) // 节流内丢弃
	now = now.Add(3 * time.Second)
	_ = eng.SendTyping("s:u1:u2", sdktypes.TypingActionStart)
	_ = eng.SendTyping("s:u1:u2", sdktypes.TypingActionStop)

	if len(sdk.typingCalls) != 3 {
		t.Fatalf("typingCalls = %v, want [START START STOP]", sdk.typingCalls)
	}
	// 本账号自己的输入中回执不得触发本地输入中状态
	eng.userID = "u1"
	eng.handleTypingUpdate(sdktypes.TypingUpdate{
		ConversationID: "s:u1:u2",
		SenderID:       "u1",
		Action:         sdktypes.TypingActionStart,
		ExpiresAt:      now.Add(4 * time.Second).UnixMilli(),
	})
	if _, ok := eng.ActiveTyping("s:u1:u2"); ok {
		t.Fatal("expected self typing update to be ignored")
	}

	eng.handleTypingUpdate(sdktypes.TypingUpdate{
		ConversationID: "s:u1:u2",
		SenderID:       "u2",
		Action:         sdktypes.TypingActionStart,
		ExpiresAt:      now.Add(4 * time.Second).UnixMilli(),
	})
	if _, ok := eng.ActiveTyping("s:u1:u2"); !ok {
		t.Fatal("expected active typing indicator")
	}
	now = now.Add(5 * time.Second)
	if _, ok := eng.ActiveTyping("s:u1:u2"); ok {
		t.Fatal("expected typing indicator to expire")
	}
}

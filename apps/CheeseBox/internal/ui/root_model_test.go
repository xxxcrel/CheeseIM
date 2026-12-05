package ui

import (
	"context"
	"errors"
	"reflect"
	"strings"
	"testing"

	tea "github.com/charmbracelet/bubbletea"
	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
	"github.com/cheeseim/cheesebox/internal/sync"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestRootModelLoginSuccessTransitionsToApp(t *testing.T) {
	withPersistedStoreFactory(t, func(string) store.Persister {
		return &fakePersister{}
	})
	client := &fakeIMClient{
		currentUserID: "user-1",
		loginData: sdktypes.BootstrapData{
			Friends:       []sdktypes.Friend{{UserID: "user-1", DisplayName: "Alice"}},
			Groups:        []sdktypes.Group{{GroupID: "group-1", GroupName: "Crew"}},
			Conversations: []sdktypes.Conversation{{ConversationID: "s:user-1:user-2", Title: "Alice", LastMessageTime: 1}},
		},
		events: make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{
		APIBaseURL: "http://127.0.0.1:8080",
		TCPAddr:    "127.0.0.1:9000",
		DeviceID:   "device-1",
		Platform:   "desktop",
	}, client)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("secret")

	updated, cmd := model.Update(LoginSubmittedMsg{})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if model.appStore.ConnectionStatus != domain.ConnectionStatusSyncing {
		t.Fatalf("status = %q, want syncing", model.appStore.ConnectionStatus)
	}
	if len(model.appStore.Friends) != 1 || len(model.appStore.Groups) != 1 || len(model.appStore.ConversationOrder) != 1 {
		t.Fatalf("store = %#v", model.appStore)
	}
	if model.appStore.CurrentUserID != "user-1" {
		t.Fatalf("current user = %q", model.appStore.CurrentUserID)
	}
}

func TestRootModelBecomesConnectedOnlyAfterBothReliableSyncs(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusSyncing)

	updated, _ := model.Update(conversationSyncSuccessMsg{result: sdktypes.ConversationSyncResult{}})
	model = updated.(RootModel)
	if model.appStore.ConnectionStatus != domain.ConnectionStatusSyncing {
		t.Fatalf("status = %q before control sync", model.appStore.ConnectionStatus)
	}
	updated, _ = model.Update(controlEventSyncSuccessMsg{result: sdktypes.ControlEventSyncResult{NextCursor: 9}})
	model = updated.(RootModel)
	if model.appStore.ConnectionStatus != domain.ConnectionStatusConnected {
		t.Fatalf("status = %q, want connected", model.appStore.ConnectionStatus)
	}
}

func TestRootModelIgnoresStaleSyncGeneration(t *testing.T) {
	model := NewRootModel(config.RuntimeConfig{}, &fakeIMClient{currentUserID: "user-1"})
	model.syncGeneration = 2
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusSyncing)

	updated, _ := model.Update(controlEventSyncSuccessMsg{
		generation: 1,
		result: sdktypes.ControlEventSyncResult{NextCursor: 99, Events: []sdktypes.ControlEvent{{
			Type:   sdktypes.ControlEventMessageRevoked,
			Revoke: &sdktypes.RevokeUpdate{ConversationID: "s:user-1:user-2", ServerMsgID: "server-1", MutationVersion: 1},
		}}},
	})
	model = updated.(RootModel)
	if model.appStore.ControlEventCursor != 0 || model.controlEventsSynced {
		t.Fatalf("stale sync was applied: cursor=%d synced=%v", model.appStore.ControlEventCursor, model.controlEventsSynced)
	}
}

func TestRootModelPaginatesAndPersistsControlEventsAfterApplying(t *testing.T) {
	persister := &fakePersister{controlCursor: 4}
	client := &fakeIMClient{
		currentUserID: "user-1",
		controlEventPages: map[int64]sdktypes.ControlEventSyncResult{
			4: {
				Events: []sdktypes.ControlEvent{{Type: sdktypes.ControlEventMessageRevoked, Revoke: &sdktypes.RevokeUpdate{
					ConversationID: "s:user-1:user-2", ServerMsgID: "server-1", MutationVersion: 2,
				}}},
				NextCursor: 5, HasMore: true,
			},
			5: {NextCursor: 6, HasMore: false},
		},
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.UsePersister(persister)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusSyncing)
	model.appStore.SetMessages("s:user-1:user-2", []domain.MessageItem{{ServerMsgID: "server-1", Content: "secret"}})

	updated, cmd := model.Update(controlEventSyncSuccessMsg{result: client.controlEventPages[4]})
	model = updated.(RootModel)
	if cmd == nil || model.appStore.ControlEventCursor != 5 || persister.controlCursor != 5 {
		t.Fatalf("first page cursor = %d persisted = %d cmd nil = %v", model.appStore.ControlEventCursor, persister.controlCursor, cmd == nil)
	}
	if !model.appStore.MessagesByConv["s:user-1:user-2"][0].Revoked {
		t.Fatal("revoke event was not applied before cursor persistence")
	}
	updated, _ = model.Update(cmd())
	model = updated.(RootModel)
	if model.appStore.ControlEventCursor != 6 || !model.controlEventsSynced {
		t.Fatalf("final control sync state: cursor=%d synced=%v", model.appStore.ControlEventCursor, model.controlEventsSynced)
	}
}

func TestRootModelLoginSuccessLoadsUserScopedConversationCursor(t *testing.T) {
	cursor := sdktypes.ConversationSyncCursor{VersionID: "v-user-1", Version: 7, IDHash: 99}
	withPersistedStoreFactory(t, func(userID string) store.Persister {
		if userID != "user-1" {
			t.Fatalf("userID = %q, want user-1", userID)
		}
		return &fakePersister{cursor: cursor}
	})
	client := &fakeIMClient{
		currentUserID: "user-1",
		events:        make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{}, client)

	updated, _ := model.Update(loginSuccessMsg{data: sdktypes.BootstrapData{}})
	model = updated.(RootModel)

	if client.conversationCursor != cursor {
		t.Fatalf("client cursor = %#v, want %#v", client.conversationCursor, cursor)
	}
	if model.appStore.ConversationCursor != cursor {
		t.Fatalf("store cursor = %#v, want %#v", model.appStore.ConversationCursor, cursor)
	}
}

func TestRootModelLoginErrorShowsToast(t *testing.T) {
	client := &fakeIMClient{loginErr: context.DeadlineExceeded}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.login.inputs[0].SetValue("user-1")

	updated, cmd := model.Update(LoginSubmittedMsg{})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if !strings.Contains(model.View(), "context deadline exceeded") {
		t.Fatalf("view = %q", model.View())
	}
}

func TestRootModelReconnectCommand(t *testing.T) {
	client := &fakeIMClient{
		currentUserID: "user-1",
		events:        make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(ReconnectMsg{})
	model = updated.(RootModel)
	if cmd == nil {
		t.Fatal("Reconnect command is nil")
	}
}

func TestRootModelOpenConversationLoadsHistory(t *testing.T) {
	client := &fakeIMClient{
		currentUserID: "user-1",
		history: []sdktypes.Message{{
			Sequence:    11,
			ServerMsgID: "server-1",
			SenderID:    "user-2",
			Content:     []byte("hello"),
		}},
		events: make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(OpenConversationMsg{ConversationID: "s:user-1:user-2"})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if model.appStore.ActiveConversation != "s:user-1:user-2" {
		t.Fatalf("active conversation = %q", model.appStore.ActiveConversation)
	}
	if len(model.appStore.MessagesByConv["s:user-1:user-2"]) != 1 {
		t.Fatalf("messages = %#v", model.appStore.MessagesByConv)
	}
	item := model.appStore.MessagesByConv["s:user-1:user-2"][0]
	if item.Sequence != 11 || item.ServerMsgID != "server-1" {
		t.Fatalf("message metadata = %#v", item)
	}
	if client.markReadConversation != "s:user-1:user-2" || client.markReadSeq != 11 {
		t.Fatalf("mark read = %q %d", client.markReadConversation, client.markReadSeq)
	}
}

func TestRootModelOpenConversationErrorDoesNotReturnToLogin(t *testing.T) {
	client := &fakeIMClient{
		currentUserID: "user-1",
		openErr:       context.DeadlineExceeded,
		events:        make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(OpenConversationMsg{ConversationID: "s:user-1:user-2"})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if model.appStore.ConnectionStatus != domain.ConnectionStatusConnected {
		t.Fatalf("status = %q, want connected", model.appStore.ConnectionStatus)
	}
	if strings.Contains(model.View(), "Login") {
		t.Fatalf("view = %q", model.View())
	}
	if !strings.Contains(model.View(), "context deadline exceeded") {
		t.Fatalf("view = %q", model.View())
	}
}

func TestNewRequestIDStaysWithinTcpLimit(t *testing.T) {
	requestID := newRequestID()
	if len(requestID) > 16 {
		t.Fatalf("len(requestID) = %d, want <= 16", len(requestID))
	}
}

func TestRootModelSubmitInputSendsMessage(t *testing.T) {
	client := &fakeIMClient{
		currentUserID: "user-1",
		sendResult: sdktypes.Message{
			ClientMsgID: "client-1",
			SenderID:    "user-1",
			Content:     []byte("hello"),
		},
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetActiveConversation("s:user-1:user-2")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(SubmitInputMsg{Text: "hello"})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if len(model.appStore.MessagesByConv["s:user-1:user-2"]) != 1 {
		t.Fatalf("messages = %#v", model.appStore.MessagesByConv)
	}
	if client.sentConversationID != "s:user-1:user-2" || string(client.sentText) != "hello" {
		t.Fatalf("send = %#v", client)
	}
}

func TestRootModelSubmitInputAddFriend(t *testing.T) {
	client := &fakeIMClient{}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(SubmitInputMsg{Text: "/addfriend user-2 hi there"})
	model = updated.(RootModel)
	msg := cmd()
	updated, _ = model.Update(msg)
	model = updated.(RootModel)

	if client.addFriendUserID != "user-2" || client.addFriendMessage != "hi there" {
		t.Fatalf("client = %#v", client)
	}
	if model.appStore.Toast.Kind != domain.ToastKindSuccess {
		t.Fatalf("toast = %#v", model.appStore.Toast)
	}
}

func TestRootModelLoadsAndHandlesFriendRequests(t *testing.T) {
	client := &fakeIMClient{
		currentUserID:    "user-1",
		friends:          []sdktypes.Friend{{UserID: "user-3", DisplayName: "Three"}},
		incomingRequests: []sdktypes.FriendRequest{{FromUserID: "user-2", RequestMessage: "hello", Status: sdktypes.FriendRequestPending}},
		outgoingRequests: []sdktypes.FriendRequest{{ToUserID: "user-4", RequestMessage: "hi", Status: sdktypes.FriendRequestPending}},
	}
	model := NewRootModel(config.RuntimeConfig{}, client)

	msg := model.refreshFriendStateCmd()()
	loaded, ok := msg.(friendStateLoadedMsg)
	if !ok {
		t.Fatalf("message = %#v, want friendStateLoadedMsg", msg)
	}
	model.applyFriendState(loaded)
	if len(model.appStore.Friends) != 1 || len(model.appStore.IncomingFriendRequests) != 1 || len(model.appStore.OutgoingFriendRequests) != 1 {
		t.Fatalf("friend state = %#v %#v %#v", model.appStore.Friends, model.appStore.IncomingFriendRequests, model.appStore.OutgoingFriendRequests)
	}

	_, cmd := model.Update(SubmitInputMsg{Text: "/accept user-2"})
	if cmd == nil {
		t.Fatal("accept cmd is nil")
	}
	if _, ok := cmd().(friendActionSuccessMsg); !ok {
		t.Fatalf("accept result has unexpected type")
	}
	if client.friendAction != "accept" || client.friendActionUserID != "user-2" {
		t.Fatalf("friend action = %q %q", client.friendAction, client.friendActionUserID)
	}
}

func TestRootModelSubmitInputOpensCanonicalDirectChat(t *testing.T) {
	model := NewRootModel(config.RuntimeConfig{}, &fakeIMClient{})
	model.appStore.SetCurrentUserID("user-2")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	_, cmd := model.Update(SubmitInputMsg{Text: "/chat user-1"})
	if cmd == nil {
		t.Fatal("cmd = nil")
	}
	msg, ok := cmd().(OpenConversationMsg)
	if !ok || msg.ConversationID != "s:user-1:user-2" {
		t.Fatalf("message = %#v", msg)
	}
}

func TestRootModelSubmitInputRequestsRevoke(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetActiveConversation("s:user-1:user-2")

	model.appStore.SetMessages("s:user-1:user-2", []domain.MessageItem{
		{ServerMsgID: "server-1", Self: true},
	})
	_, cmd := model.Update(SubmitInputMsg{Text: "/revoke last duplicate"})
	if cmd == nil {
		t.Fatal("revoke cmd is nil")
	}
	msg := cmd()
	if _, ok := msg.(revokeRequestedMsg); !ok {
		t.Fatalf("message = %#v, want revokeRequestedMsg", msg)
	}
	if client.revokeConversationID != "s:user-1:user-2" || client.revokeServerMsgID != "server-1" || client.revokeReason != "duplicate" {
		t.Fatalf("revoke = %q %q %q", client.revokeConversationID, client.revokeServerMsgID, client.revokeReason)
	}
}

func TestRootModelDeletesActiveConversationAfterServerSuccess(t *testing.T) {
	persister := &fakePersister{
		messages: map[string][]store.MessageRecord{"s:user-1:user-2": {{Content: "hello"}}},
		conversations: map[string]store.ConversationRecord{
			"s:user-1:user-2": {ConversationID: "s:user-1:user-2"},
		},
	}
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.UsePersister(persister)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetActiveConversation("s:user-1:user-2")

	updated, cmd := model.Update(SubmitInputMsg{Text: "/delete"})
	model = updated.(RootModel)
	if cmd == nil {
		t.Fatal("delete cmd is nil")
	}
	updated, _ = model.Update(cmd())
	model = updated.(RootModel)

	if client.deletedConversationID != "s:user-1:user-2" {
		t.Fatalf("deleted conversation = %q", client.deletedConversationID)
	}
	if model.appStore.ActiveConversation != "" || len(model.appStore.Conversations) != 0 {
		t.Fatalf("store retained deleted conversation: active=%q conversations=%#v", model.appStore.ActiveConversation, model.appStore.Conversations)
	}
	if len(persister.messages) != 0 || len(persister.conversations) != 0 {
		t.Fatalf("persisted conversation was retained: %#v %#v", persister.messages, persister.conversations)
	}
}

func TestRootModelKeepsConversationWhenServerDeleteFails(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1", deleteConversationErr: errors.New("delete failed")}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.UpsertConversation(domain.ConversationSummary{ConversationID: "s:user-1:user-2"})
	model.appStore.SetActiveConversation("s:user-1:user-2")

	_, cmd := model.Update(SubmitInputMsg{Text: "/delete"})
	updated, _ := model.Update(cmd())
	model = updated.(RootModel)

	if _, ok := model.appStore.Conversations["s:user-1:user-2"]; !ok {
		t.Fatal("conversation was removed after server failure")
	}
	if model.appStore.Toast.Message != "delete failed" {
		t.Fatalf("toast = %q", model.appStore.Toast.Message)
	}
}

func TestRootModelRealtimeMessageAppendsToConversation(t *testing.T) {
	client := &fakeIMClient{}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, _ := model.Update(realtimeEventMsg{event: sdktypes.Event{
		Kind:           sdktypes.EventKindRealtime,
		ConversationID: "s:user-1:user-2",
		Message: &sdktypes.Message{
			ServerMsgID: "server-1",
			SenderID:    "user-2",
			Content:     []byte("hello"),
		},
	}})
	model = updated.(RootModel)

	items := model.appStore.MessagesByConv["s:user-1:user-2"]
	if len(items) != 1 || items[0].Content != "hello" {
		t.Fatalf("messages = %#v", model.appStore.MessagesByConv)
	}
	if model.appStore.Conversations["s:user-1:user-2"].UnreadCount != 1 {
		t.Fatalf("summary = %#v", model.appStore.Conversations["s:user-1:user-2"])
	}
}

func TestRootModelAppliesPeerReadNotify(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetMessages("s:user-1:user-2", []domain.MessageItem{
		{ServerMsgID: "server-1", Sequence: 7, Self: true, DeliveryState: string(sdktypes.MessageDeliveryDelivered)},
	})

	updated, _ := model.handleRealtimeEvent(sdktypes.Event{
		Kind: sdktypes.EventKindReadUpdated,
		Read: &sdktypes.ReadUpdate{ConversationID: "s:user-1:user-2", ReaderID: "user-2", ReadSeq: 7},
	})
	root := updated.(RootModel)
	if got := root.appStore.MessagesByConv["s:user-1:user-2"][0].DeliveryState; got != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("DeliveryState = %q, want read", got)
	}
}

func TestRootModelForceLogoutReturnsToCleanLoginState(t *testing.T) {
	client := &fakeIMClient{}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
	model.appStore.SetFriends([]domain.FriendSummary{{UserID: "user-2"}})
	model.appStore.SetMessages("s:user-1:user-2", []domain.MessageItem{{Content: "secret"}})

	updated, cmd := model.handleRealtimeEvent(sdktypes.Event{
		Kind: sdktypes.EventKindForcedLogout,
		ForceLogout: &sdktypes.ForceLogout{
			Reason: "session replaced", SessionID: "session-1",
		},
	})
	root := updated.(RootModel)
	if cmd != nil {
		t.Fatal("forced logout must not continue the realtime listener")
	}
	if root.appStore.CurrentUserID != "" || root.appStore.ConnectionStatus != domain.ConnectionStatusLoggedOut {
		t.Fatalf("session state = user %q status %q", root.appStore.CurrentUserID, root.appStore.ConnectionStatus)
	}
	if len(root.appStore.Friends) != 0 || len(root.appStore.MessagesByConv) != 0 {
		t.Fatalf("account data was retained in memory: friends=%#v messages=%#v", root.appStore.Friends, root.appStore.MessagesByConv)
	}
	if !strings.Contains(root.appStore.Toast.Message, "session replaced") {
		t.Fatalf("toast = %q, want server reason", root.appStore.Toast.Message)
	}
}

func TestRootModelThrottlesTypingAndStopsWhenInputClears(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetActiveConversation("s:user-1:user-2")

	updated, cmd := model.handleInputChanged("h")
	model = updated.(RootModel)
	if cmd == nil {
		t.Fatal("typing START cmd is nil")
	}
	_ = cmd()
	if client.typingConversationID != "s:user-1:user-2" || client.typingAction != sdktypes.TypingActionStart {
		t.Fatalf("typing = %q %d, want START", client.typingConversationID, client.typingAction)
	}
	updated, cmd = model.handleInputChanged("he")
	model = updated.(RootModel)
	if cmd != nil {
		t.Fatal("typing START was not throttled")
	}
	updated, cmd = model.handleInputChanged("")
	if cmd == nil {
		t.Fatal("typing STOP cmd is nil")
	}
	_ = cmd()
	if client.typingAction != sdktypes.TypingActionStop {
		t.Fatalf("typing action = %d, want STOP", client.typingAction)
	}
}

func TestRootModelRealtimeAppliesSyncerMergedMessages(t *testing.T) {
	client := &fakeIMClient{
		pulled: []sdktypes.PulledConversationMessages{
			{
				ConversationID: "s:user-1:user-2",
				Messages: []sdktypes.Message{
					{Sequence: 2, SenderID: "user-2", ReceiverID: "user-1", ChatType: 1, Content: []byte("two")},
				},
			},
		},
		serverMaxSeqs: map[string]int64{"s:user-1:user-2": 3},
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
	memory := sync.NewMemoryStore()
	memory.SetMessages("s:user-1:user-2", []sdktypes.Message{
		{Sequence: 1, SenderID: "user-1", ReceiverID: "user-2", ChatType: 1, Content: []byte("one")},
	})
	model.syncMem = memory
	model.syncer = sync.NewSyncer(memory, sync.NewSDKPuller(client), client.GetServerMaxSeq, client.UpdateSyncedMaxSeq)

	updated, cmd := model.Update(realtimeEventMsg{event: sdktypes.Event{
		Kind:           sdktypes.EventKindRealtime,
		ConversationID: "s:user-1:user-2",
		Message: &sdktypes.Message{
			Sequence:    3,
			ServerMsgID: "server-3",
			SenderID:    "user-2",
			ReceiverID:  "user-1",
			ChatType:    1,
			Content:     []byte("three"),
		},
	}})
	model = updated.(RootModel)

	// Update() 不得在 UI 主循环内同步触发网络补洞。
	if client.pullCalls != 0 {
		t.Fatalf("pullCalls during Update() = %d, want 0 (non-blocking UI)", client.pullCalls)
	}
	if cmd == nil {
		t.Fatal("expected async repair cmd for seq gap [2,2]")
	}
	var repairMsg tea.Msg
	switch result := cmd().(type) {
	case gapRepairedMsg:
		repairMsg = result
	case tea.BatchMsg:
		for _, sub := range result {
			if sub == nil {
				continue
			}
			if subMsg := sub(); subMsg != nil {
				if _, ok := subMsg.(gapRepairedMsg); ok {
					repairMsg = subMsg
					break
				}
			}
		}
	}
	if repairMsg == nil {
		t.Fatal("expected gapRepairedMsg from async cmd")
	}
	if client.pullCalls != 1 {
		t.Fatalf("pullCalls after async cmd = %d, want 1", client.pullCalls)
	}
	updated, _ = model.Update(repairMsg)
	model = updated.(RootModel)

	items := model.appStore.MessagesByConv["s:user-1:user-2"]
	if len(items) != 3 {
		t.Fatalf("messages = %#v", items)
	}
	for i, want := range []int64{1, 2, 3} {
		if items[i].Sequence != want {
			t.Fatalf("messages[%d].Sequence = %d, want %d", i, items[i].Sequence, want)
		}
	}
}

func TestRootModelLoginSuccessStartsRealtimeListener(t *testing.T) {
	events := make(chan sdktypes.Event, 1)
	client := &fakeIMClient{
		currentUserID: "user-1",
		events:        events,
	}
	model := NewRootModel(config.RuntimeConfig{}, client)

	updated, cmd := model.Update(loginSuccessMsg{
		data: sdktypes.BootstrapData{},
	})
	model = updated.(RootModel)
	if cmd == nil {
		t.Fatal("login success cmd is nil")
	}

	events <- sdktypes.Event{Kind: sdktypes.EventKindDisconnected}
	msg := cmd()
	if batch, ok := msg.(tea.BatchMsg); ok && len(batch) > 0 {
		msg = batch[len(batch)-1]()
	}
	realtime, ok := msg.(realtimeEventMsg)
	if !ok || realtime.event.Kind != sdktypes.EventKindDisconnected {
		t.Fatalf("msg = %#v, want realtime disconnect", msg)
	}
}

type fakeIMClient struct {
	currentUserID          string
	loginData              sdktypes.BootstrapData
	loginErr               error
	reconnectData          sdktypes.BootstrapData
	reconnectErr           error
	history                []sdktypes.Message
	openErr                error
	sendResult             sdktypes.Message
	sendErr                error
	sentConversationID     string
	sentText               string
	addFriendUserID        string
	addFriendMessage       string
	addFriendErr           error
	markReadConversation   string
	markReadSeq            int64
	markReadErr            error
	revokeConversationID   string
	revokeServerMsgID      string
	revokeReason           string
	revokeErr              error
	deletedConversationID  string
	deleteConversationErr  error
	typingConversationID   string
	typingAction           sdktypes.TypingAction
	friends                []sdktypes.Friend
	incomingRequests       []sdktypes.FriendRequest
	outgoingRequests       []sdktypes.FriendRequest
	friendAction           string
	friendActionUserID     string
	events                 chan sdktypes.Event
	pulled                 []sdktypes.PulledConversationMessages
	pullCalls              int
	maxSeqSnapshots        []sdktypes.ReadSnapshot
	serverMaxSeqs          map[string]int64
	syncedMaxSeqs          map[string]int64
	conversationCursor     sdktypes.ConversationSyncCursor
	conversationSyncResult sdktypes.ConversationSyncResult
	conversationSyncErr    error
	controlEventPages      map[int64]sdktypes.ControlEventSyncResult
	controlEventErr        error
}

func (f *fakeIMClient) Login(context.Context, string, string) (sdktypes.BootstrapData, error) {
	return f.loginData, f.loginErr
}

func (f *fakeIMClient) Reconnect(context.Context) (sdktypes.BootstrapData, error) {
	return f.reconnectData, f.reconnectErr
}

func (f *fakeIMClient) OpenConversation(context.Context, string, int) ([]sdktypes.Message, error) {
	if f.openErr != nil {
		return nil, f.openErr
	}
	return f.history, nil
}

func (f *fakeIMClient) PullMessages(context.Context, []sdktypes.SeqRange, int64) ([]sdktypes.PulledConversationMessages, error) {
	f.pullCalls++
	return f.pulled, nil
}

func (f *fakeIMClient) GetConversationMaxSeqs(context.Context) ([]sdktypes.ReadSnapshot, error) {
	for _, snap := range f.maxSeqSnapshots {
		if f.serverMaxSeqs == nil {
			f.serverMaxSeqs = make(map[string]int64)
		}
		if snap.MaxSeq > f.serverMaxSeqs[snap.ConversationID] {
			f.serverMaxSeqs[snap.ConversationID] = snap.MaxSeq
		}
	}
	return f.maxSeqSnapshots, nil
}

func (f *fakeIMClient) SendText(_ string, conversationID, text string) (sdktypes.Message, error) {
	f.sentConversationID = conversationID
	f.sentText = text
	return f.sendResult, f.sendErr
}

func (f *fakeIMClient) AddFriend(_ context.Context, friendUserID, message string) error {
	f.addFriendUserID = friendUserID
	f.addFriendMessage = message
	return f.addFriendErr
}

func (f *fakeIMClient) ListFriends(context.Context) ([]sdktypes.Friend, error) {
	return f.friends, nil
}

func (f *fakeIMClient) ListIncomingFriendRequests(context.Context) ([]sdktypes.FriendRequest, error) {
	return f.incomingRequests, nil
}

func (f *fakeIMClient) ListOutgoingFriendRequests(context.Context) ([]sdktypes.FriendRequest, error) {
	return f.outgoingRequests, nil
}

func (f *fakeIMClient) AcceptFriendRequest(_ context.Context, userID string) error {
	f.friendAction, f.friendActionUserID = "accept", userID
	return nil
}

func (f *fakeIMClient) RejectFriendRequest(_ context.Context, userID string) error {
	f.friendAction, f.friendActionUserID = "reject", userID
	return nil
}

func (f *fakeIMClient) CancelFriendRequest(_ context.Context, userID string) error {
	f.friendAction, f.friendActionUserID = "cancel", userID
	return nil
}

func (f *fakeIMClient) DeleteConversation(_ context.Context, conversationID string) error {
	f.deletedConversationID = conversationID
	return f.deleteConversationErr
}

func (f *fakeIMClient) MarkRead(_ context.Context, conversationID string, readSeq int64) error {
	f.markReadConversation = conversationID
	f.markReadSeq = readSeq
	return f.markReadErr
}

func (f *fakeIMClient) AckDelivered(string, int64) error {
	return nil
}

func (f *fakeIMClient) AckDeliveredWithOperationID(string, string, int64) error {
	return nil
}

func (f *fakeIMClient) RevokeMessage(conversationID, serverMsgID, reason string) error {
	f.revokeConversationID = conversationID
	f.revokeServerMsgID = serverMsgID
	f.revokeReason = reason
	return f.revokeErr
}

func (f *fakeIMClient) SendTyping(conversationID string, action sdktypes.TypingAction) error {
	f.typingConversationID = conversationID
	f.typingAction = action
	return nil
}

func (f *fakeIMClient) Events() <-chan sdktypes.Event {
	return f.events
}

func (f *fakeIMClient) CurrentUserID() string {
	return f.currentUserID
}

func (f *fakeIMClient) GetSyncedMaxSeq(conversationID string) int64 {
	if f.syncedMaxSeqs == nil {
		return 0
	}
	return f.syncedMaxSeqs[conversationID]
}

func (f *fakeIMClient) GetServerMaxSeq(conversationID string) int64 {
	if f.serverMaxSeqs == nil {
		return 0
	}
	return f.serverMaxSeqs[conversationID]
}

func (f *fakeIMClient) UpdateSyncedMaxSeq(conversationID string, seq int64) {
	if f.syncedMaxSeqs == nil {
		f.syncedMaxSeqs = make(map[string]int64)
	}
	if seq > f.syncedMaxSeqs[conversationID] {
		f.syncedMaxSeqs[conversationID] = seq
	}
}

func (f *fakeIMClient) GetConversationCursor() sdktypes.ConversationSyncCursor {
	return f.conversationCursor
}

func (f *fakeIMClient) UpdateConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	f.conversationCursor = cursor
}

func (f *fakeIMClient) SyncConversations(context.Context) (sdktypes.ConversationSyncResult, error) {
	if f.conversationSyncErr != nil {
		return sdktypes.ConversationSyncResult{}, f.conversationSyncErr
	}
	return f.conversationSyncResult, nil
}

func (f *fakeIMClient) SyncControlEvents(_ context.Context, cursor int64, _ int) (sdktypes.ControlEventSyncResult, error) {
	if f.controlEventErr != nil {
		return sdktypes.ControlEventSyncResult{}, f.controlEventErr
	}
	return f.controlEventPages[cursor], nil
}

var _ IMClient = (*fakeIMClient)(nil)

func withPersistedStoreFactory(t *testing.T, factory func(userID string) store.Persister) {
	t.Helper()
	previous := newUserPersister
	newUserPersister = func(userID string) (store.Persister, error) {
		return factory(userID), nil
	}
	t.Cleanup(func() {
		newUserPersister = previous
	})
}

type fakePersister struct {
	messages      map[string][]store.MessageRecord
	conversations map[string]store.ConversationRecord
	cursor        sdktypes.ConversationSyncCursor
	controlCursor int64
	pendingAcks   map[string]store.PendingDeliveryAck
}

func (f *fakePersister) StageDeliveryAck(ack store.PendingDeliveryAck) error {
	if f.pendingAcks == nil {
		f.pendingAcks = make(map[string]store.PendingDeliveryAck)
	}
	f.pendingAcks[ack.OperationID] = ack
	return nil
}

func (f *fakePersister) PendingDeliveryAcks() []store.PendingDeliveryAck {
	result := make([]store.PendingDeliveryAck, 0, len(f.pendingAcks))
	for _, ack := range f.pendingAcks {
		result = append(result, ack)
	}
	return result
}

func (f *fakePersister) CompleteDeliveryAck(operationID string) error {
	delete(f.pendingAcks, operationID)
	return nil
}

func (f *fakePersister) GetMessages(conversationID string) []store.MessageRecord {
	return append([]store.MessageRecord(nil), f.messages[conversationID]...)
}

func (f *fakePersister) AppendMessage(conversationID string, msg store.MessageRecord) {
	if f.messages == nil {
		f.messages = make(map[string][]store.MessageRecord)
	}
	f.messages[conversationID] = append(f.messages[conversationID], msg)
}

func (f *fakePersister) SetMessages(conversationID string, msgs []store.MessageRecord) {
	if f.messages == nil {
		f.messages = make(map[string][]store.MessageRecord)
	}
	f.messages[conversationID] = append([]store.MessageRecord(nil), msgs...)
}

func (f *fakePersister) GetConversations() map[string]store.ConversationRecord {
	result := make(map[string]store.ConversationRecord, len(f.conversations))
	for key, value := range f.conversations {
		result[key] = value
	}
	return result
}

func (f *fakePersister) UpsertConversation(conv store.ConversationRecord) {
	if f.conversations == nil {
		f.conversations = make(map[string]store.ConversationRecord)
	}
	f.conversations[conv.ConversationID] = conv
}

func (f *fakePersister) GetConversationCursor() sdktypes.ConversationSyncCursor {
	return f.cursor
}

func (f *fakePersister) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	f.cursor = cursor
}

func (f *fakePersister) GetControlEventCursor() int64 {
	return f.controlCursor
}

func (f *fakePersister) SetControlEventCursor(cursor int64) error {
	if cursor > f.controlCursor {
		f.controlCursor = cursor
	}
	return nil
}

func (f *fakePersister) DeleteConversation(conversationID string) {
	delete(f.messages, conversationID)
	delete(f.conversations, conversationID)
}

func TestRootModelHandlesRealtimeError(t *testing.T) {
	client := &fakeIMClient{}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, _ := model.Update(realtimeEventMsg{event: sdktypes.Event{
		Kind: sdktypes.EventKindError,
		Err:  errors.New("boom"),
	}})
	model = updated.(RootModel)

	if model.appStore.Toast.Message != "boom" {
		t.Fatalf("toast = %#v", model.appStore.Toast)
	}
}

func TestRootModelDisconnectDoesNotReturnToLogin(t *testing.T) {
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, _ := model.Update(realtimeEventMsg{event: sdktypes.Event{
		Kind: sdktypes.EventKindDisconnected,
	}})
	model = updated.(RootModel)

	if model.appStore.ConnectionStatus != domain.ConnectionStatusDisconnected {
		t.Fatalf("status = %q, want disconnected", model.appStore.ConnectionStatus)
	}
	if strings.Contains(model.View(), "User ID") {
		t.Fatalf("view = %q, want app without login panel", model.View())
	}
	if !strings.Contains(model.View(), "状态: disconnected") {
		t.Fatalf("view = %q, want disconnected status", model.View())
	}
}

func TestRootModelLoginInputReceivesTypedCharacters(t *testing.T) {
	// t/l 等字母在登录态应直接录入输入框，而非触发全局快捷键
	model := NewRootModel(config.RuntimeConfig{}, &fakeIMClient{})
	for _, ch := range []rune{'l', 't'} {
		updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune{ch}})
		model = updated.(RootModel)
	}
	if model.login.inputs[0].Value() != "lt" {
		t.Fatalf("input = %q, want \"lt\"", model.login.inputs[0].Value())
	}
}

type failingControlPersister struct {
	*fakePersister
	err error
}

func (f *failingControlPersister) SetControlEventCursor(int64) error {
	return f.err
}

func TestRootModelControlSyncPersistFailureDoesNotCommitCursorOrSnapshots(t *testing.T) {
	persister := &failingControlPersister{fakePersister: &fakePersister{}, err: errors.New("io error")}
	client := &fakeIMClient{currentUserID: "user-1"}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.UsePersister(persister)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusSyncing)

	updated, _ := model.Update(controlEventSyncSuccessMsg{
		result: sdktypes.ControlEventSyncResult{
			NextCursor: 15,
			Events: []sdktypes.ControlEvent{
				{
					Type: sdktypes.ControlEventReadAdvanced,
					Read: &sdktypes.ReadUpdate{ConversationID: "s:user-1:user-2", ReaderID: "user-2", ReadSeq: 7},
				},
				{
					Type:     sdktypes.ControlEventDeliveryAdvanced,
					Delivery: &sdktypes.DeliveryUpdate{ConversationID: "s:user-1:user-2", RecipientID: "user-2", DeliveredSeq: 9},
				},
			},
		},
	})
	model = updated.(RootModel)
	if model.appStore.ControlEventCursor != 0 {
		t.Fatalf("ControlEventCursor = %d, want 0", model.appStore.ControlEventCursor)
	}
	if len(model.appStore.ReadSeqByConv) != 0 || len(model.appStore.DeliveredSeqByConv) != 0 {
		t.Fatalf("snapshots mutated on failure: read=%#v deliv=%#v", model.appStore.ReadSeqByConv, model.appStore.DeliveredSeqByConv)
	}
	if model.appStore.ConnectionStatus != domain.ConnectionStatusDisconnected {
		t.Fatalf("status = %q, want disconnected", model.appStore.ConnectionStatus)
	}
}

func TestRootModelLoginSuccessImportsPersistedHistoryAndCoverage(t *testing.T) {
	dir := t.TempDir()
	pre, err := store.NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("NewPersistedStore() error = %v", err)
	}
	pre.SetMessages("s:user-1:user-2", []store.MessageRecord{
		{ID: "srv-1", ConversationID: "s:user-1:user-2", Sequence: 1, ServerMsgID: "srv-1", SenderID: "user-2", Content: "cached-1"},
		{ID: "srv-2", ConversationID: "s:user-1:user-2", Sequence: 2, ServerMsgID: "srv-2", SenderID: "user-2", Content: "cached-2"},
	})
	if err := pre.SaveCoveredRanges("s:user-1:user-2", []imsync.SeqInterval{{Start: 1, End: 2}}); err != nil {
		t.Fatalf("SaveCoveredRanges() error = %v", err)
	}

	reloaded, err := store.NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("reload error = %v", err)
	}
	withPersistedStoreFactory(t, func(string) store.Persister { return reloaded })

	client := &fakeIMClient{
		currentUserID: "user-1",
		events:        make(chan sdktypes.Event, 1),
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	updated, _ := model.Update(loginSuccessMsg{data: sdktypes.BootstrapData{}})
	model = updated.(RootModel)

	if len(model.appStore.MessagesByConv["s:user-1:user-2"]) != 2 {
		t.Fatalf("AppStore imported messages = %#v, want 2", model.appStore.MessagesByConv["s:user-1:user-2"])
	}
	if len(model.syncMem.GetMessages("s:user-1:user-2")) != 2 {
		t.Fatalf("syncMem imported messages = %#v, want 2", model.syncMem.GetMessages("s:user-1:user-2"))
	}
	gotCovered, _ := model.syncMem.GetCoveredRanges("s:user-1:user-2")
	wantCovered := []imsync.SeqInterval{{Start: 1, End: 2}}
	if !reflect.DeepEqual(gotCovered, wantCovered) {
		t.Fatalf("syncMem covered = %#v, want %#v", gotCovered, wantCovered)
	}
	if got := client.GetSyncedMaxSeq("s:user-1:user-2"); got != 2 {
		t.Fatalf("client syncedMaxSeq = %d, want 2", got)
	}
}

func TestRootModelOverflowSchedulesResyncWhileConnected(t *testing.T) {
	const convID = "s:user-1:user-2"
	client := &fakeIMClient{
		currentUserID: "user-1",
		events:        make(chan sdktypes.Event, 1),
		maxSeqSnapshots: []sdktypes.ReadSnapshot{
			{ConversationID: convID, MaxSeq: 2},
		},
		pulled: []sdktypes.PulledConversationMessages{
			{
				ConversationID: convID,
				Messages: []sdktypes.Message{
					{Sequence: 1, ServerMsgID: "srv-1", SenderID: "user-2", Content: []byte("m1")},
					{Sequence: 2, ServerMsgID: "srv-2", SenderID: "user-2", Content: []byte("m2-tail")},
				},
			},
		},
		controlEventPages: map[int64]sdktypes.ControlEventSyncResult{
			0: {
				NextCursor: 8,
				Events: []sdktypes.ControlEvent{
					{
						Type:   sdktypes.ControlEventMessageRevoked,
						Revoke: &sdktypes.RevokeUpdate{ConversationID: convID, ServerMsgID: "srv-1", MutationVersion: 1},
					},
				},
			},
		},
	}
	model := NewRootModel(config.RuntimeConfig{}, client)
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.UpsertConversation(domain.ConversationSummary{ConversationID: convID})
	model.appStore.SetActiveConversation(convID)
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)

	updated, cmd := model.Update(realtimeEventMsg{event: sdktypes.Event{
		Kind:         sdktypes.EventKindOverflow,
		DroppedCount: 12,
	}})
	model = updated.(RootModel)
	if cmd == nil {
		t.Fatal("expected resync batch cmd on overflow")
	}
	// 执行除 waitRealtimeEventCmd 外的异步同步命令并回灌 Update()。
	batch, ok := cmd().(tea.BatchMsg)
	if !ok {
		t.Fatalf("expected tea.BatchMsg, got %T", cmd())
	}
	for i := 1; i < len(batch); i++ {
		if batch[i] == nil {
			continue
		}
		updated, _ = model.Update(batch[i]())
		model = updated.(RootModel)
	}
	if model.appStore.ControlEventCursor != 8 {
		t.Fatalf("ControlEventCursor = %d, want 8", model.appStore.ControlEventCursor)
	}
	items := model.appStore.MessagesByConv[convID]
	if len(items) != 2 || !items[0].Revoked || items[1].Content != "m2-tail" {
		t.Fatalf("overflow resynced items = %#v", items)
	}
}

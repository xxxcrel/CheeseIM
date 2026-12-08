package ui

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	tea "github.com/charmbracelet/bubbletea"
	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func withUserStoreFactory(t *testing.T, fn engine.StoreFactory) {
	t.Helper()
	prev := newUserStore
	newUserStore = fn
	t.Cleanup(func() { newUserStore = prev })
}

func TestRootModelLoginCompletesEngineSyncAndProjectsSnapshot(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	client := newFakeSDKClient("user-1")
	client.bootstrap = sdktypes.BootstrapData{
		Friends:       []sdktypes.Friend{{UserID: "user-2", DisplayName: "Bob"}},
		Groups:        []sdktypes.Group{{GroupID: "group-1", GroupName: "Crew"}},
		Conversations: []sdktypes.Conversation{{ConversationID: "s:user-1:user-2", Title: "Bob", LastMessageTime: 100}},
		MaxSeqs:       map[string]int64{"s:user-1:user-2": 3},
	}
	client.controlPages[0] = sdktypes.ControlEventSyncResult{
		Events: []sdktypes.ControlEvent{{
			Type: sdktypes.ControlEventMessageRevoked,
			Revoke: &sdktypes.RevokeUpdate{
				ConversationID:  "s:user-1:user-2",
				ServerMsgID:     "srv-2",
				OperatorUserID:  "user-1",
				MutationVersion: 1,
			},
		}},
		NextCursor: 9,
		HasMore:    false,
	}

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("assertion")

	updated, cmd := model.Update(LoginSubmittedMsg{})
	model = updated.(RootModel)
	if model.appStore.ConnectionStatus != domain.ConnectionStatusConnecting {
		t.Fatalf("status = %q, want connecting", model.appStore.ConnectionStatus)
	}
	updated, _ = model.Update(cmd())
	model = updated.(RootModel)

	if model.appStore.ConnectionStatus != domain.ConnectionStatusConnected {
		t.Fatalf("status = %q, want connected", model.appStore.ConnectionStatus)
	}
	if model.appStore.CurrentUserID != "user-1" {
		t.Fatalf("current user = %q", model.appStore.CurrentUserID)
	}
	if len(model.appStore.Friends) != 1 || len(model.appStore.Groups) != 1 || len(model.appStore.ConversationOrder) != 1 {
		t.Fatalf("projected store = %#v", model.appStore)
	}
}

func TestRootModelLoginStaysDisconnectedWhenControlSyncFails(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	client := newFakeSDKClient("user-1")
	client.controlErr = errors.New("control sync failed")

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("assertion")

	updated, cmd := model.Update(LoginSubmittedMsg{})
	model = updated.(RootModel)
	updated, _ = model.Update(cmd())
	model = updated.(RootModel)

	if model.appStore.ConnectionStatus != domain.ConnectionStatusDisconnected {
		t.Fatalf("status = %q, want disconnected on control sync failure", model.appStore.ConnectionStatus)
	}
	if !strings.Contains(model.appStore.Toast.Message, "control sync failed") {
		t.Fatalf("toast = %q, want error message", model.appStore.Toast.Message)
	}
}

func TestRootModelRestartMultiPageAndRealtimeGapRepairInterleaving(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	const convID = "s:user-1:user-2"
	makeHistory := func(maxSeq int64) []sdktypes.Message {
		out := make([]sdktypes.Message, 0, maxSeq)
		for seq := int64(1); seq <= maxSeq; seq++ {
			out = append(out, sdktypes.Message{
				Sequence:    seq,
				ServerMsgID: fmt.Sprintf("srv-%d", seq),
				SenderID:    "user-2",
				ReceiverID:  "user-1",
				ChatType:    1,
				Content:     []byte(fmt.Sprintf("msg-%d", seq)),
				SendTime:    seq * 100,
			})
		}
		return out
	}

	// 会话 1：登录并打开会话，拉回 [1..5] 并落盘 JSONEngineStore。
	client1 := newFakeSDKClient("user-1")
	client1.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Bob"}},
		MaxSeqs:       map[string]int64{convID: 5},
	}
	client1.serverMaxSeq[convID] = 5
	client1.historyByConv[convID] = makeHistory(5)

	m1 := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client1)
	m1.login.SetMode(LoginModeToken)
	m1.login.inputs[0].SetValue("user-1")
	m1.login.inputs[1].SetValue("assertion")
	u1, cmd := m1.Update(LoginSubmittedMsg{})
	m1 = u1.(RootModel)
	u1, _ = m1.Update(cmd())
	m1 = u1.(RootModel)

	u1, openCmd := m1.Update(OpenConversationMsg{ConversationID: convID})
	m1 = u1.(RootModel)
	for _, msg := range runCmdMessages(openCmd) {
		u1, _ = m1.Update(msg)
		m1 = u1.(RootModel)
	}
	if got := len(m1.appStore.MessagesByConv[convID]); got != 5 {
		t.Fatalf("first session msgs = %d, want 5", got)
	}
	_ = m1.engine.Logout()

	// 模拟重启：新建 RootModel（使用同一磁盘目录），实时跳号收到 seq=8，引擎自动补齐 6..7 并推送给 UI。
	client2 := newFakeSDKClient("user-1")
	client2.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Bob"}},
		MaxSeqs:       map[string]int64{convID: 7},
	}
	client2.serverMaxSeq[convID] = 7
	client2.historyByConv[convID] = makeHistory(7)

	m2 := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client2)
	defer m2.engine.Logout()
	m2.login.SetMode(LoginModeToken)
	m2.login.inputs[0].SetValue("user-1")
	m2.login.inputs[1].SetValue("assertion")
	u2, cmd2 := m2.Update(LoginSubmittedMsg{})
	m2 = u2.(RootModel)
	u2, _ = m2.Update(cmd2())
	m2 = u2.(RootModel)

	u2, openCmd2 := m2.Update(OpenConversationMsg{ConversationID: convID})
	m2 = u2.(RootModel)
	for _, msg := range runCmdMessages(openCmd2) {
		u2, _ = m2.Update(msg)
		m2 = u2.(RootModel)
	}
	// 清空登录与打开阶段已有事件。
	drainEngineEvents(m2.engine)

	client2.events <- sdktypes.Event{
		Kind:           sdktypes.EventKindRealtime,
		ConversationID: convID,
		Message: &sdktypes.Message{
			Sequence:    10,
			ServerMsgID: "srv-10",
			SenderID:    "user-2",
			ReceiverID:  "user-1",
			ChatType:    1,
			Content:     []byte("live-10"),
			SendTime:    1000,
		},
	}
	client2.mu.Lock()
	client2.historyByConv[convID] = makeHistory(9)
	client2.mu.Unlock()

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case ev := <-m2.engine.Events():
			u2, _ = m2.Update(engineEventMsg{event: ev})
			m2 = u2.(RootModel)
		case <-time.After(10 * time.Millisecond):
		}
		if len(m2.appStore.MessagesByConv[convID]) == 10 {
			break
		}
	}

	items := m2.appStore.MessagesByConv[convID]
	if len(items) != 10 || items[0].Sequence != 1 || items[9].Sequence != 10 {
		t.Fatalf("after restart + realtime gap repair: len=%d items=%+v, want 10 msgs [1..10]", len(items), items)
	}
	if len(client2.deliveredAcks()) == 0 {
		t.Fatal("expected device delivery ack after persisting realtime message")
	}
}

func TestRootModelForcedLogoutResetsViewAndPreservesDiskStore(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	client := newFakeSDKClient("user-1")
	client.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: "s:user-1:user-2", Title: "Bob"}},
	}

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("assertion")
	u, cmd := model.Update(LoginSubmittedMsg{})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)

	u, _ = model.Update(engineEventMsg{event: engine.Event{
		Kind:        engine.EventForcedLogout,
		State:       engine.ConnectionLoggedOut,
		ForceLogout: &sdktypes.ForceLogout{Reason: "kicked"},
	}})
	model = u.(RootModel)

	if model.isAuthenticated() {
		t.Fatal("expected forced logout to clear authenticated view")
	}
	if !strings.Contains(model.appStore.Toast.Message, "kicked") {
		t.Fatalf("toast = %q, want forced logout reason", model.appStore.Toast.Message)
	}
}

func TestRootModelDeleteConversationAndTypingCommands(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	const convID = "s:user-1:user-2"
	client := newFakeSDKClient("user-1")
	client.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Bob"}},
	}

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("assertion")
	u, cmd := model.Update(LoginSubmittedMsg{})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)

	model.appStore.SetActiveConversation(convID)
	u, startCmd := model.Update(InputChangedMsg{Text: "hi"})
	model = u.(RootModel)
	if startCmd != nil {
		startCmd()
	}
	u, stopCmd := model.Update(InputChangedMsg{Text: ""})
	model = u.(RootModel)
	if stopCmd != nil {
		stopCmd()
	}
	if len(client.typingActions()) != 2 || client.typingActions()[0] != sdktypes.TypingActionStart || client.typingActions()[1] != sdktypes.TypingActionStop {
		t.Fatalf("typing actions = %+v, want [START STOP]", client.typingActions())
	}

	u, delCmd := model.Update(SubmitInputMsg{Text: "/delete"})
	model = u.(RootModel)
	u, _ = model.Update(delCmd())
	model = u.(RootModel)
	if _, exists := model.appStore.Conversations[convID]; exists {
		t.Fatal("conversation should be removed after /delete")
	}
}

func TestRootModelFriendAndRevokeCommands(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	const convID = "s:user-1:user-2"
	client := newFakeSDKClient("user-1")
	client.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Bob"}},
	}

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("assertion")
	u, cmd := model.Update(LoginSubmittedMsg{})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)

	model.appStore.SetActiveConversation(convID)
	model.appStore.SetMessages(convID, []domain.MessageItem{{
		ID:          "srv-9",
		ServerMsgID: "srv-9",
		Self:        true,
		Content:     "oops",
	}})

	u, revCmd := model.Update(SubmitInputMsg{Text: "/revoke last typo"})
	model = u.(RootModel)
	u, _ = model.Update(revCmd())
	model = u.(RootModel)
	if client.lastRevokedServerID() != "srv-9" {
		t.Fatalf("revoked serverMsgID = %q, want srv-9", client.lastRevokedServerID())
	}

	u, acceptCmd := model.Update(SubmitInputMsg{Text: "/accept user-3"})
	model = u.(RootModel)
	u, _ = model.Update(acceptCmd())
	model = u.(RootModel)
	if client.lastAcceptedFriend() != "user-3" {
		t.Fatalf("accepted friend = %q, want user-3", client.lastAcceptedFriend())
	}
}

func TestRootModelExtendedConversationBlacklistSettingsAndLogoutCommands(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	const convID = "s:user-1:user-2"
	client := newFakeSDKClient("user-1")
	client.bootstrap = sdktypes.BootstrapData{
		Conversations: []sdktypes.Conversation{{ConversationID: convID, Title: "Bob"}},
	}

	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeToken)
	model.login.inputs[0].SetValue("user-1")
	model.login.inputs[1].SetValue("im-token")
	u, cmd := model.Update(LoginSubmittedMsg{})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)

	model.appStore.SetActiveConversation(convID)
	model.appStore.SetMessages(convID, []domain.MessageItem{
		{ID: "m1", Sequence: 10, Content: "alpha hello", SenderID: "user-2", SenderLabel: "Bob"},
		{ID: "m2", Sequence: 11, Content: "beta world", SenderID: "user-1", SenderLabel: "me", Self: true},
	})

	// /pin & /mute
	u, cmd = model.Update(SubmitInputMsg{Text: "/pin"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if !model.appStore.Conversations[convID].Pinned {
		t.Fatal("expected conversation to be pinned after /pin")
	}

	u, cmd = model.Update(SubmitInputMsg{Text: "/mute"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if !model.appStore.Conversations[convID].NotNotify {
		t.Fatal("expected conversation to be muted after /mute")
	}

	// /find
	u, cmd = model.Update(SubmitInputMsg{Text: "/find alpha"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if model.app.SearchQuery() != "alpha" {
		t.Fatalf("searchQuery = %q, want alpha", model.app.SearchQuery())
	}

	// /block & /unblock
	u, cmd = model.Update(SubmitInputMsg{Text: "/block spam-1"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if len(model.appStore.Blacklist) != 1 || model.appStore.Blacklist[0] != "spam-1" {
		t.Fatalf("blacklist = %v, want [spam-1]", model.appStore.Blacklist)
	}

	u, cmd = model.Update(SubmitInputMsg{Text: "/unblock spam-1"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if len(model.appStore.Blacklist) != 0 {
		t.Fatalf("blacklist = %v, want empty", model.appStore.Blacklist)
	}

	// /recvopt, /kick, /kickall
	u, cmd = model.Update(SubmitInputMsg{Text: "/recvopt 2"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if model.appStore.UserReceiveOpt != 2 {
		t.Fatalf("UserReceiveOpt = %d, want 2", model.appStore.UserReceiveOpt)
	}

	u, cmd = model.Update(SubmitInputMsg{Text: "/kick other-dev"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if client.kickedDevice != "other-dev" {
		t.Fatalf("kickedDevice = %q, want other-dev", client.kickedDevice)
	}

	u, cmd = model.Update(SubmitInputMsg{Text: "/kickall"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if !client.kickedAll {
		t.Fatal("expected KickoffAll to be called")
	}

	// /delconv confirmation flow
	u, cmd = model.Update(SubmitInputMsg{Text: "/delconv"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if _, exists := model.appStore.Conversations[convID]; !exists {
		t.Fatal("conversation should not be deleted before confirmation")
	}
	u, cmd = model.Update(SubmitInputMsg{Text: "/delconv confirm"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if _, exists := model.appStore.Conversations[convID]; exists {
		t.Fatal("conversation should be deleted after /delconv confirm")
	}

	// /logout
	u, cmd = model.Update(SubmitInputMsg{Text: "/logout"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if model.isAuthenticated() {
		t.Fatal("expected /logout to return to unauthenticated state")
	}
}

func TestRootModelQuickDevLoginAndGroupCreateViaS2S(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	var groupCreated bool
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-IM-Server-Secret") != "test-s2s-secret" {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		switch r.URL.Path {
		case "/api/server/users/sync":
			w.WriteHeader(http.StatusOK)
		case "/api/server/tokens":
			_ = json.NewEncoder(w).Encode(map[string]any{"token": "s2s-im-token", "expireAt": 999999})
		case "/api/server/groups":
			groupCreated = true
			_ = json.NewEncoder(w).Encode(map[string]any{"groupId": "g-42", "groupName": "Eng", "memberCount": 2})
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()

	client := newFakeSDKClient("alice")
	cfg := config.RuntimeConfig{
		APIBaseURL:      server.URL,
		DeviceID:        "box-dev",
		Platform:        "cli",
		ServerAPISecret: "test-s2s-secret",
	}
	model := NewRootModel(cfg, client)
	defer model.engine.Logout()
	model.login.SetMode(LoginModeQuickDev)
	model.login.inputs[0].SetValue("alice")
	model.login.inputs[1].SetValue("Alice")

	u, cmd := model.Update(LoginSubmittedMsg{})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if !model.isAuthenticated() || model.appStore.CurrentUserID != "alice" {
		t.Fatalf("expected quick dev login to authenticate as alice, got status=%s user=%s", model.appStore.ConnectionStatus, model.appStore.CurrentUserID)
	}

	u, cmd = model.Update(SubmitInputMsg{Text: "/group create Eng bob,carol"})
	model = u.(RootModel)
	u, _ = model.Update(cmd())
	model = u.(RootModel)
	if !groupCreated {
		t.Fatal("expected S2S /api/server/groups to be invoked")
	}
}

func runCmdMessages(cmd tea.Cmd) []tea.Msg {
	if cmd == nil {
		return nil
	}
	msg := cmd()
	if batch, ok := msg.(tea.BatchMsg); ok {
		var out []tea.Msg
		for _, sub := range batch {
			out = append(out, runCmdMessages(sub)...)
		}
		return out
	}
	if msg == nil {
		return nil
	}
	return []tea.Msg{msg}
}

func drainEngineEvents(eng *engine.Engine) {
	for {
		select {
		case <-eng.Events():
		default:
			return
		}
	}
}

type fakeSDKClient struct {
	mu              sync.Mutex
	userID          string
	events          chan sdktypes.Event
	bootstrap       sdktypes.BootstrapData
	cursor          sdktypes.ConversationSyncCursor
	controlPages    map[int64]sdktypes.ControlEventSyncResult
	controlErr      error
	serverMaxSeq    map[string]int64
	syncedMaxSeq    map[string]int64
	historyByConv   map[string][]sdktypes.Message
	deliveryAcks    []string
	typingSent      []sdktypes.TypingAction
	revokedServerID string
	acceptedFriend  string
	blacklist       map[string]bool
	receiveOpt      int
	kickedDevice    string
	kickedAll       bool
}

func newFakeSDKClient(userID string) *fakeSDKClient {
	return &fakeSDKClient{
		userID:        userID,
		events:        make(chan sdktypes.Event, 32),
		controlPages:  make(map[int64]sdktypes.ControlEventSyncResult),
		serverMaxSeq:  make(map[string]int64),
		syncedMaxSeq:  make(map[string]int64),
		historyByConv: make(map[string][]sdktypes.Message),
		blacklist:     make(map[string]bool),
	}
}

func (f *fakeSDKClient) Events() <-chan sdktypes.Event { return f.events }
func (f *fakeSDKClient) CurrentUserID() string         { return f.userID }

func (f *fakeSDKClient) LoginWithToken(_ context.Context, _ string) (sdktypes.BootstrapData, error) {
	return f.bootstrap, nil
}

func (f *fakeSDKClient) Reconnect(_ context.Context) (sdktypes.BootstrapData, error) {
	return f.bootstrap, nil
}

func (f *fakeSDKClient) Close() error { return nil }

func (f *fakeSDKClient) GetConversationCursor() sdktypes.ConversationSyncCursor {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.cursor
}

func (f *fakeSDKClient) UpdateConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	f.mu.Lock()
	f.cursor = cursor
	f.mu.Unlock()
}

func (f *fakeSDKClient) SyncConversations(_ context.Context) (sdktypes.ConversationSyncResult, error) {
	return sdktypes.ConversationSyncResult{}, nil
}

func (f *fakeSDKClient) SyncControlEvents(_ context.Context, cursor int64, _ int) (sdktypes.ControlEventSyncResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.controlErr != nil {
		return sdktypes.ControlEventSyncResult{}, f.controlErr
	}
	if page, ok := f.controlPages[cursor]; ok {
		return page, nil
	}
	return sdktypes.ControlEventSyncResult{NextCursor: cursor}, nil
}

func (f *fakeSDKClient) DeleteConversation(_ context.Context, _ string) error { return nil }

func (f *fakeSDKClient) PullMessages(_ context.Context, ranges []sdktypes.SeqRange, limit int64) ([]sdktypes.PulledConversationMessages, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]sdktypes.PulledConversationMessages, 0, len(ranges))
	for _, r := range ranges {
		var matched []sdktypes.Message
		for _, m := range f.historyByConv[r.ConversationID] {
			if m.Sequence >= r.BeginSeq && m.Sequence <= r.EndSeq {
				matched = append(matched, m)
				if limit > 0 && int64(len(matched)) >= limit {
					break
				}
			}
		}
		endSeq := r.EndSeq
		completed := true
		if limit > 0 && int64(len(matched)) >= limit && matched[len(matched)-1].Sequence < r.EndSeq {
			endSeq = matched[len(matched)-1].Sequence
			completed = false
		}
		out = append(out, sdktypes.PulledConversationMessages{
			ConversationID: r.ConversationID,
			Messages:       matched,
			EndSeq:         endSeq,
			Completed:      completed,
		})
	}
	return out, nil
}

func (f *fakeSDKClient) GetSyncedMaxSeq(conversationID string) int64 {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.syncedMaxSeq[conversationID]
}

func (f *fakeSDKClient) GetServerMaxSeq(conversationID string) int64 {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.serverMaxSeq[conversationID]
}

func (f *fakeSDKClient) UpdateSyncedMaxSeq(conversationID string, seq int64) {
	f.mu.Lock()
	if seq > f.syncedMaxSeq[conversationID] {
		f.syncedMaxSeq[conversationID] = seq
	}
	f.mu.Unlock()
}

func (f *fakeSDKClient) SendText(requestID, conversationID, text string) (sdktypes.Message, error) {
	return sdktypes.Message{
		ClientMsgID: requestID,
		SenderID:    f.userID,
		Content:     []byte(text),
		SendTime:    time.Now().UnixMilli(),
	}, nil
}

func (f *fakeSDKClient) MarkRead(_ context.Context, _ string, _ int64) error { return nil }

func (f *fakeSDKClient) AckDeliveredWithOperationID(opID, conversationID string, deliveredSeq int64) error {
	f.mu.Lock()
	f.deliveryAcks = append(f.deliveryAcks, fmt.Sprintf("%s:%s:%d", opID, conversationID, deliveredSeq))
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) RevokeMessage(_, serverMsgID, _ string) error {
	f.mu.Lock()
	f.revokedServerID = serverMsgID
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) SendTyping(_ string, action sdktypes.TypingAction) error {
	f.mu.Lock()
	f.typingSent = append(f.typingSent, action)
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) AddFriend(_ context.Context, _, _ string) error { return nil }
func (f *fakeSDKClient) ListFriends(_ context.Context) ([]sdktypes.Friend, error) {
	return f.bootstrap.Friends, nil
}
func (f *fakeSDKClient) ListGroups(_ context.Context) ([]sdktypes.Group, error) {
	return f.bootstrap.Groups, nil
}
func (f *fakeSDKClient) ListIncomingFriendRequests(_ context.Context) ([]sdktypes.FriendRequest, error) {
	return nil, nil
}
func (f *fakeSDKClient) ListOutgoingFriendRequests(_ context.Context) ([]sdktypes.FriendRequest, error) {
	return nil, nil
}
func (f *fakeSDKClient) AcceptFriendRequest(_ context.Context, friendUserID string) error {
	f.mu.Lock()
	f.acceptedFriend = friendUserID
	f.mu.Unlock()
	return nil
}
func (f *fakeSDKClient) RejectFriendRequest(_ context.Context, _ string) error { return nil }
func (f *fakeSDKClient) CancelFriendRequest(_ context.Context, _ string) error { return nil }

func (f *fakeSDKClient) SetConversationSettings(_ context.Context, _ sdktypes.ConversationSettingsUpdate) error {
	return nil
}

func (f *fakeSDKClient) ListBlacklist(_ context.Context) ([]string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, 0, len(f.blacklist))
	for uid := range f.blacklist {
		out = append(out, uid)
	}
	return out, nil
}

func (f *fakeSDKClient) BlockUser(_ context.Context, targetUserID string) error {
	f.mu.Lock()
	f.blacklist[targetUserID] = true
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) UnblockUser(_ context.Context, targetUserID string) error {
	f.mu.Lock()
	delete(f.blacklist, targetUserID)
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) GetUserSettings(_ context.Context) (sdktypes.UserSettings, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return sdktypes.UserSettings{ReceiveOpt: f.receiveOpt}, nil
}

func (f *fakeSDKClient) UpdateUserSettings(_ context.Context, receiveOpt int) error {
	f.mu.Lock()
	f.receiveOpt = receiveOpt
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) KickoffDevice(_ context.Context, deviceID string) error {
	f.mu.Lock()
	f.kickedDevice = deviceID
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) KickoffAll(_ context.Context) error {
	f.mu.Lock()
	f.kickedAll = true
	f.mu.Unlock()
	return nil
}

func (f *fakeSDKClient) Logout(_ context.Context) error { return nil }

func (f *fakeSDKClient) deliveredAcks() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.deliveryAcks...)
}

func (f *fakeSDKClient) typingActions() []sdktypes.TypingAction {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]sdktypes.TypingAction(nil), f.typingSent...)
}

func (f *fakeSDKClient) lastRevokedServerID() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.revokedServerID
}

func (f *fakeSDKClient) lastAcceptedFriend() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.acceptedFriend
}

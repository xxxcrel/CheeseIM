package ui

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	tea "github.com/charmbracelet/bubbletea"
	"github.com/charmbracelet/lipgloss"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"

	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/devauth"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
)

type loginSuccessMsg struct {
	session       engine.SessionSnapshot
	conversations []engine.ConversationRecord
	roster        engine.RosterSnapshot
}

type loginErrorMsg struct {
	err error
}

type appErrorMsg struct {
	err error
}

type historyLoadedMsg struct {
	conversationID string
	items          []engine.MessageRecord
	conversations  []engine.ConversationRecord
}

type sendMessageSuccessMsg struct {
	conversationID string
	item           engine.MessageRecord
}

type addFriendSuccessMsg struct {
	friendUserID string
}

type revokeRequestedMsg struct {
	serverMsgID string
}

type conversationDeletedMsg struct {
	conversationID string
}

type rosterLoadedMsg struct {
	roster engine.RosterSnapshot
}

type friendActionSuccessMsg struct {
	action string
	userID string
}

var newUserStore engine.StoreFactory = func(userID string) (engine.Store, error) {
	return store.NewJSONEngineStoreForUser("", userID)
}

// IMClient 与 sdks/go/engine.SDKClient 保持同一契约，供 *client.Client 直接满足。
type IMClient = engine.SDKClient

// RootModel 是 CheeseBox 的顶层 TUI 控制器。
// 通用 IM 协议、持久化、同步、控制事件分页、送达确认与输入中状态全部归属 sdks/go/engine，
// 本控制器仅负责将 Bubble Tea 交互委托给 Engine，并将 Engine 事件单向投影到 AppStore。
type RootModel struct {
	cfg                config.RuntimeConfig
	login              LoginModel
	app                AppModel
	engine             *engine.Engine
	appStore           *store.AppStore
	theme              ThemeName
	locale             LocaleName
	expanded           bool
	debugLog           *DebugLogModel
	width              int
	height             int
	typingActive       bool
	typingConversation string
}

func NewRootModel(cfg config.RuntimeConfig, client IMClient) RootModel {
	eng := engine.New(client, engine.Config{
		DeviceID: cfg.DeviceID,
		StoreFactory: func(userID string) (engine.Store, error) {
			return newUserStore(userID)
		},
	})
	return NewRootModelWithEngine(cfg, eng)
}

func NewRootModelWithEngine(cfg config.RuntimeConfig, eng *engine.Engine) RootModel {
	appStore := store.New()
	root := RootModel{
		cfg:      cfg,
		login:    NewLoginModel(),
		appStore: appStore,
		app:      NewAppModel(appStore, cfg),
		engine:   eng,
		theme:    defaultTheme().Name,
		locale:   defaultLocale(),
		expanded: false,
		debugLog: NewDebugLogModel(),
	}
	root.login.SetTheme(root.theme)
	root.appStore.SetConnectionStatus(domain.ConnectionStatusLoggedOut)
	root.login.SetLocale(root.locale)
	root.app.SetTheme(root.theme)
	root.app.SetLocale(root.locale)
	root.app.SetExpanded(root.expanded)
	root.debugLog.SetEnabled(false)
	root.app.SetDebugLog(root.debugLog)
	return root
}

func (m RootModel) Init() tea.Cmd {
	return m.login.Init()
}

func (m RootModel) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	if sizeMsg, ok := msg.(tea.WindowSizeMsg); ok {
		m.width, m.height = sizeMsg.Width, sizeMsg.Height
		m.app.SetSize(sizeMsg.Width, sizeMsg.Height)
		debugWidth := debugPanelWidth
		debugHeight := sizeMsg.Height - 2
		if debugWidth > sizeMsg.Width/3 {
			debugWidth = sizeMsg.Width / 3
		}
		if debugHeight < 15 {
			debugHeight = 15
		}
		m.debugLog.SetSize(debugWidth, debugHeight)
		return m, nil
	}
	if keyMsg, ok := msg.(tea.KeyMsg); ok {
		switch keyMsg.Type {
		case tea.KeyCtrlF:
			m.expanded = !m.expanded
			m.app.SetExpanded(m.expanded)
			return m, nil
		case tea.KeyCtrlD:
			m.debugLog.Toggle()
			return m, nil
		}
	}

	switch msg := msg.(type) {
	case LoginSubmittedMsg:
		m.appStore.SetConnectionStatus(domain.ConnectionStatusConnecting)
		return m, m.loginCmd(m.login.Values())
	case loginSuccessMsg:
		m.appStore.SetCurrentUserID(msg.session.UserID)
		m.appStore.SetConnectionStatus(mapConnectionState(msg.session.State))
		m.appStore.ApplyConversations(msg.conversations)
		m.appStore.ApplyRoster(msg.roster)
		m.appStore.ClearToast()
		return m, m.waitEngineEventCmd()
	case OpenConversationMsg:
		prevTypingCmd := m.stopTypingCmd()
		m.typingActive = false
		m.typingConversation = ""
		m.appStore.SetActiveConversation(msg.ConversationID)
		m.engine.SetActiveConversation(msg.ConversationID)
		return m, tea.Batch(prevTypingCmd, m.openConversationCmd(msg.ConversationID))
	case historyLoadedMsg:
		m.appStore.ApplyMessages(msg.conversationID, msg.items)
		if len(msg.conversations) > 0 {
			m.appStore.ApplyConversations(msg.conversations)
		}
		return m, nil
	case SubmitInputMsg:
		m.typingActive = false
		m.typingConversation = ""
		return m, m.submitInputCmd(strings.TrimSpace(msg.Text))
	case InputChangedMsg:
		return m.handleInputChanged(msg.Text)
	case sendMessageSuccessMsg:
		m.appStore.UpsertMessages(msg.conversationID, []engine.MessageRecord{msg.item})
		if conv, ok, err := m.engine.Conversation(msg.conversationID); err == nil && ok {
			m.appStore.ApplyConversation(conv)
		}
		return m, nil
	case addFriendSuccessMsg:
		m.appStore.PushToast(domain.ToastKindInfo, "friend request sent: "+msg.friendUserID)
		return m, nil
	case friendActionSuccessMsg:
		m.appStore.PushToast(domain.ToastKindInfo, fmt.Sprintf("friend request %s: %s", msg.action, msg.userID))
		return m, nil
	case rosterLoadedMsg:
		m.appStore.ApplyRoster(msg.roster)
		return m, nil
	case revokeRequestedMsg:
		m.appStore.PushToast(domain.ToastKindInfo, "revoke requested: "+msg.serverMsgID)
		return m, nil
	case conversationDeletedMsg:
		m.appStore.RemoveConversation(msg.conversationID)
		m.appStore.PushToast(domain.ToastKindInfo, "conversation deleted: "+msg.conversationID)
		return m, nil
	case engineEventMsg:
		return m.handleEngineEvent(msg.event)
	case loginErrorMsg:
		m.appStore.SetConnectionStatus(mapConnectionState(m.engine.Session().State))
		m.appStore.PushToast(domain.ToastKindError, msg.err.Error())
		return m, nil
	case appErrorMsg:
		m.appStore.PushToast(domain.ToastKindError, msg.err.Error())
		return m, nil
	case ReconnectMsg:
		if m.engine.Session().UserID == "" {
			return m, nil
		}
		m.appStore.SetConnectionStatus(domain.ConnectionStatusConnecting)
		return m, m.reconnectCmd()
	}

	if !m.isAuthenticated() {
		updated, cmd := m.login.Update(msg)
		m.login = updated.(LoginModel)
		return m, cmd
	}

	updated, cmd := m.app.Update(msg)
	m.app = updated.(AppModel)
	return m, cmd
}

func (m RootModel) View() string {
	if !m.isAuthenticated() {
		w, h := m.width, m.height
		if w <= 0 {
			w = 80
		}
		if h <= 0 {
			h = 24
		}
		if m.debugLog.width <= 0 {
			m.debugLog.SetSize(40, h)
		}
		content := m.login.View()
		if m.appStore.Toast.Message != "" {
			content += "\n" + m.appStore.Toast.Message
		}
		return lipgloss.Place(w, h, lipgloss.Center, lipgloss.Center, content)
	}

	view := m.app.View()
	if m.appStore.Toast.Message != "" {
		view += "\n" + m.appStore.Toast.Message
	}
	return view
}

func (m RootModel) loginCmd(values []string) tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		userID := ""
		token := ""
		if len(values) > 0 {
			userID = strings.TrimSpace(values[0])
		}
		if len(values) > 1 {
			token = strings.TrimSpace(values[1])
		}
		if token == "" && userID != "" {
			secret := strings.TrimSpace(os.Getenv("CHEESEIM_TOKEN_SECRET"))
			if secret != "" {
				deviceID := m.cfg.DeviceID
				if deviceID == "" {
					deviceID = "cheesebox-dev"
				}
				jti := fmt.Sprintf("box-%d", time.Now().UnixNano())
				generated, err := devauth.GenerateIMToken(userID, deviceID, 8, secret, jti, time.Now(), 24*time.Hour)
				if err != nil {
					return loginErrorMsg{err: err}
				}
				token = generated
			}
		}
		session, err := m.engine.LoginWithToken(ctx, token)
		if err != nil {
			return loginErrorMsg{err: err}
		}
		convs, _ := m.engine.Conversations()
		return loginSuccessMsg{
			session:       session,
			conversations: convs,
			roster:        m.engine.Roster(),
		}
	}
}

func (m RootModel) reconnectCmd() tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		session, err := m.engine.Reconnect(ctx)
		if err != nil {
			return loginErrorMsg{err: err}
		}
		convs, _ := m.engine.Conversations()
		return loginSuccessMsg{
			session:       session,
			conversations: convs,
			roster:        m.engine.Roster(),
		}
	}
}

func (m RootModel) openConversationCmd(conversationID string) tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		items, err := m.engine.OpenConversation(ctx, conversationID, 50)
		if err != nil {
			return appErrorMsg{err: err}
		}
		var maxSeq int64
		for _, item := range items {
			if item.Sequence > maxSeq {
				maxSeq = item.Sequence
			}
		}
		if maxSeq > 0 {
			_ = m.engine.MarkRead(ctx, conversationID, maxSeq)
		}
		convs, _ := m.engine.Conversations()
		return historyLoadedMsg{
			conversationID: conversationID,
			items:          items,
			conversations:  convs,
		}
	}
}

func (m RootModel) submitInputCmd(text string) tea.Cmd {
	if text == "" {
		return nil
	}
	if strings.HasPrefix(text, "/addfriend") {
		return m.addFriendCmd(text)
	}
	if strings.HasPrefix(text, "/chat") {
		return m.openDirectChatCmd(text)
	}
	if strings.HasPrefix(text, "/revoke") {
		return m.revokeMessageCmd(text)
	}
	if text == "/delete" {
		return m.deleteConversationCmd()
	}
	if text == "/requests" {
		return m.refreshRosterCmd()
	}
	if strings.HasPrefix(text, "/accept") || strings.HasPrefix(text, "/reject") || strings.HasPrefix(text, "/cancel") {
		return m.handleFriendRequestCmd(text)
	}
	if m.appStore.ActiveConversation == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	return m.sendMessageCmd(text)
}

func (m RootModel) deleteConversationCmd() tea.Cmd {
	conversationID := m.appStore.ActiveConversation
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := m.engine.DeleteConversation(ctx, conversationID); err != nil {
			return appErrorMsg{err: err}
		}
		return conversationDeletedMsg{conversationID: conversationID}
	}
}

func (m RootModel) handleFriendRequestCmd(text string) tea.Cmd {
	fields := strings.Fields(text)
	if len(fields) != 2 {
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: /accept|reject|cancel <userId>")} }
	}
	action := strings.TrimPrefix(fields[0], "/")
	userID := fields[1]
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var err error
		switch action {
		case "accept":
			err = m.engine.AcceptFriendRequest(ctx, userID)
		case "reject":
			err = m.engine.RejectFriendRequest(ctx, userID)
		case "cancel":
			err = m.engine.CancelFriendRequest(ctx, userID)
		default:
			err = fmt.Errorf("unsupported friend request action: %s", action)
		}
		if err != nil {
			return appErrorMsg{err: err}
		}
		return friendActionSuccessMsg{action: action, userID: userID}
	}
}

func (m RootModel) refreshRosterCmd() tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		roster, err := m.engine.RefreshRoster(ctx)
		if err != nil {
			return appErrorMsg{err: err}
		}
		return rosterLoadedMsg{roster: roster}
	}
}

func (m RootModel) revokeMessageCmd(text string) tea.Cmd {
	if m.appStore.ActiveConversation == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	fields := strings.Fields(text)
	if len(fields) < 2 {
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: /revoke <serverMsgId|last> [reason]")} }
	}
	serverMsgID := fields[1]
	if serverMsgID == "last" {
		serverMsgID = m.lastRevocableServerMsgID(m.appStore.ActiveConversation)
		if serverMsgID == "" {
			return func() tea.Msg {
				return appErrorMsg{err: errors.New("no revocable outgoing message in active conversation")}
			}
		}
	}
	reason := ""
	if len(fields) > 2 {
		reason = strings.Join(fields[2:], " ")
	}
	conversationID := m.appStore.ActiveConversation
	return func() tea.Msg {
		if err := m.engine.RevokeMessage(conversationID, serverMsgID, reason); err != nil {
			return appErrorMsg{err: err}
		}
		return revokeRequestedMsg{serverMsgID: serverMsgID}
	}
}

func (m RootModel) lastRevocableServerMsgID(conversationID string) string {
	items := m.appStore.MessagesByConv[conversationID]
	for i := len(items) - 1; i >= 0; i-- {
		if items[i].Self && !items[i].Revoked && items[i].ServerMsgID != "" {
			return items[i].ServerMsgID
		}
	}
	return ""
}

func (m RootModel) openDirectChatCmd(text string) tea.Cmd {
	fields := strings.Fields(text)
	if len(fields) != 2 || fields[1] == "" || fields[1] == m.appStore.CurrentUserID {
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: /chat <otherUserId>")} }
	}
	conversationID := buildDirectConversationID(m.appStore.CurrentUserID, fields[1])
	return func() tea.Msg { return OpenConversationMsg{ConversationID: conversationID} }
}

func (m RootModel) sendMessageCmd(text string) tea.Cmd {
	conversationID := m.appStore.ActiveConversation
	return func() tea.Msg {
		item, err := m.engine.SendText(conversationID, text)
		if err != nil {
			m.debugLog.AppendError("[SEND ERROR] " + err.Error())
			return appErrorMsg{err: err}
		}
		return sendMessageSuccessMsg{
			conversationID: conversationID,
			item:           item,
		}
	}
}

func (m RootModel) addFriendCmd(text string) tea.Cmd {
	fields := strings.Fields(text)
	if len(fields) < 2 {
		return func() tea.Msg { return loginErrorMsg{err: fmt.Errorf("usage: /addfriend <userId> [message]")} }
	}
	friendUserID := fields[1]
	message := ""
	if len(fields) > 2 {
		message = strings.Join(fields[2:], " ")
	}
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := m.engine.AddFriend(ctx, friendUserID, message); err != nil {
			return appErrorMsg{err: err}
		}
		return addFriendSuccessMsg{friendUserID: friendUserID}
	}
}

func (m RootModel) waitEngineEventCmd() tea.Cmd {
	events := m.engine.Events()
	if events == nil {
		return nil
	}
	return func() tea.Msg {
		event, ok := <-events
		if !ok {
			return engineEventMsg{event: engine.Event{
				Kind:  engine.EventSessionStateChanged,
				State: engine.ConnectionDisconnected,
			}}
		}
		return engineEventMsg{event: event}
	}
}

func (m RootModel) handleEngineEvent(event engine.Event) (tea.Model, tea.Cmd) {
	switch event.Kind {
	case engine.EventSessionStateChanged:
		m.appStore.SetConnectionStatus(mapConnectionState(event.State))
		if event.UserID != "" {
			m.appStore.SetCurrentUserID(event.UserID)
		}
		if event.State == engine.ConnectionLoggedOut {
			return m, nil
		}
		return m, m.waitEngineEventCmd()
	case engine.EventBootstrapCompleted:
		if event.UserID != "" {
			m.appStore.SetCurrentUserID(event.UserID)
		}
		m.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
		if event.Roster != nil {
			m.appStore.ApplyRoster(*event.Roster)
		}
		if convs, err := m.engine.Conversations(); err == nil {
			m.appStore.ApplyConversations(convs)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventMessagesUpserted:
		if event.ConversationID != "" && len(event.Messages) > 0 {
			m.appStore.UpsertMessages(event.ConversationID, event.Messages)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventConversationUpdated:
		if event.Conversation != nil {
			m.appStore.ApplyConversation(*event.Conversation)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventConversationRemoved:
		if event.ConversationID != "" {
			m.appStore.RemoveConversation(event.ConversationID)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventDeliveryUpdated, engine.EventReadUpdated, engine.EventRevokeUpdated:
		if event.ConversationID != "" {
			if msgs, err := m.engine.Messages(event.ConversationID, 0, 200); err == nil && len(msgs) > 0 {
				m.appStore.ApplyMessages(event.ConversationID, msgs)
			}
		}
		return m, m.waitEngineEventCmd()
	case engine.EventTypingUpdated:
		if event.TypingCleared || event.Typing == nil {
			m.appStore.ClearTyping(event.ConversationID)
		} else {
			m.appStore.SetTyping(*event.Typing)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventRosterUpdated:
		if event.Roster != nil {
			m.appStore.ApplyRoster(*event.Roster)
		}
		return m, m.waitEngineEventCmd()
	case engine.EventResyncRequired:
		if convs, err := m.engine.Conversations(); err == nil {
			m.appStore.ApplyConversations(convs)
		}
		m.appStore.ApplyRoster(m.engine.Roster())
		if active := m.appStore.ActiveConversation; active != "" {
			if msgs, err := m.engine.Messages(active, 0, 200); err == nil {
				m.appStore.ApplyMessages(active, msgs)
			}
		}
		return m, m.waitEngineEventCmd()
	case engine.EventForcedLogout:
		m.resetSessionView()
		reason := "signed out on another session"
		if event.ForceLogout != nil && event.ForceLogout.Reason != "" {
			reason = event.ForceLogout.Reason
		}
		m.appStore.PushToast(domain.ToastKindError, "forced logout: "+reason)
		return m, nil
	case engine.EventError:
		if event.Err != nil {
			m.appStore.PushToast(domain.ToastKindError, event.Err.Error())
		}
		return m, m.waitEngineEventCmd()
	default:
		return m, m.waitEngineEventCmd()
	}
}

func (m *RootModel) resetSessionView() {
	m.appStore.ResetSession()
	m.typingActive = false
	m.typingConversation = ""
	m.app = NewAppModel(m.appStore, m.cfg)
	m.app.SetTheme(m.theme)
	m.app.SetLocale(m.locale)
	m.app.SetExpanded(m.expanded)
	m.app.SetDebugLog(m.debugLog)
	if m.width > 0 && m.height > 0 {
		m.app.SetSize(m.width, m.height)
	}
	m.login = NewLoginModel()
	m.login.SetTheme(m.theme)
	m.login.SetLocale(m.locale)
}

func (m RootModel) handleInputChanged(text string) (tea.Model, tea.Cmd) {
	conversationID := m.appStore.ActiveConversation
	trimmed := strings.TrimSpace(text)
	if conversationID == "" || trimmed == "" || strings.HasPrefix(trimmed, "/") {
		cmd := m.stopTypingCmd()
		m.typingActive = false
		m.typingConversation = ""
		return m, cmd
	}
	m.typingActive = true
	m.typingConversation = conversationID
	return m, m.typingSignalCmd(conversationID, sdktypes.TypingActionStart)
}

func (m RootModel) stopTypingCmd() tea.Cmd {
	if !m.typingActive || m.typingConversation == "" {
		return nil
	}
	return m.typingSignalCmd(m.typingConversation, sdktypes.TypingActionStop)
}

func (m RootModel) typingSignalCmd(conversationID string, action sdktypes.TypingAction) tea.Cmd {
	return func() tea.Msg {
		_ = m.engine.SendTyping(conversationID, action)
		return nil
	}
}

func (m RootModel) isAuthenticated() bool {
	return m.appStore.CurrentUserID != "" && m.appStore.ConnectionStatus != domain.ConnectionStatusLoggedOut
}

func mapConnectionState(state engine.ConnectionState) domain.ConnectionStatus {
	switch state {
	case engine.ConnectionConnecting:
		return domain.ConnectionStatusConnecting
	case engine.ConnectionSyncing:
		return domain.ConnectionStatusSyncing
	case engine.ConnectionConnected:
		return domain.ConnectionStatusConnected
	case engine.ConnectionDisconnected:
		return domain.ConnectionStatusDisconnected
	default:
		return domain.ConnectionStatusLoggedOut
	}
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

package ui

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strconv"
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
	blacklist     []string
	receiveOpt    int
	hasSettings   bool
}

type loginErrorMsg struct {
	err error
}

type appErrorMsg struct {
	err error
}

type infoToastMsg struct {
	kind domain.ToastKind
	text string
}

type historyLoadedMsg struct {
	conversationID string
	items          []engine.MessageRecord
	conversations  []engine.ConversationRecord
	older          bool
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

type conversationSettingsUpdatedMsg struct {
	conversation *engine.ConversationRecord
	summary      string
}

type rosterLoadedMsg struct {
	roster engine.RosterSnapshot
}

type blacklistLoadedMsg struct {
	userIDs []string
	notice  string
}

type userSettingsLoadedMsg struct {
	receiveOpt int
	notice     string
}

type friendActionSuccessMsg struct {
	action string
	userID string
}

type logoutCompletedMsg struct {
	notice string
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
	clientFactory      func(config.RuntimeConfig) IMClient
	login              LoginModel
	app                AppModel
	engine             *engine.Engine
	s2s                *devauth.S2SClient
	appStore           *store.AppStore
	theme              ThemeName
	locale             LocaleName
	expanded           bool
	debugLog           *DebugLogModel
	width              int
	height             int
	typingActive       bool
	typingConversation string
	pendingDeleteConv  string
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

// NewRootModelWithClientFactory 支持在登录页修改连接地址后按最新配置重建 SDK 客户端与 Engine。
func NewRootModelWithClientFactory(cfg config.RuntimeConfig, factory func(config.RuntimeConfig) IMClient) RootModel {
	root := NewRootModel(cfg, factory(cfg))
	root.clientFactory = factory
	return root
}

func NewRootModelWithEngine(cfg config.RuntimeConfig, eng *engine.Engine) RootModel {
	appStore := store.New()
	login := NewLoginModel()
	login.SetConfig(cfg)
	root := RootModel{
		cfg:      cfg,
		login:    login,
		appStore: appStore,
		app:      NewAppModel(appStore, cfg),
		engine:   eng,
		s2s:      devauth.NewS2SClient(nil),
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
		debugHeight := sizeMsg.Height - 4
		if debugWidth > sizeMsg.Width/3 {
			debugWidth = sizeMsg.Width / 3
		}
		if debugHeight < minBodyHeight {
			debugHeight = minBodyHeight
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
			if m.width > 0 && m.height > 0 {
				m.app.SetSize(m.width, m.height)
			}
			return m, nil
		}
	}

	switch msg := msg.(type) {
	case LoginConfigUpdatedMsg:
		m.cfg = msg.Config
		m.login.SetConfig(m.cfg)
		m.app.SetConfig(m.cfg)
		if m.clientFactory != nil && !m.isAuthenticated() {
			m.engine = engine.New(m.clientFactory(m.cfg), engine.Config{
				DeviceID: m.cfg.DeviceID,
				StoreFactory: func(userID string) (engine.Store, error) {
					return newUserStore(userID)
				},
			})
		}
		return m, nil
	case LoginSubmittedMsg:
		m.appStore.SetConnectionStatus(domain.ConnectionStatusConnecting)
		m.login.SetError("")
		return m, m.loginCmd(m.login.Mode(), m.login.Values())
	case loginSuccessMsg:
		m.appStore.SetCurrentUserID(msg.session.UserID)
		m.appStore.SetConnectionStatus(mapConnectionState(msg.session.State))
		m.appStore.ApplyConversations(msg.conversations)
		m.appStore.ApplyRoster(msg.roster)
		if msg.blacklist != nil {
			m.appStore.SetBlacklist(msg.blacklist)
		}
		if msg.hasSettings {
			m.appStore.SetUserReceiveOpt(msg.receiveOpt)
		}
		if active := m.appStore.ActiveConversation; active != "" {
			if msgs, err := m.engine.Messages(active, 0, 200); err == nil && len(msgs) > 0 {
				m.appStore.ApplyMessages(active, msgs)
			}
		}
		m.appStore.ClearToast()
		m.debugLog.AppendInfo("LOGIN connected as " + msg.session.UserID)
		return m, m.waitEngineEventCmd()
	case OpenConversationMsg:
		prevTypingCmd := m.stopTypingCmd()
		m.typingActive = false
		m.typingConversation = ""
		m.pendingDeleteConv = ""
		m.appStore.SetActiveConversation(msg.ConversationID)
		m.engine.SetActiveConversation(msg.ConversationID)
		m.app.ResetScroll()
		return m, tea.Batch(prevTypingCmd, m.openConversationCmd(msg.ConversationID))
	case historyLoadedMsg:
		if msg.older {
			m.appStore.UpsertMessages(msg.conversationID, msg.items)
		} else {
			m.appStore.ApplyMessages(msg.conversationID, msg.items)
		}
		if len(msg.conversations) > 0 {
			m.appStore.ApplyConversations(msg.conversations)
		}
		var lastSeq int64
		for _, it := range msg.items {
			if it.Sequence > lastSeq {
				lastSeq = it.Sequence
			}
		}
		m.debugLog.AppendHistory(msg.conversationID, len(msg.items), "", lastSeq)
		return m, nil
	case SubmitInputMsg:
		m.typingActive = false
		m.typingConversation = ""
		return m, m.submitInputCmd(strings.TrimSpace(msg.Text))
	case InputChangedMsg:
		return m.handleInputChanged(msg.Text)
	case TogglePinMsg:
		return m, m.togglePinCmd(msg.ConversationID)
	case ToggleMuteMsg:
		return m, m.toggleMuteCmd(msg.ConversationID)
	case RevokeLastMsg:
		return m, m.revokeMessageCmd("/revoke last")
	case LoadOlderMsg:
		return m, m.loadOlderCmd()
	case UpdateReceiveOptMsg:
		return m, m.updateUserReceiveOptCmd(msg.ReceiveOpt)
	case LogoutRequestedMsg:
		return m, m.logoutCmd()
	case sendMessageSuccessMsg:
		m.appStore.UpsertMessages(msg.conversationID, []engine.MessageRecord{msg.item})
		if conv, ok, err := m.engine.Conversation(msg.conversationID); err == nil && ok {
			m.appStore.ApplyConversation(conv)
		}
		m.debugLog.AppendSend(msg.conversationID, m.appStore.CurrentUserID, msg.item.ClientMsgID, msg.item.Content)
		return m, nil
	case addFriendSuccessMsg:
		m.appStore.PushToast(domain.ToastKindSuccess, "friend request sent: "+msg.friendUserID)
		return m, nil
	case friendActionSuccessMsg:
		m.appStore.PushToast(domain.ToastKindSuccess, fmt.Sprintf("friend request %s: %s", msg.action, msg.userID))
		return m, nil
	case rosterLoadedMsg:
		m.appStore.ApplyRoster(msg.roster)
		m.appStore.PushToast(domain.ToastKindInfo, "roster refreshed")
		return m, nil
	case blacklistLoadedMsg:
		m.appStore.SetBlacklist(msg.userIDs)
		if msg.notice != "" {
			m.appStore.PushToast(domain.ToastKindSuccess, msg.notice)
		}
		return m, nil
	case userSettingsLoadedMsg:
		m.appStore.SetUserReceiveOpt(msg.receiveOpt)
		if msg.notice != "" {
			m.appStore.PushToast(domain.ToastKindSuccess, msg.notice)
		}
		return m, nil
	case conversationSettingsUpdatedMsg:
		if msg.conversation != nil {
			m.appStore.ApplyConversation(*msg.conversation)
		}
		if msg.summary != "" {
			m.appStore.PushToast(domain.ToastKindSuccess, msg.summary)
		}
		return m, nil
	case revokeRequestedMsg:
		m.appStore.PushToast(domain.ToastKindInfo, "revoke requested: "+msg.serverMsgID)
		m.debugLog.AppendInfo("REVOKE " + msg.serverMsgID)
		return m, nil
	case conversationDeletedMsg:
		m.pendingDeleteConv = ""
		m.appStore.RemoveConversation(msg.conversationID)
		m.appStore.PushToast(domain.ToastKindSuccess, "conversation deleted: "+msg.conversationID)
		m.debugLog.AppendInfo("DELETE " + msg.conversationID)
		return m, nil
	case logoutCompletedMsg:
		m.resetSessionView()
		if msg.notice != "" {
			m.appStore.PushToast(domain.ToastKindInfo, msg.notice)
		}
		return m, nil
	case infoToastMsg:
		m.appStore.PushToast(msg.kind, msg.text)
		return m, nil
	case engineEventMsg:
		return m.handleEngineEvent(msg.event)
	case loginErrorMsg:
		m.appStore.SetConnectionStatus(mapConnectionState(m.engine.Session().State))
		meta := ExtractErrorMeta(msg.err)
		formatted := FormatErrorDisplay(m.locale, meta)
		m.login.SetErrorMeta(meta)
		m.appStore.PushErrorToast(formatted, meta)
		m.debugLog.AppendError("LOGIN " + formatted)
		return m, nil
	case appErrorMsg:
		meta := ExtractErrorMeta(msg.err)
		formatted := FormatErrorDisplay(m.locale, meta)
		m.appStore.PushErrorToast(formatted, meta)
		m.debugLog.AppendError(formatted)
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
		m.theme = m.login.theme
		if m.locale != m.login.locale {
			m.locale = m.login.locale
			if m.appStore.Toast.Error != nil {
				m.appStore.Toast.Message = FormatErrorDisplay(m.locale, *m.appStore.Toast.Error)
			}
		}
		m.app.SetTheme(m.theme)
		m.app.SetLocale(m.locale)
		return m, cmd
	}

	updated, cmd := m.app.Update(msg)
	m.app = updated.(AppModel)
	m.theme = m.app.theme
	if m.locale != m.app.locale {
		m.locale = m.app.locale
		if m.appStore.Toast.Error != nil {
			m.appStore.Toast.Message = FormatErrorDisplay(m.locale, *m.appStore.Toast.Error)
		}
	}
	return m, cmd
}

func (m RootModel) View() string {
	if !m.isAuthenticated() {
		w, h := m.width, m.height
		if w <= 0 {
			w = 88
		}
		if h <= 0 {
			h = 24
		}
		if m.debugLog.width <= 0 {
			m.debugLog.SetSize(debugPanelWidth, h)
		}
		return lipgloss.Place(w, h, lipgloss.Center, lipgloss.Center, m.login.View())
	}
	return m.app.View()
}

func (m RootModel) loginCmd(mode LoginMode, values []string) tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		field0, field1 := "", ""
		if len(values) > 0 {
			field0 = strings.TrimSpace(values[0])
		}
		if len(values) > 1 {
			field1 = strings.TrimSpace(values[1])
		}

		token := ""
		switch mode {
		case LoginModeQuickDev:
			secret := firstNonEmpty(strings.TrimSpace(m.cfg.ServerAPISecret), strings.TrimSpace(os.Getenv("CHEESEIM_SERVER_API_SECRET")))
			issued, err := m.s2s.QuickDevLogin(ctx, m.cfg.APIBaseURL, secret, field0, field1, m.cfg.DeviceID, m.cfg.Platform)
			if err != nil {
				return loginErrorMsg{err: err}
			}
			token = issued.Token
		default:
			userID := field0
			token = field1
			if token == "" && userID != "" {
				secret := firstNonEmpty(strings.TrimSpace(m.cfg.TokenSecret), strings.TrimSpace(os.Getenv("CHEESEIM_TOKEN_SECRET")))
				if secret != "" {
					deviceID := firstNonEmpty(m.cfg.DeviceID, "cheesebox-dev")
					jti := fmt.Sprintf("box-%d", time.Now().UnixNano())
					generated, err := devauth.GenerateIMToken(userID, deviceID, devauth.PlatformCode(m.cfg.Platform), secret, jti, time.Now(), 24*time.Hour)
					if err != nil {
						return loginErrorMsg{err: err}
					}
					token = generated
				}
			}
		}

		session, err := m.engine.LoginWithToken(ctx, token)
		if err != nil {
			return loginErrorMsg{err: err}
		}
		convs, _ := m.engine.Conversations()
		blacklist, _ := m.engine.ListBlacklist(ctx)
		settings, settingsErr := m.engine.GetUserSettings(ctx)
		return loginSuccessMsg{
			session:       session,
			conversations: convs,
			roster:        m.engine.Roster(),
			blacklist:     blacklist,
			receiveOpt:    settings.ReceiveOpt,
			hasSettings:   settingsErr == nil,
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
		blacklist, _ := m.engine.ListBlacklist(ctx)
		settings, settingsErr := m.engine.GetUserSettings(ctx)
		return loginSuccessMsg{
			session:       session,
			conversations: convs,
			roster:        m.engine.Roster(),
			blacklist:     blacklist,
			receiveOpt:    settings.ReceiveOpt,
			hasSettings:   settingsErr == nil,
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

func (m RootModel) loadOlderCmd() tea.Cmd {
	conversationID := m.appStore.ActiveConversation
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	var earliestSeq int64
	for _, msg := range m.appStore.MessagesByConv[conversationID] {
		if msg.Sequence > 0 && (earliestSeq == 0 || msg.Sequence < earliestSeq) {
			earliestSeq = msg.Sequence
		}
	}
	if earliestSeq <= 1 {
		return func() tea.Msg { return infoToastMsg{kind: domain.ToastKindInfo, text: "already at earliest message"} }
	}
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		items, err := m.engine.LoadOlderMessages(ctx, conversationID, earliestSeq, 50)
		if err != nil {
			return appErrorMsg{err: err}
		}
		return historyLoadedMsg{
			conversationID: conversationID,
			items:          items,
			older:          true,
		}
	}
}

func (m *RootModel) submitInputCmd(text string) tea.Cmd {
	if text == "" {
		return nil
	}
	fields := strings.Fields(text)
	cmdName := fields[0]

	switch cmdName {
	case "/addfriend":
		return m.addFriendCmd(text)
	case "/chat":
		return m.openDirectChatCmd(text)
	case "/revoke":
		return m.revokeMessageCmd(text)
	case "/delete":
		return m.deleteConversationCmd()
	case "/delconv":
		return m.deleteConversationWithConfirmCmd(fields)
	case "/pin":
		return m.setConversationPinnedCmd(m.appStore.ActiveConversation, true)
	case "/unpin":
		return m.setConversationPinnedCmd(m.appStore.ActiveConversation, false)
	case "/mute":
		return m.setConversationReceiveOptCmd(m.appStore.ActiveConversation, 2)
	case "/unmute":
		return m.setConversationReceiveOptCmd(m.appStore.ActiveConversation, 0)
	case "/older":
		return m.loadOlderCmd()
	case "/find":
		query := strings.TrimSpace(strings.TrimPrefix(text, "/find"))
		m.app.SetSearchQuery(query)
		if query == "" {
			return func() tea.Msg { return infoToastMsg{kind: domain.ToastKindInfo, text: "search filter cleared"} }
		}
		matches := m.appStore.SearchMessages(m.appStore.ActiveConversation, query)
		return func() tea.Msg {
			return infoToastMsg{kind: domain.ToastKindInfo, text: fmt.Sprintf("find %q: %d match(es)", query, len(matches))}
		}
	case "/requests":
		return m.refreshRosterCmd()
	case "/accept", "/reject", "/cancel":
		return m.handleFriendRequestCmd(text)
	case "/block":
		return m.blockUserCmd(fields, true)
	case "/unblock":
		return m.blockUserCmd(fields, false)
	case "/blacklist":
		return m.refreshBlacklistCmd()
	case "/group":
		return m.handleGroupCmd(fields)
	case "/recvopt":
		return m.handleRecvOptCmd(fields)
	case "/kick":
		return m.kickoffDeviceCmd(fields)
	case "/kickall":
		return m.kickoffAllCmd()
	case "/logout":
		return m.logoutCmd()
	}

	if strings.HasPrefix(text, "/") {
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("unknown command: %s (press ? for help)", cmdName)} }
	}
	if m.appStore.ActiveConversation == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	return m.sendMessageCmd(text)
}

func (m *RootModel) deleteConversationWithConfirmCmd(fields []string) tea.Cmd {
	conversationID := m.appStore.ActiveConversation
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	if len(fields) >= 2 && strings.EqualFold(fields[1], "confirm") {
		m.pendingDeleteConv = ""
		return m.deleteConversationCmd()
	}
	m.pendingDeleteConv = conversationID
	return func() tea.Msg {
		return infoToastMsg{
			kind: domain.ToastKindWarning,
			text: fmt.Sprintf("type '/delconv confirm' to delete %s", conversationID),
		}
	}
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

func (m RootModel) togglePinCmd(conversationID string) tea.Cmd {
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	pinned := true
	if conv, ok := m.appStore.Conversations[conversationID]; ok {
		pinned = !conv.Pinned
	}
	return m.setConversationPinnedCmd(conversationID, pinned)
}

func (m RootModel) toggleMuteCmd(conversationID string) tea.Cmd {
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	opt := 2
	if conv, ok := m.appStore.Conversations[conversationID]; ok && (conv.NotNotify || conv.ReceiveOpt != 0) {
		opt = 0
	}
	return m.setConversationReceiveOptCmd(conversationID, opt)
}

func (m RootModel) setConversationPinnedCmd(conversationID string, pinned bool) tea.Cmd {
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		req := sdktypes.ConversationSettingsUpdate{
			ConversationID: conversationID,
			Pinned:         &pinned,
		}
		if err := m.engine.UpdateConversationSettings(ctx, req); err != nil {
			return appErrorMsg{err: err}
		}
		var updated *engine.ConversationRecord
		if rec, ok, err := m.engine.Conversation(conversationID); err == nil && ok {
			updated = &rec
		}
		label := "pinned"
		if !pinned {
			label = "unpinned"
		}
		return conversationSettingsUpdatedMsg{conversation: updated, summary: label + ": " + conversationID}
	}
}

func (m RootModel) setConversationReceiveOptCmd(conversationID string, receiveOpt int) tea.Cmd {
	if conversationID == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New(T(m.locale, keyToastNoConversation))} }
	}
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		req := sdktypes.ConversationSettingsUpdate{
			ConversationID: conversationID,
			ReceiveOpt:     &receiveOpt,
		}
		if err := m.engine.UpdateConversationSettings(ctx, req); err != nil {
			return appErrorMsg{err: err}
		}
		var updated *engine.ConversationRecord
		if rec, ok, err := m.engine.Conversation(conversationID); err == nil && ok {
			updated = &rec
		}
		label := "muted"
		if receiveOpt == 0 {
			label = "unmuted"
		}
		return conversationSettingsUpdatedMsg{conversation: updated, summary: label + ": " + conversationID}
	}
}

func (m RootModel) blockUserCmd(fields []string, block bool) tea.Cmd {
	if len(fields) != 2 || fields[1] == "" {
		usage := "/block <userId>"
		if !block {
			usage = "/unblock <userId>"
		}
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: %s", usage)} }
	}
	targetID := fields[1]
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var err error
		action := "blocked"
		if block {
			err = m.engine.BlockUser(ctx, targetID)
		} else {
			action = "unblocked"
			err = m.engine.UnblockUser(ctx, targetID)
		}
		if err != nil {
			return appErrorMsg{err: err}
		}
		list, _ := m.engine.ListBlacklist(ctx)
		return blacklistLoadedMsg{userIDs: list, notice: action + ": " + targetID}
	}
}

func (m RootModel) refreshBlacklistCmd() tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		list, err := m.engine.ListBlacklist(ctx)
		if err != nil {
			return appErrorMsg{err: err}
		}
		return blacklistLoadedMsg{userIDs: list, notice: fmt.Sprintf("blacklist: %d user(s)", len(list))}
	}
}

func (m RootModel) handleGroupCmd(fields []string) tea.Cmd {
	if len(fields) < 2 {
		return func() tea.Msg {
			return appErrorMsg{err: errors.New("usage: /group create <name> <uid1,uid2> | add|remove <gid> <uid1,uid2> | dismiss <gid>")}
		}
	}
	secret := firstNonEmpty(strings.TrimSpace(m.cfg.ServerAPISecret), strings.TrimSpace(os.Getenv("CHEESEIM_SERVER_API_SECRET")))
	sub := fields[1]
	creator := m.appStore.CurrentUserID

	switch sub {
	case "create":
		if len(fields) < 3 {
			return func() tea.Msg { return appErrorMsg{err: errors.New("usage: /group create <name> [uid1,uid2]")} }
		}
		name := fields[2]
		var members []string
		if len(fields) >= 4 {
			members = splitCSV(fields[3])
		}
		return func() tea.Msg {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			grp, err := m.s2s.CreateGroup(ctx, m.cfg.APIBaseURL, secret, creator, name, members)
			if err != nil {
				return appErrorMsg{err: err}
			}
			_, _ = m.engine.RefreshRoster(ctx)
			return infoToastMsg{kind: domain.ToastKindSuccess, text: fmt.Sprintf("group created: %s (%s)", grp.GroupName, grp.GroupID)}
		}
	case "add", "remove":
		if len(fields) < 4 {
			return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: /group %s <groupId> <uid1,uid2>", sub)} }
		}
		gid := fields[2]
		members := splitCSV(fields[3])
		return func() tea.Msg {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			var err error
			if sub == "add" {
				err = m.s2s.AddGroupMembers(ctx, m.cfg.APIBaseURL, secret, gid, members)
			} else {
				err = m.s2s.RemoveGroupMembers(ctx, m.cfg.APIBaseURL, secret, gid, members)
			}
			if err != nil {
				return appErrorMsg{err: err}
			}
			_, _ = m.engine.RefreshRoster(ctx)
			return infoToastMsg{kind: domain.ToastKindSuccess, text: fmt.Sprintf("group %s %s: %d member(s)", sub, gid, len(members))}
		}
	case "dismiss":
		if len(fields) < 3 {
			return func() tea.Msg { return appErrorMsg{err: errors.New("usage: /group dismiss <groupId>")} }
		}
		gid := fields[2]
		return func() tea.Msg {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			if err := m.s2s.DismissGroup(ctx, m.cfg.APIBaseURL, secret, gid); err != nil {
				return appErrorMsg{err: err}
			}
			_, _ = m.engine.RefreshRoster(ctx)
			return infoToastMsg{kind: domain.ToastKindSuccess, text: "group dismissed: " + gid}
		}
	default:
		return func() tea.Msg {
			return appErrorMsg{err: fmt.Errorf("unknown /group subcommand: %s", sub)}
		}
	}
}

func (m RootModel) handleRecvOptCmd(fields []string) tea.Cmd {
	if len(fields) != 2 {
		return func() tea.Msg { return appErrorMsg{err: errors.New("usage: /recvopt <0|1|2>")} }
	}
	opt, err := strconv.Atoi(fields[1])
	if err != nil || opt < 0 || opt > 2 {
		return func() tea.Msg { return appErrorMsg{err: errors.New("recvopt must be 0 (normal), 1 (block), or 2 (dnd)")} }
	}
	return m.updateUserReceiveOptCmd(opt)
}

func (m RootModel) updateUserReceiveOptCmd(opt int) tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := m.engine.UpdateUserSettings(ctx, opt); err != nil {
			return appErrorMsg{err: err}
		}
		return userSettingsLoadedMsg{receiveOpt: opt, notice: fmt.Sprintf("global receive option set to %d", opt)}
	}
}

func (m RootModel) kickoffDeviceCmd(fields []string) tea.Cmd {
	if len(fields) != 2 || fields[1] == "" {
		return func() tea.Msg { return appErrorMsg{err: errors.New("usage: /kick <deviceId>")} }
	}
	deviceID := fields[1]
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := m.engine.KickoffDevice(ctx, deviceID); err != nil {
			return appErrorMsg{err: err}
		}
		return infoToastMsg{kind: domain.ToastKindSuccess, text: "kicked device: " + deviceID}
	}
}

func (m RootModel) kickoffAllCmd() tea.Cmd {
	return func() tea.Msg {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := m.engine.KickoffAll(ctx); err != nil {
			return appErrorMsg{err: err}
		}
		return infoToastMsg{kind: domain.ToastKindWarning, text: "kickoff-all requested"}
	}
}

func (m RootModel) logoutCmd() tea.Cmd {
	return func() tea.Msg {
		_ = m.engine.Logout()
		return logoutCompletedMsg{notice: "signed out"}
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
	serverMsgID := "last"
	reason := ""
	if len(fields) >= 2 {
		serverMsgID = fields[1]
	}
	if len(fields) > 2 {
		reason = strings.Join(fields[2:], " ")
	}
	if serverMsgID == "last" {
		serverMsgID = m.lastRevocableServerMsgID(m.appStore.ActiveConversation)
		if serverMsgID == "" {
			return func() tea.Msg {
				return appErrorMsg{err: errors.New("no revocable outgoing message in active conversation")}
			}
		}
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
		return func() tea.Msg { return appErrorMsg{err: fmt.Errorf("usage: /addfriend <userId> [message]")} }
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
		m.debugLog.AppendInfo("STATE " + string(event.State))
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
			for _, msg := range event.Messages {
				if !msg.Self {
					m.debugLog.AppendRecv(event.ConversationID, msg.SenderID, msg.SenderLabel, msg.Content, msg.ClientMsgID, msg.ServerMsgID, msg.Sequence)
				}
			}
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
			if conv, ok, err := m.engine.Conversation(event.ConversationID); err == nil && ok {
				m.appStore.ApplyConversation(conv)
			}
		}
		return m, m.waitEngineEventCmd()
	case engine.EventMessageSendRejected:
		if event.SendRejected != nil {
			rej := event.SendRejected
			reason := firstNonEmpty(rej.Reason, rej.Permission)
			meta := domain.ErrorMeta{
				Code:           rej.Code,
				Kind:           "platform",
				TrustedMessage: sanitizeTrustedSDKMessage(reason, rej.Code, 0),
			}
			if rej.Code == 0 {
				meta.Kind = "unknown"
			}
			formatted := FormatErrorDisplay(m.locale, meta)
			m.appStore.PushErrorToast(formatted, meta)
			m.debugLog.AppendError("REJECTED " + formatted)
		}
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
		m.login.SetError("forced logout: " + reason)
		m.appStore.PushToast(domain.ToastKindError, "forced logout: "+reason)
		m.debugLog.AppendError("FORCE_LOGOUT " + reason)
		return m, nil
	case engine.EventError:
		if event.Err != nil {
			meta := ExtractErrorMeta(event.Err)
			if meta.RequestID == "" && event.RequestID != "" {
				meta.RequestID = event.RequestID
			}
			formatted := FormatErrorDisplay(m.locale, meta)
			m.appStore.PushErrorToast(formatted, meta)
			m.debugLog.AppendError(formatted)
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
	m.pendingDeleteConv = ""
	m.app = NewAppModel(m.appStore, m.cfg)
	m.app.SetTheme(m.theme)
	m.app.SetLocale(m.locale)
	m.app.SetExpanded(m.expanded)
	m.app.SetDebugLog(m.debugLog)
	if m.width > 0 && m.height > 0 {
		m.app.SetSize(m.width, m.height)
	}
	m.login = NewLoginModel()
	m.login.SetConfig(m.cfg)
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

func splitCSV(raw string) []string {
	parts := strings.Split(raw, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		clean := strings.TrimSpace(p)
		if clean != "" {
			out = append(out, clean)
		}
	}
	return out
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

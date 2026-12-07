package ui

import (
	"fmt"
	"strings"
	"time"

	"github.com/charmbracelet/bubbles/textinput"
	tea "github.com/charmbracelet/bubbletea"
	"github.com/charmbracelet/lipgloss"

	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
)

type focusArea int

const (
	focusList focusArea = iota
	focusInput
)

const (
	minBodyHeight   = 14
	debugPanelWidth = 44
)

type slashCommandSpec struct {
	name  string
	usage string
}

var slashCommands = []slashCommandSpec{
	{"/chat", "/chat <userId>"},
	{"/pin", "/pin"},
	{"/unpin", "/unpin"},
	{"/mute", "/mute"},
	{"/unmute", "/unmute"},
	{"/delconv", "/delconv [confirm]"},
	{"/revoke", "/revoke [serverMsgId|last] [reason]"},
	{"/older", "/older"},
	{"/find", "/find [keyword]"},
	{"/addfriend", "/addfriend <userId> [message]"},
	{"/requests", "/requests"},
	{"/accept", "/accept <userId>"},
	{"/reject", "/reject <userId>"},
	{"/cancel", "/cancel <userId>"},
	{"/block", "/block <userId>"},
	{"/unblock", "/unblock <userId>"},
	{"/blacklist", "/blacklist"},
	{"/group", "/group create|add|remove|dismiss ..."},
	{"/recvopt", "/recvopt <0|1|2>"},
	{"/kick", "/kick <deviceId>"},
	{"/kickall", "/kickall"},
	{"/logout", "/logout"},
}

type contactRowKind int

const (
	contactRowSection contactRowKind = iota
	contactRowFriend
	contactRowIncomingReq
	contactRowOutgoingReq
	contactRowGroup
	contactRowBlocked
)

type contactRow struct {
	kind   contactRowKind
	label  string
	id     string
	detail string
}

type AppModel struct {
	store        *store.AppStore
	cfg          config.RuntimeConfig
	focus        focusArea
	showHelp     bool
	selected     int
	scrollOffset int
	searchQuery  string
	input        textinput.Model
	theme        ThemeName
	locale       LocaleName
	expanded     bool
	width        int
	height       int
	debugLog     *DebugLogModel
}

func NewAppModel(appStore *store.AppStore, cfg config.RuntimeConfig) AppModel {
	input := textinput.New()
	input.Prompt = "› "
	input.CharLimit = 1000
	input.Width = 48
	model := AppModel{
		store:    appStore,
		cfg:      cfg,
		focus:    focusList,
		input:    input,
		theme:    defaultTheme().Name,
		locale:   defaultLocale(),
		expanded: false,
	}
	model.applyText()
	return model
}

func (m *AppModel) SetSize(w, h int) {
	m.width = w
	m.height = h
	m.updateInputWidth()
}

func (m *AppModel) SetExpanded(expanded bool) {
	m.expanded = expanded
	m.updateInputWidth()
}

func (m *AppModel) SetDebugLog(debugLog *DebugLogModel) {
	m.debugLog = debugLog
}

func (m *AppModel) SetSearchQuery(query string) {
	m.searchQuery = strings.TrimSpace(query)
	m.scrollOffset = 0
}

func (m AppModel) SearchQuery() string {
	return m.searchQuery
}

func (m *AppModel) ResetScroll() {
	m.scrollOffset = 0
}

func (m *AppModel) updateInputWidth() {
	_, rightW, _ := m.computeLayout()
	w := rightW - 4
	if w < 12 {
		w = 12
	}
	m.input.Width = w
}

func (m AppModel) Init() tea.Cmd {
	return nil
}

func (m AppModel) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.KeyMsg:
		switch msg.Type {
		case tea.KeyCtrlC:
			return m, tea.Quit
		case tea.KeyCtrlF:
			m.expanded = !m.expanded
			m.updateInputWidth()
			return m, nil
		case tea.KeyCtrlT:
			m.theme = nextTheme(m.theme)
			return m, nil
		case tea.KeyCtrlL:
			m.locale = nextLocale(m.locale)
			m.applyText()
			return m, nil
		case tea.KeyF1:
			m.setActiveNav(domain.NavKeyChats)
			return m, nil
		case tea.KeyF2:
			m.focus = focusList
			m.input.Blur()
			m.setActiveNav(domain.NavKeyContacts)
			return m, nil
		case tea.KeyF3:
			m.focus = focusList
			m.input.Blur()
			m.setActiveNav(domain.NavKeySettings)
			return m, nil
		case tea.KeyF4:
			m.focus = focusList
			m.input.Blur()
			m.setActiveNav(domain.NavKeyLogs)
			return m, nil
		}

		if m.focus == focusInput {
			switch msg.String() {
			case "enter":
				text := strings.TrimSpace(m.input.Value())
				if text == "" {
					return m, nil
				}
				m.input.SetValue("")
				return m, func() tea.Msg { return SubmitInputMsg{Text: text} }
			case "up":
				if m.input.Value() == "" && normalizeNav(m.store.ActiveNav) == domain.NavKeyChats {
					if m.stepConversation(-1) {
						if convID, ok := m.selectedConversationID(); ok {
							m.scrollOffset = 0
							return m, func() tea.Msg { return OpenConversationMsg{ConversationID: convID} }
						}
					}
					return m, nil
				}
			case "down":
				if m.input.Value() == "" && normalizeNav(m.store.ActiveNav) == domain.NavKeyChats {
					if m.stepConversation(1) {
						if convID, ok := m.selectedConversationID(); ok {
							m.scrollOffset = 0
							return m, func() tea.Msg { return OpenConversationMsg{ConversationID: convID} }
						}
					}
					return m, nil
				}
			case "esc":
				if m.input.Value() != "" {
					m.input.SetValue("")
					return m, func() tea.Msg { return InputChangedMsg{} }
				}
				m.focus = focusList
				m.input.Blur()
				return m, func() tea.Msg { return InputChangedMsg{} }
			case "tab":
				m.focus = focusList
				m.input.Blur()
				return m, func() tea.Msg { return InputChangedMsg{} }
			}
			before := m.input.Value()
			var cmd tea.Cmd
			m.input, cmd = m.input.Update(msg)
			if m.input.Value() != before {
				value := m.input.Value()
				return m, tea.Batch(cmd, func() tea.Msg { return InputChangedMsg{Text: value} })
			}
			return m, cmd
		}

		switch msg.String() {
		case "1":
			m.setActiveNav(domain.NavKeyChats)
		case "2":
			m.setActiveNav(domain.NavKeyContacts)
		case "3":
			m.setActiveNav(domain.NavKeySettings)
		case "4":
			m.setActiveNav(domain.NavKeyLogs)
		case "tab":
			if m.focus == focusList {
				m.focus = focusInput
				m.input.Focus()
			} else {
				m.focus = focusList
				m.input.Blur()
			}
		case "j", "down":
			m.moveDown()
		case "k", "up":
			m.moveUp()
		case "pgup", "ctrl+u", "[":
			if m.store.ActiveConversation != "" {
				m.scrollOffset += 5
				return m, func() tea.Msg { return LoadOlderMsg{} }
			}
		case "pgdown", "]":
			if m.scrollOffset > 5 {
				m.scrollOffset -= 5
			} else {
				m.scrollOffset = 0
			}
		case "enter":
			if reqUserID, ok := m.selectedIncomingRequestUserID(); ok {
				return m, func() tea.Msg { return SubmitInputMsg{Text: "/accept " + reqUserID} }
			}
			if conversationID, ok := m.selectedConversationID(); ok {
				m.scrollOffset = 0
				m.searchQuery = ""
				if normalizeNav(m.store.ActiveNav) == domain.NavKeyContacts {
					m.setActiveNav(domain.NavKeyChats)
				}
				// 选中会话/好友后自动进入输入态，开箱即聊。
				m.focus = focusInput
				m.input.Focus()
				return m, func() tea.Msg { return OpenConversationMsg{ConversationID: conversationID} }
			}
		case "p":
			if convID := m.targetConversationID(); convID != "" {
				return m, func() tea.Msg { return TogglePinMsg{ConversationID: convID} }
			}
		case "m":
			if convID := m.targetConversationID(); convID != "" {
				return m, func() tea.Msg { return ToggleMuteMsg{ConversationID: convID} }
			}
		case "r":
			if m.store.ActiveConversation != "" && m.store.ConnectionStatus == domain.ConnectionStatusConnected {
				return m, func() tea.Msg { return RevokeLastMsg{} }
			}
			return m, func() tea.Msg { return ReconnectMsg{} }
		case "R":
			return m, func() tea.Msg { return ReconnectMsg{} }
		case "n":
			if m.store.ActiveNav == domain.NavKeySettings {
				return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 0} }
			}
		case "b":
			if m.store.ActiveNav == domain.NavKeySettings {
				return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 1} }
			}
		case "d":
			if m.store.ActiveNav == domain.NavKeySettings {
				return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 2} }
			}
		case "L":
			if m.store.ActiveNav == domain.NavKeySettings {
				return m, func() tea.Msg { return LogoutRequestedMsg{} }
			}
		case "esc":
			if m.showHelp {
				m.showHelp = false
			} else if m.searchQuery != "" {
				m.searchQuery = ""
			} else {
				m.focus = focusList
				m.input.Blur()
			}
		case "?":
			m.showHelp = !m.showHelp
		case "/":
			m.focus = focusInput
			m.input.Focus()
			m.input.SetValue("/")
			m.input.CursorEnd()
		case "q":
			return m, tea.Quit
		}
	}
	return m, nil
}

func (m AppModel) computeLayout() (leftW, rightW, bodyH int) {
	w := m.width
	if w <= 0 {
		w = 108
	}
	h := m.height
	if h <= 0 {
		h = 30
	}

	debugOffset := 0
	if m.debugLog != nil && m.debugLog.IsEnabled() && m.store.ActiveNav != domain.NavKeyLogs {
		debugOffset = debugPanelWidth + 1
	}

	// 顶栏 1 行 + 底栏 1 行 = 2 行，面板上下边框 2 行 → 内容区 h - 4
	bodyH = h - 4
	if m.expanded {
		bodyH = h - 2
	}
	if bodyH < minBodyHeight {
		bodyH = minBodyHeight
	}

	avail := w - debugOffset
	if !m.expanded {
		avail -= 8 // 两个 pane 各自 border(2) + padding(2) = 4
	} else {
		avail -= 3 // 紧凑分隔符
	}
	if avail < 40 {
		avail = 40
	}
	leftW = avail * 30 / 100
	if leftW < 24 {
		leftW = 24
	}
	if leftW > 38 {
		leftW = 38
	}
	rightW = avail - leftW
	if rightW < 28 {
		rightW = 28
	}
	return leftW, rightW, bodyH
}

func (m AppModel) View() string {
	theme := themeByName(m.theme)
	w := m.width
	if w <= 0 {
		w = 108
	}
	leftW, rightW, bodyH := m.computeLayout()

	topBar := m.renderTopBar(theme, w)
	var body string

	switch {
	case m.showHelp:
		fullW := max(48, w-4)
		body = theme.paneStyle(true).Width(fullW).Height(bodyH).Render(helpView(m.locale, theme, fullW))
	case m.store.ActiveNav == domain.NavKeySettings:
		fullW := max(48, w-4)
		body = theme.paneStyle(m.focus == focusList).Width(fullW).Height(bodyH).Render(m.settingsView(theme, fullW-2, bodyH))
	case m.store.ActiveNav == domain.NavKeyLogs:
		fullW := max(48, w-4)
		body = theme.paneStyle(true).Width(fullW).Height(bodyH).Render(m.logsFullView(theme, fullW-2, bodyH))
	default:
		if m.expanded {
			divider := " " + theme.dividerStyle().Render("│") + " "
			left := m.leftPaneContent(theme, leftW, bodyH)
			right := m.chatView(theme, rightW, bodyH)
			body = joinColumns(left, right, leftW, divider)
		} else {
			left := theme.paneStyle(m.focus == focusList).Width(leftW + 2).Height(bodyH).Render(m.leftPaneContent(theme, leftW, bodyH))
			right := theme.paneStyle(m.focus == focusInput).Width(rightW + 2).Height(bodyH).Render(m.chatView(theme, rightW, bodyH))
			body = lipgloss.JoinHorizontal(lipgloss.Top, left, right)
		}
		if m.debugLog != nil && m.debugLog.IsEnabled() {
			drawer := m.debugLog.ViewWithHeight(theme, bodyH)
			if drawer != "" {
				body = lipgloss.JoinHorizontal(lipgloss.Top, body, drawer)
			}
		}
	}

	bottomBar := m.renderBottomBar(theme, w)
	return strings.Join([]string{topBar, body, bottomBar}, "\n")
}

func (m AppModel) renderTopBar(theme Theme, width int) string {
	brand := theme.brandStyle().Render("CheeseBox")
	statusLabel := m.statusLabel()
	pill := theme.statusPillStyle(m.store.ConnectionStatus).Render(" " + statusLabel + " ")

	identity := ""
	if m.store.CurrentUserID != "" {
		dev := m.cfg.DeviceID
		if dev == "" {
			dev = "cli"
		}
		identity = theme.barTextStyle().Render(" " + m.store.CurrentUserID + "@" + dev + " ")
	}

	unreadPart := ""
	if total := m.store.TotalUnread(); total > 0 {
		unreadPart = " " + theme.unreadBadgeStyle().Render(fmt.Sprintf("%d", total))
	}

	left := brand + pill + identity + unreadPart

	tabs := []struct {
		key   domain.NavKey
		num   string
		label localeKey
	}{
		{domain.NavKeyChats, "1", keyTabChats},
		{domain.NavKeyContacts, "2", keyTabContacts},
		{domain.NavKeySettings, "3", keyTabSettings},
		{domain.NavKeyLogs, "4", keyTabLogs},
	}
	activeNav := normalizeNav(m.store.ActiveNav)
	tabParts := make([]string, 0, len(tabs))
	for _, t := range tabs {
		text := fmt.Sprintf("[%s] %s", t.num, T(m.locale, t.label))
		tabParts = append(tabParts, theme.tabStyle(activeNav == t.key).Render(text))
	}
	themeTag := theme.barTextStyle().Render(" [" + string(m.theme) + "] ")
	right := strings.Join(tabParts, theme.barTextStyle().Render(" ")) + themeTag

	gap := width - lipgloss.Width(left) - lipgloss.Width(right)
	if gap < 1 {
		gap = 1
	}
	filler := theme.barTextStyle().Render(strings.Repeat(" ", gap))
	return left + filler + right
}

func (m AppModel) renderBottomBar(theme Theme, width int) string {
	var hints string
	if m.focus == focusInput {
		if m.locale == LocaleZhCN {
			hints = "Enter 发送 · ↑↓ 切会话 · Esc 返回列表 · F1-F4 切页 · / 命令"
		} else {
			hints = "Enter send · ↑↓ switch chat · Esc list · F1-F4 tabs · / cmd"
		}
	} else {
		switch normalizeNav(m.store.ActiveNav) {
		case domain.NavKeySettings:
			if m.locale == LocaleZhCN {
				hints = "n/b/d 接收策略 · L 退出登录 · 1-4 切页 · Ctrl+T 主题 · ? 帮助"
			} else {
				hints = "n/b/d recvopt · L logout · 1-4 tabs · Ctrl+T theme · ? help"
			}
		case domain.NavKeyLogs:
			if m.locale == LocaleZhCN {
				hints = "1-4 切页 · Ctrl+T 主题 · ? 帮助 · Ctrl+C 退出"
			} else {
				hints = "1-4 tabs · Ctrl+T theme · ? help · Ctrl+C quit"
			}
		default:
			if m.locale == LocaleZhCN {
				hints = "↑↓ 选择 · Enter 开聊 · 1-4 切页 · / 命令 · ? 帮助 · Ctrl+C 退出"
			} else {
				hints = "↑↓ select · Enter chat · 1-4 tabs · / cmd · ? help · Ctrl+C quit"
			}
		}
	}

	left := theme.hintStyle().Render(hints)
	right := ""
	if m.store.Toast.Message != "" {
		msg := truncateRunes(m.store.Toast.Message, max(20, width/2))
		switch m.store.Toast.Kind {
		case domain.ToastKindError:
			right = theme.errorStyle().Render("× " + msg)
		case domain.ToastKindSuccess:
			right = theme.successStyle().Render("✓ " + msg)
		case domain.ToastKindWarning:
			right = theme.warningStyle().Render("! " + msg)
		default:
			right = theme.hintStyle().Render("· " + msg)
		}
	}
	if right == "" {
		return left
	}
	gap := width - lipgloss.Width(left) - lipgloss.Width(right)
	if gap < 2 {
		return right
	}
	return left + strings.Repeat(" ", gap) + right
}

func (m AppModel) statusLabel() string {
	switch m.store.ConnectionStatus {
	case domain.ConnectionStatusConnected:
		return T(m.locale, keyStatusOnline)
	case domain.ConnectionStatusSyncing:
		return T(m.locale, keyStatusSyncing)
	case domain.ConnectionStatusConnecting:
		return T(m.locale, keyStatusConnecting)
	default:
		return T(m.locale, keyStatusOffline)
	}
}

func (m AppModel) leftPaneContent(theme Theme, innerW, height int) string {
	if normalizeNav(m.store.ActiveNav) == domain.NavKeyContacts {
		return m.contactsListView(theme, innerW, height)
	}
	return m.conversationsListView(theme, innerW, height)
}

func (m AppModel) conversationsListView(theme Theme, innerW, height int) string {
	header := theme.sectionTitleStyle().Render(strings.ToUpper(T(m.locale, keyTabChats)))
	if len(m.store.ConversationOrder) == 0 {
		return padLines([]string{header, "", theme.chatEmptyStateStyle().Render(T(m.locale, keyListEmpty))}, height)
	}

	lines := []string{header}
	availRows := max(1, height-1)
	twoLine := availRows >= 6
	rowsPerItem := 1
	if twoLine {
		rowsPerItem = 2
	}
	maxItems := max(1, availRows/rowsPerItem)
	start := visibleOffset(m.selected, len(m.store.ConversationOrder), maxItems)
	end := min(len(m.store.ConversationOrder), start+maxItems)

	for idx := start; idx < end; idx++ {
		convID := m.store.ConversationOrder[idx]
		conv := m.store.Conversations[convID]
		isSelected := idx == m.selected
		isActive := convID == m.store.ActiveConversation

		marker := "  "
		if isSelected {
			marker = "▎ "
		} else if isActive {
			marker = "· "
		}

		glyphs := ""
		if conv.Pinned {
			glyphs += "▪ "
		}
		if conv.NotNotify || conv.ReceiveOpt != 0 {
			glyphs += "⊘ "
		}

		badge := ""
		badgeW := 0
		if conv.UnreadCount > 0 {
			badge = theme.unreadBadgeStyle().Render(fmt.Sprintf("%d", conv.UnreadCount))
			badgeW = lipgloss.Width(badge) + 1
		}

		titleBudget := max(8, innerW-lipgloss.Width(marker)-lipgloss.Width(glyphs)-badgeW)
		title := truncateRunes(conv.Title, titleBudget)
		rowText := marker + glyphs + title
		styledRow := theme.listItemStyle(isSelected, m.focus == focusList).Render(rowText)
		if badge != "" {
			gap := max(1, innerW-lipgloss.Width(styledRow)-lipgloss.Width(badge))
			styledRow = styledRow + strings.Repeat(" ", gap) + badge
		}
		lines = append(lines, styledRow)

		if twoLine {
			preview := strings.TrimSpace(conv.LastMessagePreview)
			if preview == "" {
				preview = conv.ConversationID
			}
			preview = truncateRunes(preview, max(8, innerW-2))
			lines = append(lines, theme.subtleStyle().Render("  "+preview))
		}
	}
	return padLines(lines, height)
}

func (m AppModel) buildContactRows() []contactRow {
	var rows []contactRow
	rows = append(rows, contactRow{kind: contactRowSection, label: fmt.Sprintf("%s (%d)", strings.ToUpper(T(m.locale, keySectionFriends)), len(m.store.Friends))})
	for _, f := range m.store.Friends {
		rows = append(rows, contactRow{kind: contactRowFriend, label: f.DisplayName, id: f.UserID})
	}
	if len(m.store.IncomingFriendRequests) > 0 || len(m.store.OutgoingFriendRequests) > 0 {
		rows = append(rows, contactRow{kind: contactRowSection, label: fmt.Sprintf("%s (%d/%d)", strings.ToUpper(T(m.locale, keySectionRequests)), len(m.store.IncomingFriendRequests), len(m.store.OutgoingFriendRequests))})
		for _, req := range m.store.IncomingFriendRequests {
			rows = append(rows, contactRow{kind: contactRowIncomingReq, label: "← " + req.UserID, id: req.UserID, detail: req.RequestMessage})
		}
		for _, req := range m.store.OutgoingFriendRequests {
			rows = append(rows, contactRow{kind: contactRowOutgoingReq, label: "→ " + req.UserID, id: req.UserID, detail: req.RequestMessage})
		}
	}
	rows = append(rows, contactRow{kind: contactRowSection, label: fmt.Sprintf("%s (%d)", strings.ToUpper(T(m.locale, keySectionGroups)), len(m.store.Groups))})
	for _, g := range m.store.Groups {
		rows = append(rows, contactRow{kind: contactRowGroup, label: g.GroupName, id: g.GroupID})
	}
	rows = append(rows, contactRow{kind: contactRowSection, label: fmt.Sprintf("%s (%d)", strings.ToUpper(T(m.locale, keySectionBlacklist)), len(m.store.Blacklist))})
	for _, uid := range m.store.Blacklist {
		rows = append(rows, contactRow{kind: contactRowBlocked, label: "⊘ " + uid, id: uid})
	}
	return rows
}

func (m AppModel) contactsListView(theme Theme, innerW, height int) string {
	rows := m.buildContactRows()
	if len(rows) == 0 {
		return padLines([]string{theme.chatEmptyStateStyle().Render(T(m.locale, keyListEmpty))}, height)
	}
	start := visibleOffset(m.selected, len(rows), height)
	end := min(len(rows), start+height)
	lines := make([]string, 0, end-start)
	for i := start; i < end; i++ {
		r := rows[i]
		isSelected := i == m.selected
		switch r.kind {
		case contactRowSection:
			lines = append(lines, theme.sectionTitleStyle().Render(truncateRunes(r.label, innerW)))
		case contactRowIncomingReq:
			prefix := "  "
			if isSelected {
				prefix = "▎ "
			}
			text := fmt.Sprintf("%s%s  /accept %s", prefix, r.label, r.id)
			lines = append(lines, theme.listItemStyle(isSelected, m.focus == focusList).Render(truncateRunes(text, innerW)))
		case contactRowOutgoingReq:
			prefix := "  "
			if isSelected {
				prefix = "▎ "
			}
			text := fmt.Sprintf("%s%s  /cancel %s", prefix, r.label, r.id)
			lines = append(lines, theme.listItemStyle(isSelected, m.focus == focusList).Render(truncateRunes(text, innerW)))
		case contactRowBlocked:
			prefix := "  "
			if isSelected {
				prefix = "▎ "
			}
			text := fmt.Sprintf("%s%s", prefix, r.label)
			lines = append(lines, theme.hintStyle().Render(truncateRunes(text, innerW)))
		default:
			prefix := "  "
			if isSelected {
				prefix = "▎ "
			}
			lines = append(lines, theme.listItemStyle(isSelected, m.focus == focusList).Render(truncateRunes(prefix+r.label, innerW)))
		}
	}
	return padLines(lines, height)
}

func (m AppModel) chatView(theme Theme, innerW, height int) string {
	if innerW <= 0 {
		innerW = 60
	}
	header := m.renderChatHeader(theme, innerW)
	sep := theme.dividerStyle().Render(strings.Repeat("─", innerW))

	autocompleteLine := ""
	if m.focus == focusInput {
		autocompleteLine = m.slashAutocompleteHint(theme, innerW)
	}

	// layout: header(1) + sep(1) + msgSpace + sep(1) + [autocomplete(0|1)] + input(1)
	overhead := 4
	if autocompleteLine != "" {
		overhead++
	}
	msgSpace := max(1, height-overhead)

	var msgLines []string
	if m.store.ActiveConversation == "" {
		msgLines = []string{theme.chatEmptyStateStyle().Render(T(m.locale, keyChatSelectPrompt))}
	} else {
		items := m.store.MessagesByConv[m.store.ActiveConversation]
		if m.searchQuery != "" {
			items = m.store.SearchMessages(m.store.ActiveConversation, m.searchQuery)
		}
		if len(items) == 0 {
			if m.searchQuery != "" {
				msgLines = []string{theme.chatEmptyStateStyle().Render(fmt.Sprintf("No matches for %q", m.searchQuery))}
			} else {
				msgLines = []string{theme.chatEmptyStateStyle().Render(T(m.locale, keyListEmpty))}
			}
		} else {
			rendered := m.renderMessageLines(items, theme, innerW)
			total := len(rendered)
			end := total - m.scrollOffset
			if end < 0 {
				end = 0
			}
			if end > total {
				end = total
			}
			start := max(0, end-msgSpace)
			if start > 0 {
				hint := theme.subtleStyle().Render(fmt.Sprintf(T(m.locale, keyOlderHint), start))
				if end-start >= msgSpace && msgSpace > 1 {
					start++
				}
				msgLines = append(msgLines, hint)
			}
			msgLines = append(msgLines, rendered[start:end]...)
		}
	}

	rows := make([]string, 0, height)
	rows = append(rows, header)
	rows = append(rows, sep)
	for i := 0; i < msgSpace-len(msgLines); i++ {
		rows = append(rows, "")
	}
	rows = append(rows, msgLines...)
	rows = append(rows, sep)
	if autocompleteLine != "" {
		rows = append(rows, autocompleteLine)
	}
	rows = append(rows, m.input.View())
	return padLines(rows, height)
}

func (m AppModel) renderChatHeader(theme Theme, innerW int) string {
	convID := m.store.ActiveConversation
	if convID == "" {
		return theme.sectionTitleStyle().Render(strings.ToUpper(T(m.locale, keyChatTitle)))
	}
	conv, ok := m.store.Conversations[convID]
	title := humanConversationTitle(convID, m.store.CurrentUserID)
	kindBadge := "DM"
	if strings.HasPrefix(convID, "g:") || (ok && conv.Kind == domain.ConversationKindGroup) {
		kindBadge = "GROUP"
	}
	if ok && conv.Title != "" && conv.Title != convID {
		title = conv.Title
	}
	parts := []string{
		theme.titleStyle().Render(title),
		theme.badgeStyle().Render(kindBadge),
	}
	if ok && conv.Pinned {
		parts = append(parts, theme.hintStyle().Render("▪"))
	}
	if ok && (conv.NotNotify || conv.ReceiveOpt != 0) {
		parts = append(parts, theme.hintStyle().Render("⊘"))
	}
	if m.searchQuery != "" {
		parts = append(parts, theme.warningStyle().Render("find:"+m.searchQuery))
	}
	if indicator, active := m.store.ActiveTyping(convID, time.Now().UnixMilli()); active {
		parts = append(parts, theme.hintStyle().Render(firstNonEmpty(indicator.SenderLabel, indicator.SenderID)+" is typing…"))
	}
	left := strings.Join(parts, " ")

	right := ""
	if ok && (conv.PeerReadSeq > 0 || conv.PeerDeliveredSeq > 0) {
		right = theme.subtleStyle().Render(fmt.Sprintf("R:%d D:%d", conv.PeerReadSeq, conv.PeerDeliveredSeq))
	}
	if right == "" {
		return truncateRunes(left, innerW)
	}
	gap := innerW - lipgloss.Width(left) - lipgloss.Width(right)
	if gap < 2 {
		return left
	}
	return left + strings.Repeat(" ", gap) + right
}

// renderMessageLines 按经典 IM 左右两端对齐渲染消息：对方消息靠左，自己消息靠右。
func (m AppModel) renderMessageLines(items []domain.MessageItem, theme Theme, innerW int) []string {
	if innerW < 24 {
		innerW = 24
	}
	maxBubbleW := max(18, innerW*66/100)
	lines := make([]string, 0, len(items)*3)

	for idx, item := range items {
		if idx > 0 {
			lines = append(lines, "")
		}
		ts := formatMessageTime(item.SendTime, item.CreateTime)

		if item.Self {
			selfLabel := "me"
			if m.locale == LocaleZhCN {
				selfLabel = "我"
			}
			statusMark := renderDeliveryCheckmark(item, theme)
			metaParts := []string{theme.subtleStyle().Render(ts)}
			if statusMark != "" {
				metaParts = append(metaParts, statusMark)
			}
			metaParts = append(metaParts, theme.senderSelfStyle().Render(selfLabel))
			metaLine := strings.Join(metaParts, " ")
			lines = append(lines, alignRight(metaLine, innerW))

			if item.Revoked {
				label := "[revoked]"
				if m.locale == LocaleZhCN {
					label = "[已撤回]"
				}
				if item.RevokedBy != "" {
					label = fmt.Sprintf("[revoked by %s]", item.RevokedBy)
				}
				revLine := theme.revokedStyle().Render(label) + " " + theme.senderSelfStyle().Render("│")
				lines = append(lines, alignRight(revLine, innerW))
				continue
			}

			wrapped := lipgloss.NewStyle().MaxWidth(maxBubbleW).Render(item.Content)
			textLines := strings.Split(wrapped, "\n")
			bar := theme.senderSelfStyle().Render("│")
			for _, tl := range textLines {
				row := theme.chatContentSelf().Render(tl) + " " + bar
				lines = append(lines, alignRight(row, innerW))
			}
		} else {
			sender := truncateRunes(firstNonEmpty(item.SenderLabel, item.SenderID), 20)
			metaLine := theme.senderPeerStyle().Render(sender) + " " + theme.subtleStyle().Render(ts)
			lines = append(lines, metaLine)

			bar := theme.dividerStyle().Render("│")
			if item.Revoked {
				label := "[revoked]"
				if m.locale == LocaleZhCN {
					label = "[已撤回]"
				}
				if item.RevokedBy != "" {
					label = fmt.Sprintf("[revoked by %s]", item.RevokedBy)
				}
				lines = append(lines, bar+" "+theme.revokedStyle().Render(label))
				continue
			}

			wrapped := lipgloss.NewStyle().MaxWidth(maxBubbleW).Render(item.Content)
			textLines := strings.Split(wrapped, "\n")
			for _, tl := range textLines {
				lines = append(lines, bar+" "+theme.chatContentOther().Render(tl))
			}
		}
	}
	return lines
}

func alignRight(styled string, width int) string {
	w := lipgloss.Width(styled)
	if w >= width {
		return styled
	}
	return strings.Repeat(" ", width-w) + styled
}

func humanConversationTitle(convID, selfUserID string) string {
	if strings.HasPrefix(convID, "s:") {
		parts := strings.Split(strings.TrimPrefix(convID, "s:"), ":")
		if len(parts) == 2 {
			if selfUserID != "" {
				if parts[0] == selfUserID {
					return parts[1]
				}
				if parts[1] == selfUserID {
					return parts[0]
				}
			}
			return parts[1]
		}
	}
	if strings.HasPrefix(convID, "g:") {
		return strings.TrimPrefix(convID, "g:")
	}
	return convID
}

func renderDeliveryCheckmark(item domain.MessageItem, theme Theme) string {
	if !item.Self || item.Revoked {
		return ""
	}
	switch item.DeliveryState {
	case "sending":
		return theme.subtleStyle().Render("⋯")
	case "broker_accepted":
		return theme.hintStyle().Render("✓")
	case "delivered":
		return theme.hintStyle().Render("✓✓")
	case "read":
		return theme.readCheckStyle().Render("✓✓")
	default:
		return ""
	}
}

func formatMessageTime(sendTime, createTime int64) string {
	ms := sendTime
	if ms <= 0 {
		ms = createTime
	}
	if ms <= 0 {
		return "--:--"
	}
	return time.UnixMilli(ms).Format("15:04")
}

func (m AppModel) slashAutocompleteHint(theme Theme, innerW int) string {
	raw := strings.TrimSpace(m.input.Value())
	if !strings.HasPrefix(raw, "/") {
		return ""
	}
	token := strings.Fields(raw)[0]
	var matches []string
	for _, spec := range slashCommands {
		if strings.HasPrefix(spec.name, token) {
			matches = append(matches, spec.usage)
			if len(matches) >= 4 {
				break
			}
		}
	}
	if len(matches) == 0 {
		return ""
	}
	return theme.subtleStyle().Render(truncateRunes(strings.Join(matches, "  ·  "), innerW))
}

func (m AppModel) settingsView(theme Theme, innerW, height int) string {
	s2sState := "not configured"
	if strings.TrimSpace(m.cfg.ServerAPISecret) != "" {
		s2sState = "configured"
	}
	optLabels := []struct {
		opt  int
		name string
	}{
		{0, "0  Normal (deliver & push)"},
		{1, "1  Block (reject notifications)"},
		{2, "2  Do Not Disturb (silent)"},
	}
	if m.locale == LocaleZhCN {
		optLabels = []struct {
			opt  int
			name string
		}{
			{0, "0  正常接收与推送"},
			{1, "1  屏蔽消息通知"},
			{2, "2  全局免打扰"},
		}
	}

	lines := []string{
		theme.titleStyle().Render(T(m.locale, keySettingsTitle)),
		theme.dividerStyle().Render(strings.Repeat("─", max(20, innerW))),
		"",
		theme.sectionTitleStyle().Render(T(m.locale, keySettingsEndpoints)),
		fmt.Sprintf("  User      %s", firstNonEmpty(m.store.CurrentUserID, "-")),
		fmt.Sprintf("  Device    %s (%s)", firstNonEmpty(m.cfg.DeviceID, "cheesebox-dev"), firstNonEmpty(m.cfg.Platform, "cli")),
		fmt.Sprintf("  API       %s", firstNonEmpty(m.cfg.APIBaseURL, "http://127.0.0.1:18079")),
		fmt.Sprintf("  TCP       %s", firstNonEmpty(m.cfg.TCPAddr, "127.0.0.1:5148")),
		fmt.Sprintf("  S2S Dev   %s", s2sState),
		"",
		theme.sectionTitleStyle().Render(T(m.locale, keySettingsReceiveOpt)),
	}
	for _, item := range optLabels {
		mark := "○"
		style := theme.hintStyle()
		if m.store.UserReceiveOpt == item.opt {
			mark = "●"
			style = theme.keyCapStyle()
		}
		lines = append(lines, "  "+style.Render(mark+" "+item.name))
	}

	lines = append(lines,
		"",
		theme.sectionTitleStyle().Render(T(m.locale, keySettingsSecurity)),
		"  "+theme.keyCapStyle().Render("/kick <deviceId>")+"  "+theme.hintStyle().Render("Kick a specific device session"),
		"  "+theme.keyCapStyle().Render("/kickall")+"          "+theme.hintStyle().Render("Force sign-out across all devices"),
		"  "+theme.keyCapStyle().Render("/logout  (or L)")+"   "+theme.hintStyle().Render("Revoke current token and return to login"),
		"",
		theme.sectionTitleStyle().Render(T(m.locale, keySettingsAppearance)),
		fmt.Sprintf("  Theme     %s  (Ctrl+T)", m.theme),
		fmt.Sprintf("  Locale    %s  (Ctrl+L)", m.locale),
		fmt.Sprintf("  Compact   %v  (Ctrl+F)", m.expanded),
	)
	return padLines(lines, height)
}

func (m AppModel) logsFullView(theme Theme, innerW, height int) string {
	header := theme.titleStyle().Render(T(m.locale, keyLogsTitle))
	rule := theme.dividerStyle().Render(strings.Repeat("─", max(20, innerW)))
	lines := []string{header, rule}
	if m.debugLog == nil {
		lines = append(lines, theme.hintStyle().Render(T(m.locale, keyLogsEmpty)))
	} else {
		lines = append(lines, m.debugLog.RenderLines(theme, innerW, max(1, height-2), T(m.locale, keyLogsEmpty))...)
	}
	return padLines(lines, height)
}

func (m AppModel) ThemeName() ThemeName {
	return m.theme
}

func (m *AppModel) SetTheme(name ThemeName) {
	m.theme = name
}

func (m *AppModel) SetLocale(name LocaleName) {
	m.locale = name
	m.applyText()
}

func (m *AppModel) applyText() {
	if m.locale == LocaleZhCN {
		m.input.Placeholder = "输入消息或 / 命令（? 查看全部命令）"
	} else {
		m.input.Placeholder = "Message or /command (? for help)"
	}
}

func (m AppModel) Focus() int {
	return int(m.focus)
}

func (m AppModel) ShowHelp() bool {
	return m.showHelp
}

func (m AppModel) targetConversationID() string {
	if m.store.ActiveConversation != "" {
		return m.store.ActiveConversation
	}
	if id, ok := m.selectedConversationID(); ok {
		return id
	}
	return ""
}

func (m AppModel) selectedConversationID() (string, bool) {
	switch normalizeNav(m.store.ActiveNav) {
	case domain.NavKeyContacts:
		rows := m.buildContactRows()
		if len(rows) == 0 {
			return "", false
		}
		idx := m.selected
		if idx < 0 {
			idx = 0
		}
		if idx >= len(rows) {
			idx = len(rows) - 1
		}
		row := rows[idx]
		switch row.kind {
		case contactRowFriend:
			if m.store.CurrentUserID == "" {
				return "", false
			}
			return buildDirectConversationID(m.store.CurrentUserID, row.id), true
		case contactRowGroup:
			return "g:" + row.id, true
		default:
			return "", false
		}
	case domain.NavKeyChats:
		if len(m.store.ConversationOrder) == 0 {
			return "", false
		}
		idx := m.selected
		if idx >= len(m.store.ConversationOrder) {
			idx = len(m.store.ConversationOrder) - 1
		}
		return m.store.ConversationOrder[idx], true
	default:
		return "", false
	}
}

func buildDirectConversationID(currentUserID, friendUserID string) string {
	if currentUserID <= friendUserID {
		return "s:" + currentUserID + ":" + friendUserID
	}
	return "s:" + friendUserID + ":" + currentUserID
}

func (m *AppModel) setActiveNav(nav domain.NavKey) {
	norm := normalizeNav(nav)
	if normalizeNav(m.store.ActiveNav) == norm {
		return
	}
	m.store.SetActiveNav(norm)
	m.selected = 0
	if norm == domain.NavKeyContacts {
		// 跳过第一个纯标题行，直接选中首个可操作项（若有）。
		rows := m.buildContactRows()
		for i, r := range rows {
			if r.kind != contactRowSection {
				m.selected = i
				break
			}
		}
	}
}

func (m AppModel) selectedIncomingRequestUserID() (string, bool) {
	if normalizeNav(m.store.ActiveNav) != domain.NavKeyContacts {
		return "", false
	}
	rows := m.buildContactRows()
	if len(rows) == 0 || m.selected < 0 || m.selected >= len(rows) {
		return "", false
	}
	if rows[m.selected].kind == contactRowIncomingReq && rows[m.selected].id != "" {
		return rows[m.selected].id, true
	}
	return "", false
}

func (m *AppModel) stepConversation(delta int) bool {
	total := len(m.store.ConversationOrder)
	if total <= 1 {
		return false
	}
	next := m.selected + delta
	if next < 0 {
		next = 0
	}
	if next >= total {
		next = total - 1
	}
	if next == m.selected {
		return false
	}
	m.selected = next
	return true
}

func (m *AppModel) moveDown() {
	if m.focus != focusList {
		return
	}
	total := m.listLength()
	if total <= 0 {
		return
	}
	if m.selected < total-1 {
		m.selected++
	}
}

func (m *AppModel) moveUp() {
	if m.focus != focusList {
		return
	}
	if m.selected > 0 {
		m.selected--
	}
}

func (m AppModel) listLength() int {
	switch normalizeNav(m.store.ActiveNav) {
	case domain.NavKeyContacts:
		return len(m.buildContactRows())
	case domain.NavKeyChats:
		return len(m.store.ConversationOrder)
	default:
		return 0
	}
}

func normalizeNav(nav domain.NavKey) domain.NavKey {
	switch nav {
	case domain.NavKeyFriends, domain.NavKeyGroups, domain.NavKeyContacts:
		return domain.NavKeyContacts
	case domain.NavKeySettings:
		return domain.NavKeySettings
	case domain.NavKeyLogs:
		return domain.NavKeyLogs
	default:
		return domain.NavKeyChats
	}
}

func joinColumns(left, right string, leftW int, divider string) string {
	leftLines := strings.Split(left, "\n")
	rightLines := strings.Split(right, "\n")
	n := max(len(leftLines), len(rightLines))
	rows := make([]string, n)
	for i := range rows {
		l, r := "", ""
		if i < len(leftLines) {
			l = leftLines[i]
		}
		if i < len(rightLines) {
			r = rightLines[i]
		}
		rows[i] = lipgloss.PlaceHorizontal(leftW, lipgloss.Left, l) + divider + r
	}
	return strings.Join(rows, "\n")
}

func padLines(lines []string, height int) string {
	if len(lines) > height {
		lines = lines[:height]
	}
	for len(lines) < height {
		lines = append(lines, "")
	}
	return strings.Join(lines, "\n")
}

func visibleOffset(selected, total, window int) int {
	if total <= window || window <= 0 {
		return 0
	}
	offset := selected - window + 1
	if offset < 0 {
		return 0
	}
	maxOffset := total - window
	if offset > maxOffset {
		return maxOffset
	}
	return offset
}

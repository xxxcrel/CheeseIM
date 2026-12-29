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

type convFilter int

const (
	convFilterAll convFilter = iota
	convFilterUnread
	convFilterGroups
)

const (
	minBodyHeight   = 14
	debugPanelWidth = 42
)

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

type settingsActionRow struct {
	id    string
	label string
	value string
}

type AppModel struct {
	store           *store.AppStore
	cfg             config.RuntimeConfig
	focus           focusArea
	showHelp        bool
	selected        int
	scrollOffset    int
	searchQuery     string
	filter          convFilter
	inspectorOpen   bool
	slashIndex      int
	paletteOpen     bool
	paletteInput    textinput.Model
	paletteSelected int
	settingsIndex   int
	input           textinput.Model
	theme           ThemeName
	locale          LocaleName
	expanded        bool
	width           int
	height          int
	debugLog        *DebugLogModel
}

func NewAppModel(appStore *store.AppStore, cfg config.RuntimeConfig) AppModel {
	input := textinput.New()
	input.Prompt = "❯ "
	input.CharLimit = 1000
	input.Width = 48

	paletteInput := textinput.New()
	paletteInput.Prompt = "❯ "
	paletteInput.CharLimit = 120
	paletteInput.Width = 54

	model := AppModel{
		store:        appStore,
		cfg:          cfg,
		focus:        focusList,
		input:        input,
		paletteInput: paletteInput,
		theme:        defaultTheme().Name,
		locale:       defaultLocale(),
		expanded:     false,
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

func (m *AppModel) SetConfig(cfg config.RuntimeConfig) {
	m.cfg = cfg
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

func (m AppModel) PaletteOpen() bool {
	return m.paletteOpen
}

func (m AppModel) InspectorOpen() bool {
	return m.inspectorOpen
}

func (m *AppModel) updateInputWidth() {
	_, rightW, _ := m.computeLayout()
	// 预留圆角输入框边框(2) + 内边距(2) + 提示符(2) + 模式标签(6)
	w := rightW - 14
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
		if msg.Type == tea.KeyCtrlC {
			return m, tea.Quit
		}

		// 1. Ctrl+K 命令与快速跳转浮层优先拦截输入
		if m.paletteOpen {
			return m.updatePalette(msg)
		}

		// 2. 全局功能快捷键（不受列表/输入焦点影响）
		switch msg.Type {
		case tea.KeyCtrlK:
			m.openPalette()
			return m, nil
		case tea.KeyCtrlO:
			m.inspectorOpen = !m.inspectorOpen
			m.updateInputWidth()
			return m, nil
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

		// 3. 输入框焦点：支持交互式 `/` 命令菜单导航、Tab 补全与消息发送
		if m.focus == focusInput {
			return m.updateInputFocus(msg)
		}

		// 4. 列表 / 页面焦点
		return m.updateListFocus(msg)
	}
	return m, nil
}

func (m *AppModel) openPalette() {
	m.paletteOpen = true
	m.paletteSelected = 0
	m.paletteInput.SetValue("")
	m.paletteInput.Focus()
	m.input.Blur()
}

func (m *AppModel) closePalette() {
	m.paletteOpen = false
	m.paletteInput.Blur()
	if m.focus == focusInput {
		m.input.Focus()
	}
}

func (m AppModel) updatePalette(msg tea.KeyMsg) (tea.Model, tea.Cmd) {
	items := buildPaletteItems(m.store, m.paletteInput.Value(), m.locale)
	switch msg.Type {
	case tea.KeyEsc, tea.KeyCtrlK:
		m.closePalette()
		return m, nil
	case tea.KeyUp, tea.KeyCtrlP:
		if m.paletteSelected > 0 {
			m.paletteSelected--
		}
		return m, nil
	case tea.KeyDown, tea.KeyCtrlN:
		if m.paletteSelected < len(items)-1 {
			m.paletteSelected++
		}
		return m, nil
	case tea.KeyEnter:
		if len(items) == 0 {
			m.closePalette()
			return m, nil
		}
		idx := clampIndex(m.paletteSelected, len(items))
		chosen := items[idx]
		m.closePalette()
		return m.executePaletteItem(chosen)
	}

	var cmd tea.Cmd
	before := m.paletteInput.Value()
	m.paletteInput, cmd = m.paletteInput.Update(msg)
	if m.paletteInput.Value() != before {
		m.paletteSelected = 0
	}
	return m, cmd
}

func (m AppModel) executePaletteItem(item paletteItem) (tea.Model, tea.Cmd) {
	if item.kind != paletteKindAction {
		if item.conversationID == "" {
			return m, nil
		}
		m.showHelp = false
		m.filter = convFilterAll
		m.searchQuery = ""
		m.scrollOffset = 0
		m.setActiveNav(domain.NavKeyChats)
		m.selectConversationByID(item.conversationID)
		m.focus = focusInput
		m.input.Focus()
		convID := item.conversationID
		return m, func() tea.Msg { return OpenConversationMsg{ConversationID: convID} }
	}

	switch item.actionID {
	case "toggle_inspector":
		m.inspectorOpen = !m.inspectorOpen
		m.updateInputWidth()
	case "cycle_filter":
		m.cycleFilter()
	case "cycle_theme":
		m.theme = nextTheme(m.theme)
	case "cycle_locale":
		m.locale = nextLocale(m.locale)
		m.applyText()
	case "toggle_logs":
		if m.debugLog != nil {
			m.debugLog.Toggle()
			m.updateInputWidth()
		}
	case "toggle_compact":
		m.expanded = !m.expanded
		m.updateInputWidth()
	case "reconnect":
		return m, func() tea.Msg { return ReconnectMsg{} }
	case "open_help":
		m.showHelp = true
	case "logout":
		return m, func() tea.Msg { return LogoutRequestedMsg{} }
	}
	return m, nil
}

func (m AppModel) updateInputFocus(msg tea.KeyMsg) (tea.Model, tea.Cmd) {
	slashMatches := matchingSlashCommands(m.input.Value())
	hasSlashMenu := len(slashMatches) > 0

	switch msg.String() {
	case "enter":
		text := strings.TrimSpace(m.input.Value())
		if text == "" {
			return m, nil
		}
		if hasSlashMenu {
			idx := clampIndex(m.slashIndex, len(slashMatches))
			spec := slashMatches[idx]
			if strings.ToLower(text) != spec.name {
				if spec.needsArgs {
					m.input.SetValue(spec.name + " ")
					m.input.CursorEnd()
					m.slashIndex = 0
					return m, nil
				}
				text = spec.name
			}
		}
		m.input.SetValue("")
		m.slashIndex = 0
		return m, func() tea.Msg { return SubmitInputMsg{Text: text} }
	case "up":
		if hasSlashMenu {
			if m.slashIndex > 0 {
				m.slashIndex--
			}
			return m, nil
		}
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
		if hasSlashMenu {
			if m.slashIndex < len(slashMatches)-1 {
				m.slashIndex++
			}
			return m, nil
		}
		if m.input.Value() == "" && normalizeNav(m.store.ActiveNav) == domain.NavKeyChats {
			if m.stepConversation(1) {
				if convID, ok := m.selectedConversationID(); ok {
					m.scrollOffset = 0
					return m, func() tea.Msg { return OpenConversationMsg{ConversationID: convID} }
				}
			}
			return m, nil
		}
	case "tab":
		if hasSlashMenu {
			idx := clampIndex(m.slashIndex, len(slashMatches))
			spec := slashMatches[idx]
			fill := spec.name
			if spec.needsArgs {
				fill += " "
			}
			m.input.SetValue(fill)
			m.input.CursorEnd()
			m.slashIndex = 0
			return m, nil
		}
		m.focus = focusList
		m.input.Blur()
		return m, func() tea.Msg { return InputChangedMsg{} }
	case "esc":
		if m.input.Value() != "" {
			m.input.SetValue("")
			m.slashIndex = 0
			return m, func() tea.Msg { return InputChangedMsg{} }
		}
		m.focus = focusList
		m.input.Blur()
		return m, func() tea.Msg { return InputChangedMsg{} }
	}

	before := m.input.Value()
	var cmd tea.Cmd
	m.input, cmd = m.input.Update(msg)
	if m.input.Value() != before {
		m.slashIndex = 0
		value := m.input.Value()
		return m, tea.Batch(cmd, func() tea.Msg { return InputChangedMsg{Text: value} })
	}
	return m, cmd
}

func (m AppModel) updateListFocus(msg tea.KeyMsg) (tea.Model, tea.Cmd) {
	nav := normalizeNav(m.store.ActiveNav)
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
		m.focus = focusInput
		m.input.Focus()
	case "j", "down":
		if nav == domain.NavKeySettings {
			rows := m.settingsActionRows()
			if m.settingsIndex < len(rows)-1 {
				m.settingsIndex++
			}
		} else {
			m.moveDown()
		}
	case "k", "up":
		if nav == domain.NavKeySettings {
			if m.settingsIndex > 0 {
				m.settingsIndex--
			}
		} else {
			m.moveUp()
		}
	case "f":
		if nav == domain.NavKeyChats {
			m.cycleFilter()
		}
	case "i":
		if nav == domain.NavKeyChats {
			m.inspectorOpen = !m.inspectorOpen
			m.updateInputWidth()
		}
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
	case "enter", " ":
		if nav == domain.NavKeySettings {
			return m.activateSelectedSetting()
		}
		if msg.String() == " " {
			return m, nil
		}
		if reqUserID, ok := m.selectedIncomingRequestUserID(); ok {
			return m, func() tea.Msg { return SubmitInputMsg{Text: "/accept " + reqUserID} }
		}
		if conversationID, ok := m.selectedConversationID(); ok {
			m.scrollOffset = 0
			m.searchQuery = ""
			if nav == domain.NavKeyContacts {
				m.setActiveNav(domain.NavKeyChats)
			}
			m.focus = focusInput
			m.input.Focus()
			return m, func() tea.Msg { return OpenConversationMsg{ConversationID: conversationID} }
		}
	case "x":
		if nav == domain.NavKeyContacts {
			if cmdText := m.selectedContactSecondaryCommand(); cmdText != "" {
				return m, func() tea.Msg { return SubmitInputMsg{Text: cmdText} }
			}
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
		if nav == domain.NavKeySettings {
			return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 0} }
		}
	case "b":
		if nav == domain.NavKeySettings {
			return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 1} }
		}
		if nav == domain.NavKeyContacts {
			if uid, ok := m.selectedFriendUserID(); ok {
				return m, func() tea.Msg { return SubmitInputMsg{Text: "/block " + uid} }
			}
		}
	case "d":
		if nav == domain.NavKeySettings {
			return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 2} }
		}
	case "L":
		if nav == domain.NavKeySettings {
			return m, func() tea.Msg { return LogoutRequestedMsg{} }
		}
	case "esc":
		if m.showHelp {
			m.showHelp = false
		} else if m.searchQuery != "" {
			m.searchQuery = ""
		} else if m.inspectorOpen {
			m.inspectorOpen = false
			m.updateInputWidth()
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
		m.slashIndex = 0
	case "q":
		return m, tea.Quit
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

	// 顶栏(1) + 顶部细线(1) + 底栏(1) = 3 行，无外框最大化终端内容高度
	bodyH = h - 3
	if bodyH < minBodyHeight {
		bodyH = minBodyHeight
	}

	extraRight := 0
	nav := normalizeNav(m.store.ActiveNav)
	if m.inspectorOpen && nav == domain.NavKeyChats && w >= 96 {
		extraRight += inspectorPanelWidth + 3
	}
	if m.debugLog != nil && m.debugLog.IsEnabled() && nav != domain.NavKeyLogs && w >= 100 {
		extraRight += debugPanelWidth + 3
	}

	avail := w - extraRight - 3 // 中间细线分隔 " │ "
	if avail < 44 {
		avail = 44
	}
	leftW = avail * 28 / 100
	if leftW < 24 {
		leftW = 24
	}
	if leftW > 36 {
		leftW = 36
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
	topRule := theme.dividerStyle().Render(strings.Repeat("─", w))

	var body string
	nav := normalizeNav(m.store.ActiveNav)

	switch {
	case m.paletteOpen:
		items := buildPaletteItems(m.store, m.paletteInput.Value(), m.locale)
		body = renderCommandPalette(m.paletteInput.View(), items, m.paletteSelected, m.locale, theme, w, bodyH)
	case m.showHelp:
		modalW := min(104, max(54, w-6))
		card := theme.modalBoxStyle().Width(modalW).Render(helpView(m.locale, theme, modalW-4))
		body = lipgloss.Place(w, bodyH, lipgloss.Center, lipgloss.Center, card)
	case nav == domain.NavKeySettings:
		body = m.settingsView(theme, max(48, w-2), bodyH)
	case nav == domain.NavKeyLogs:
		body = m.logsFullView(theme, max(48, w-2), bodyH)
	case nav == domain.NavKeyContacts:
		div := " " + theme.dividerStyle().Render("│") + " "
		left := m.contactsListView(theme, leftW, bodyH)
		right := m.renderContactsDetailPane(theme, rightW, bodyH)
		body = joinColumns(left, right, leftW, div)
		if m.debugLog != nil && m.debugLog.IsEnabled() && w >= 100 {
			drawer := m.debugLog.ViewWithHeight(theme, bodyH)
			if drawer != "" {
				body = joinColumns(body, drawer, leftW+3+rightW, div)
			}
		}
	default:
		divStyle := theme.dividerStyle()
		if m.focus == focusInput {
			divStyle = theme.focusDividerStyle()
		}
		div := " " + divStyle.Render("│") + " "
		mutedDiv := " " + theme.dividerStyle().Render("│") + " "
		left := m.conversationsListView(theme, leftW, bodyH)
		right := m.chatView(theme, rightW, bodyH)
		body = joinColumns(left, right, leftW, div)
		curW := leftW + 3 + rightW

		if m.inspectorOpen && w >= 96 {
			insp := m.renderInspectorPane(theme, inspectorPanelWidth, bodyH)
			body = joinColumns(body, insp, curW, mutedDiv)
			curW += 3 + inspectorPanelWidth
		}
		if m.debugLog != nil && m.debugLog.IsEnabled() && w >= 100 {
			drawer := m.debugLog.ViewWithHeight(theme, bodyH)
			if drawer != "" {
				body = joinColumns(body, drawer, curW, mutedDiv)
			}
		}
	}

	bottomBar := m.renderBottomBar(theme, w)
	return strings.Join([]string{topBar, topRule, body, bottomBar}, "\n")
}

func (m AppModel) renderTopBar(theme Theme, width int) string {
	brand := theme.brandStyle().Render("◆ CheeseBox")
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
	paletteHint := theme.barTextStyle().Render(" ⌘/Ctrl+K")
	themeTag := theme.barTextStyle().Render(" [" + string(m.theme) + "] ")
	right := strings.Join(tabParts, theme.barTextStyle().Render(" ")) + paletteHint + themeTag

	gap := width - lipgloss.Width(left) - lipgloss.Width(right)
	if gap < 1 {
		right = strings.Join(tabParts, theme.barTextStyle().Render(" ")) + themeTag
		gap = max(1, width-lipgloss.Width(left)-lipgloss.Width(right))
	}
	filler := theme.barTextStyle().Render(strings.Repeat(" ", gap))
	return left + filler + right
}

func (m AppModel) renderBottomBar(theme Theme, width int) string {
	var hints string
	if m.paletteOpen {
		hints = labelByLocale(m.locale, "↑↓ 选择 · Enter 打开/执行 · Esc 关闭面板", "↑↓ select · Enter run · Esc close palette")
	} else if m.focus == focusInput {
		hints = labelByLocale(m.locale, "Enter 发送 · / 命令菜单 · Ctrl+K 检索 · ↑↓ 切会话 · Esc 返回列表", "Enter send · / menu · Ctrl+K palette · ↑↓ chats · Esc list")
	} else {
		switch normalizeNav(m.store.ActiveNav) {
		case domain.NavKeySettings:
			hints = labelByLocale(m.locale, "↑↓ 选择 · Enter 应用 · n/b/d 接收策略 · L 退出 · Ctrl+K 面板 · ? 帮助", "↑↓ select · Enter apply · n/b/d opt · L logout · Ctrl+K palette · ? help")
		case domain.NavKeyLogs:
			hints = labelByLocale(m.locale, "1-4 切页 · Ctrl+K 面板 · Ctrl+T 主题 · ? 帮助 · Ctrl+C 退出", "1-4 tabs · Ctrl+K palette · Ctrl+T theme · ? help · Ctrl+C quit")
		case domain.NavKeyContacts:
			hints = labelByLocale(m.locale, "↑↓ 选择 · Enter 开聊/同意 · x 拒绝/撤回/解封 · b 拉黑 · Ctrl+K 面板", "↑↓ select · Enter chat/accept · x reject/cancel/unblock · b block · Ctrl+K")
		default:
			hints = labelByLocale(m.locale, "↑↓ 选择 · Enter 开聊 · f 筛选 · Ctrl+O 详情 · Ctrl+K 检索 · / 命令 · ? 帮助", "↑↓ select · Enter chat · f filter · Ctrl+O inspector · Ctrl+K palette · / cmd · ?")
		}
	}

	left := theme.hintStyle().Render(" " + hints)
	right := ""
	toastMsg := m.store.Toast.Message
	if m.store.Toast.Error != nil {
		toastMsg = FormatErrorDisplay(m.locale, *m.store.Toast.Error)
	}
	if toastMsg != "" {
		msg := truncateRunes(toastMsg, max(20, width/2))
		switch m.store.Toast.Kind {
		case domain.ToastKindError:
			right = theme.errorStyle().Render("× " + msg + " ")
		case domain.ToastKindSuccess:
			right = theme.successStyle().Render("✓ " + msg + " ")
		case domain.ToastKindWarning:
			right = theme.warningStyle().Render("! " + msg + " ")
		default:
			right = theme.hintStyle().Render("· " + msg + " ")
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

func (m *AppModel) cycleFilter() {
	m.filter = (m.filter + 1) % 3
	m.selected = 0
}

func (m AppModel) filteredConversationIDs() []string {
	if m.filter == convFilterAll {
		return m.store.ConversationOrder
	}
	out := make([]string, 0, len(m.store.ConversationOrder))
	for _, convID := range m.store.ConversationOrder {
		conv := m.store.Conversations[convID]
		switch m.filter {
		case convFilterUnread:
			if conv.UnreadCount > 0 {
				out = append(out, convID)
			}
		case convFilterGroups:
			if conv.Kind == domain.ConversationKindGroup || strings.HasPrefix(convID, "g:") {
				out = append(out, convID)
			}
		}
	}
	return out
}

func (m *AppModel) selectConversationByID(convID string) {
	ids := m.filteredConversationIDs()
	for i, id := range ids {
		if id == convID {
			m.selected = i
			return
		}
	}
}

func (m AppModel) conversationsListView(theme Theme, innerW, height int) string {
	unreadChats := 0
	groupChats := 0
	for _, id := range m.store.ConversationOrder {
		c := m.store.Conversations[id]
		if c.UnreadCount > 0 {
			unreadChats++
		}
		if c.Kind == domain.ConversationKindGroup || strings.HasPrefix(id, "g:") {
			groupChats++
		}
	}

	allLabel := fmt.Sprintf("%s %d", T(m.locale, keyFilterAll), len(m.store.ConversationOrder))
	unreadLabel := T(m.locale, keyFilterUnread)
	if unreadChats > 0 {
		unreadLabel = fmt.Sprintf("%s %d", unreadLabel, unreadChats)
	}
	groupLabel := T(m.locale, keyFilterGroups)
	if groupChats > 0 {
		groupLabel = fmt.Sprintf("%s %d", groupLabel, groupChats)
	}

	filterRow := lipgloss.JoinHorizontal(
		lipgloss.Top,
		theme.filterPillStyle(m.filter == convFilterAll).Render(allLabel),
		" ",
		theme.filterPillStyle(m.filter == convFilterUnread).Render(unreadLabel),
		" ",
		theme.filterPillStyle(m.filter == convFilterGroups).Render(groupLabel),
	)
	rule := theme.dividerStyle().Render(strings.Repeat("─", max(12, innerW)))

	ids := m.filteredConversationIDs()
	if len(ids) == 0 {
		return padLines([]string{filterRow, rule, "", theme.chatEmptyStateStyle().Render("  " + T(m.locale, keyListEmpty))}, height)
	}

	lines := []string{filterRow, rule}
	availRows := max(1, height-2)
	twoLine := !m.expanded && availRows >= 6
	rowsPerItem := 1
	if twoLine {
		rowsPerItem = 2
	}
	maxItems := max(1, availRows/rowsPerItem)
	sel := clampIndex(m.selected, len(ids))
	start := visibleOffset(sel, len(ids), maxItems)
	end := min(len(ids), start+maxItems)

	for idx := start; idx < end; idx++ {
		convID := ids[idx]
		conv := m.store.Conversations[convID]
		isSelected := idx == sel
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

		tsStr := ""
		tsW := 0
		if conv.LastMessageTime > 0 && badge == "" {
			tsStr = theme.subtleStyle().Render(formatShortListTime(conv.LastMessageTime))
			tsW = lipgloss.Width(tsStr) + 1
		}

		title := displayConversationTitle(m.store, convID)
		titleBudget := max(8, innerW-lipgloss.Width(marker)-lipgloss.Width(glyphs)-badgeW-tsW)
		rowText := marker + glyphs + truncateRunes(title, titleBudget)
		styledRow := theme.listItemStyle(isSelected, m.focus == focusList).Render(rowText)

		rightMeta := badge
		if rightMeta == "" {
			rightMeta = tsStr
		}
		if rightMeta != "" {
			gap := max(1, innerW-lipgloss.Width(styledRow)-lipgloss.Width(rightMeta))
			styledRow = styledRow + strings.Repeat(" ", gap) + rightMeta
		}
		lines = append(lines, styledRow)

		if twoLine {
			preview := resolveConversationPreview(conv, m.locale, m.store.CurrentUserID)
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
			if isSelected {
				lines = append(lines, theme.listItemStyle(true, m.focus == focusList).Render(truncateRunes(text, innerW)))
			} else {
				lines = append(lines, theme.hintStyle().Render(truncateRunes(text, innerW)))
			}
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

	// 输入中状态指示条（展示于输入框正上方，不挤压顶栏）
	typingLine := ""
	if m.store.ActiveConversation != "" {
		if indicator, active := m.store.ActiveTyping(m.store.ActiveConversation, time.Now().UnixMilli()); active {
			who := displaySenderLabel(m.store, indicator.SenderID, indicator.SenderLabel)
			typingLine = theme.accentTextStyle().Render("◌ " + who + labelByLocale(m.locale, " 正在输入…", " is typing…"))
		}
	}

	// 交互式斜杠命令浮层
	slashPopup := ""
	slashLines := 0
	if m.focus == focusInput {
		matches := matchingSlashCommands(m.input.Value())
		if len(matches) > 0 {
			slashPopup = renderSlashPopup(matches, m.slashIndex, m.locale, theme, innerW)
			slashLines = lipgloss.Height(slashPopup)
		}
	}

	// Claude/Codex 风格圆角输入框（高 3 行）
	composerBox := m.renderComposerBox(theme, innerW)
	composerH := lipgloss.Height(composerBox)

	overhead := 2 + composerH + slashLines
	if typingLine != "" {
		overhead++
	}
	msgSpace := max(1, height-overhead)

	var msgLines []string
	if m.store.ActiveConversation == "" {
		msgLines = []string{
			theme.titleStyle().Render("◆ CheeseBox"),
			"",
			theme.chatEmptyStateStyle().Render(T(m.locale, keyChatSelectPrompt)),
		}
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
	if typingLine != "" {
		rows = append(rows, typingLine)
	}
	if slashPopup != "" {
		rows = append(rows, strings.Split(slashPopup, "\n")...)
	}
	rows = append(rows, strings.Split(composerBox, "\n")...)
	return padLines(rows, height)
}

func (m AppModel) renderComposerBox(theme Theme, innerW int) string {
	boxInnerW := max(16, innerW-4)
	modeTag := "MSG"
	if strings.HasPrefix(strings.TrimSpace(m.input.Value()), "/") {
		modeTag = "CMD"
	}
	tagStyle := theme.badgeStyle()
	if modeTag == "CMD" {
		tagStyle = theme.softTagStyle()
	}
	tag := tagStyle.Render(modeTag)

	inputView := m.input.View()
	gap := max(1, boxInnerW-lipgloss.Width(inputView)-lipgloss.Width(tag))
	line := inputView + strings.Repeat(" ", gap) + tag
	return theme.composerBoxStyle(m.focus == focusInput).Width(max(20, innerW-2)).Render(line)
}

func (m AppModel) renderChatHeader(theme Theme, innerW int) string {
	convID := m.store.ActiveConversation
	if convID == "" {
		return theme.sectionTitleStyle().Render(strings.ToUpper(T(m.locale, keyChatTitle)))
	}
	conv, ok := m.store.Conversations[convID]
	title := displayConversationTitle(m.store, convID)
	kindBadge := "DM"
	if strings.HasPrefix(convID, "g:") || (ok && conv.Kind == domain.ConversationKindGroup) {
		kindBadge = "GROUP"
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
	left := strings.Join(parts, " ")

	var rightParts []string
	if ok && (conv.PeerReadSeq > 0 || conv.PeerDeliveredSeq > 0) {
		rightParts = append(rightParts, theme.subtleStyle().Render(fmt.Sprintf("R:%d D:%d", conv.PeerReadSeq, conv.PeerDeliveredSeq)))
	}
	if m.inspectorOpen {
		rightParts = append(rightParts, theme.softTagStyle().Render("INFO"))
	}
	right := strings.Join(rightParts, " ")
	if right == "" {
		return truncateRunes(left, innerW)
	}
	gap := innerW - lipgloss.Width(left) - lipgloss.Width(right)
	if gap < 2 {
		return left
	}
	return left + strings.Repeat(" ", gap) + right
}

// renderMessageLines 按经典 IM 左右两端对齐渲染消息：
// 支持跨天日期分割线、3 分钟同发送者消息合并，以及每条己方消息独立的送达/已读状态标识。
func (m AppModel) renderMessageLines(items []domain.MessageItem, theme Theme, innerW int) []string {
	if innerW < 24 {
		innerW = 24
	}
	maxBubbleW := max(18, innerW*66/100)
	lines := make([]string, 0, len(items)*3)

	var prevTimeMs int64
	var prevSender string
	var prevSelf bool
	prevRevoked := true

	for idx, item := range items {
		curMs := effectiveMsgMs(item.SendTime, item.CreateTime)
		if idx == 0 || !isSameLocalDay(prevTimeMs, curMs) {
			if idx > 0 {
				lines = append(lines, "")
			}
			if curMs > 0 {
				lines = append(lines, m.renderDateDivider(curMs, theme, innerW))
			}
		}

		curSender := firstNonEmpty(item.SenderID, item.SenderLabel)
		grouped := idx > 0 &&
			!prevRevoked &&
			!item.Revoked &&
			item.Self == prevSelf &&
			curSender == prevSender &&
			isSameLocalDay(prevTimeMs, curMs) &&
			curMs > 0 && prevTimeMs > 0 &&
			curMs-prevTimeMs < 3*60*1000

		if idx > 0 && !grouped && isSameLocalDay(prevTimeMs, curMs) {
			lines = append(lines, "")
		}

		ts := formatMessageTime(item.SendTime, item.CreateTime)

		if item.Self {
			if !grouped {
				selfLabel := labelByLocale(m.locale, "我", "me")
				metaLine := theme.subtleStyle().Render(ts) + " " + theme.senderSelfStyle().Render(selfLabel)
				lines = append(lines, alignRight(metaLine, innerW))
			}

			bar := theme.senderSelfStyle().Render("┃")
			if item.Revoked {
				label := ResolvePreviewText(m.locale, "REVOKE", item.Self, item.Content)
				if item.RevokedBy != "" {
					label = fmt.Sprintf("[revoked by %s]", item.RevokedBy)
				}
				revLine := theme.revokedStyle().Render(label) + " " + bar
				lines = append(lines, alignRight(revLine, innerW))
			} else {
				contentText := item.Content
				if pt := strings.ToUpper(strings.TrimSpace(item.PreviewType)); pt != "" && pt != "TEXT" {
					contentText = ResolvePreviewText(m.locale, pt, item.Self, item.Content)
				}
				statusMark := renderDeliveryCheckmark(item, theme)
				wrapped := lipgloss.NewStyle().MaxWidth(maxBubbleW).Render(contentText)
				textLines := strings.Split(wrapped, "\n")
				for i, tl := range textLines {
					row := theme.chatContentSelf().Render(tl)
					if i == len(textLines)-1 && statusMark != "" {
						row = statusMark + " " + row
					}
					lines = append(lines, alignRight(row+" "+bar, innerW))
				}
			}
		} else {
			if !grouped {
				sender := truncateRunes(displaySenderLabel(m.store, item.SenderID, item.SenderLabel), 20)
				metaLine := theme.senderPeerStyle().Render(sender) + " " + theme.subtleStyle().Render(ts)
				lines = append(lines, metaLine)
			}

			bar := theme.dividerStyle().Render("│")
			if item.Revoked {
				label := ResolvePreviewText(m.locale, "REVOKE", item.Self, item.Content)
				if item.RevokedBy != "" {
					label = fmt.Sprintf("[revoked by %s]", item.RevokedBy)
				}
				lines = append(lines, bar+" "+theme.revokedStyle().Render(label))
			} else {
				contentText := item.Content
				if pt := strings.ToUpper(strings.TrimSpace(item.PreviewType)); pt != "" && pt != "TEXT" {
					contentText = ResolvePreviewText(m.locale, pt, item.Self, item.Content)
				}
				wrapped := lipgloss.NewStyle().MaxWidth(maxBubbleW).Render(contentText)
				textLines := strings.Split(wrapped, "\n")
				for _, tl := range textLines {
					lines = append(lines, bar+" "+theme.chatContentOther().Render(tl))
				}
			}
		}

		prevTimeMs = curMs
		prevSender = curSender
		prevSelf = item.Self
		prevRevoked = item.Revoked
	}
	return lines
}

func (m AppModel) renderDateDivider(tsMs int64, theme Theme, width int) string {
	label := formatDateLabel(tsMs, m.locale)
	pill := " " + label + " "
	pillW := lipgloss.Width(pill)
	if width <= pillW+4 {
		return theme.subtleStyle().Render(label)
	}
	side := (width - pillW) / 2
	leftRule := theme.dividerStyle().Render(strings.Repeat("─", side))
	rightRule := theme.dividerStyle().Render(strings.Repeat("─", max(0, width-pillW-side)))
	return leftRule + theme.subtleStyle().Render(pill) + rightRule
}

func alignRight(styled string, width int) string {
	w := lipgloss.Width(styled)
	if w >= width {
		return styled
	}
	return strings.Repeat(" ", width-w) + styled
}

func isRawConvTitle(title, convID string) bool {
	t := strings.TrimSpace(title)
	return t == "" || t == convID || strings.HasPrefix(t, "s:") || strings.HasPrefix(t, "g:") ||
		strings.HasPrefix(t, "n:") || strings.HasPrefix(t, "ng:")
}

// displayConversationTitle 统一解析会话展示名（群名 / 好友备注或昵称 / 合法标题 / 对端 ID），屏蔽原始 s:/g: 会话 ID。
func displayConversationTitle(appStore *store.AppStore, convID string) string {
	if appStore == nil {
		return humanConversationTitle(convID, "")
	}
	conv, hasConv := appStore.Conversations[convID]
	isGroup := strings.HasPrefix(convID, "g:") || (hasConv && conv.Kind == domain.ConversationKindGroup)
	if isGroup {
		gid := strings.TrimPrefix(convID, "g:")
		for _, g := range appStore.Groups {
			if g.GroupID == gid && strings.TrimSpace(g.GroupName) != "" {
				return strings.TrimSpace(g.GroupName)
			}
		}
		if hasConv && !isRawConvTitle(conv.Title, convID) {
			return strings.TrimSpace(conv.Title)
		}
		return firstNonEmpty(gid, convID)
	}
	peerID := humanConversationTitle(convID, appStore.CurrentUserID)
	for _, f := range appStore.Friends {
		name := strings.TrimSpace(f.DisplayName)
		if f.UserID == peerID && name != "" && !isRawConvTitle(name, convID) {
			if name != peerID || !hasConv || isRawConvTitle(conv.Title, convID) {
				return name
			}
		}
	}
	if hasConv && !isRawConvTitle(conv.Title, convID) {
		return strings.TrimSpace(conv.Title)
	}
	return peerID
}

func displaySenderLabel(appStore *store.AppStore, senderID, fallback string) string {
	if appStore != nil && senderID != "" {
		for _, f := range appStore.Friends {
			name := strings.TrimSpace(f.DisplayName)
			if f.UserID == senderID && name != "" && name != senderID {
				return name
			}
		}
	}
	return firstNonEmpty(fallback, senderID)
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
	case "sent", "broker_accepted", "committed":
		return theme.hintStyle().Render("✓")
	case "delivered":
		return theme.hintStyle().Render("✓✓")
	case "read":
		return theme.readCheckStyle().Render("✓✓")
	case "failed":
		return theme.errorStyle().Render("×")
	default:
		return ""
	}
}

func effectiveMsgMs(sendTime, createTime int64) int64 {
	if sendTime > 0 {
		return sendTime
	}
	return createTime
}

func isSameLocalDay(aMs, bMs int64) bool {
	if aMs <= 0 || bMs <= 0 {
		return true
	}
	a := time.UnixMilli(aMs)
	b := time.UnixMilli(bMs)
	return a.Year() == b.Year() && a.Month() == b.Month() && a.Day() == b.Day()
}

func formatDateLabel(tsMs int64, locale LocaleName) string {
	t := time.UnixMilli(tsMs)
	now := time.Now()
	if t.Year() == now.Year() && t.Month() == now.Month() && t.Day() == now.Day() {
		return T(locale, keyDateToday)
	}
	y := now.AddDate(0, 0, -1)
	if t.Year() == y.Year() && t.Month() == y.Month() && t.Day() == y.Day() {
		return T(locale, keyDateYesterday)
	}
	return t.Format("2006-01-02")
}

func formatShortListTime(tsMs int64) string {
	if tsMs <= 0 {
		return ""
	}
	t := time.UnixMilli(tsMs)
	now := time.Now()
	if t.Year() == now.Year() && t.Month() == now.Month() && t.Day() == now.Day() {
		return t.Format("15:04")
	}
	return t.Format("01/02")
}

func formatMessageTime(sendTime, createTime int64) string {
	ms := effectiveMsgMs(sendTime, createTime)
	if ms <= 0 {
		return "--:--"
	}
	return time.UnixMilli(ms).Format("15:04")
}

func (m AppModel) settingsActionRows() []settingsActionRow {
	return []settingsActionRow{
		{"recv_0", labelByLocale(m.locale, "0  正常接收与推送", "0  Normal (deliver & push)"), "n"},
		{"recv_1", labelByLocale(m.locale, "1  屏蔽消息通知", "1  Block (reject notifications)"), "b"},
		{"recv_2", labelByLocale(m.locale, "2  全局免打扰", "2  Do Not Disturb (silent)"), "d"},
		{"theme", labelByLocale(m.locale, "切换配色主题", "Cycle theme"), string(m.theme)},
		{"locale", labelByLocale(m.locale, "切换界面语言", "Toggle locale"), string(m.locale)},
		{"compact", labelByLocale(m.locale, "切换紧凑列表密度", "Toggle compact density"), fmt.Sprintf("%v", m.expanded)},
		{"reconnect", labelByLocale(m.locale, "重新连接 IM 网关", "Reconnect gateway"), "R"},
		{"logout", labelByLocale(m.locale, "退出登录（吊销当前 Token）", "Sign out to login"), "L"},
	}
}

func (m AppModel) activateSelectedSetting() (tea.Model, tea.Cmd) {
	rows := m.settingsActionRows()
	if len(rows) == 0 {
		return m, nil
	}
	row := rows[clampIndex(m.settingsIndex, len(rows))]
	switch row.id {
	case "recv_0":
		return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 0} }
	case "recv_1":
		return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 1} }
	case "recv_2":
		return m, func() tea.Msg { return UpdateReceiveOptMsg{ReceiveOpt: 2} }
	case "theme":
		m.theme = nextTheme(m.theme)
	case "locale":
		m.locale = nextLocale(m.locale)
		m.applyText()
	case "compact":
		m.expanded = !m.expanded
		m.updateInputWidth()
	case "reconnect":
		return m, func() tea.Msg { return ReconnectMsg{} }
	case "logout":
		return m, func() tea.Msg { return LogoutRequestedMsg{} }
	}
	return m, nil
}

func (m AppModel) settingsView(theme Theme, innerW, height int) string {
	s2sState := "not configured"
	if strings.TrimSpace(m.cfg.ServerAPISecret) != "" {
		s2sState = "configured"
	}

	rows := m.settingsActionRows()
	sel := clampIndex(m.settingsIndex, len(rows))
	renderActionRow := func(idx int, radioActive bool) string {
		r := rows[idx]
		isSel := idx == sel
		prefix := "  "
		if isSel {
			prefix = "▎ "
		}
		mark := ""
		if idx <= 2 {
			if radioActive {
				mark = "● "
			} else {
				mark = "○ "
			}
		}
		text := prefix + mark + r.label
		val := theme.subtleStyle().Render("[" + r.value + "]")
		if isSel {
			return theme.popupRowStyle(true).Render(text) + "  " + val
		}
		if radioActive {
			return theme.keyCapStyle().Render(text) + "  " + val
		}
		return theme.hintStyle().Render(text) + "  " + val
	}

	lines := []string{
		" " + theme.titleStyle().Render(T(m.locale, keySettingsTitle)),
		" " + theme.dividerStyle().Render(strings.Repeat("─", max(20, innerW-2))),
		"",
		" " + theme.sectionTitleStyle().Render(T(m.locale, keySettingsEndpoints)),
		fmt.Sprintf("   User      %s", firstNonEmpty(m.store.CurrentUserID, "-")),
		fmt.Sprintf("   Device    %s (%s)", firstNonEmpty(m.cfg.DeviceID, "cheesebox-dev"), firstNonEmpty(m.cfg.Platform, "cli")),
		fmt.Sprintf("   API       %s", firstNonEmpty(m.cfg.APIBaseURL, "http://127.0.0.1:18079")),
		fmt.Sprintf("   TCP       %s", firstNonEmpty(m.cfg.TCPAddr, "127.0.0.1:5148")),
		fmt.Sprintf("   S2S Dev   %s", s2sState),
		"",
		" " + theme.sectionTitleStyle().Render(T(m.locale, keySettingsReceiveOpt)),
		" " + renderActionRow(0, m.store.UserReceiveOpt == 0),
		" " + renderActionRow(1, m.store.UserReceiveOpt == 1),
		" " + renderActionRow(2, m.store.UserReceiveOpt == 2),
		"",
		" " + theme.sectionTitleStyle().Render(T(m.locale, keySettingsAppearance)),
		" " + renderActionRow(3, false),
		" " + renderActionRow(4, false),
		" " + renderActionRow(5, false),
		"",
		" " + theme.sectionTitleStyle().Render(T(m.locale, keySettingsSecurity)),
		" " + renderActionRow(6, false),
		" " + renderActionRow(7, false),
		"   " + theme.keyCapStyle().Render("/kick <deviceId>") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "踢出指定设备", "Kick a specific device")),
		"   " + theme.keyCapStyle().Render("/kickall") + "          " + theme.hintStyle().Render(labelByLocale(m.locale, "强制全端下线", "Force sign-out all devices")),
	}
	return padLines(lines, height)
}

func (m AppModel) logsFullView(theme Theme, innerW, height int) string {
	header := " " + theme.titleStyle().Render(T(m.locale, keyLogsTitle))
	rule := " " + theme.dividerStyle().Render(strings.Repeat("─", max(20, innerW-2)))
	lines := []string{header, rule}
	if m.debugLog == nil {
		lines = append(lines, " "+theme.hintStyle().Render(T(m.locale, keyLogsEmpty)))
	} else {
		for _, l := range m.debugLog.RenderLines(theme, max(20, innerW-2), max(1, height-2), T(m.locale, keyLogsEmpty)) {
			lines = append(lines, " "+l)
		}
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
		m.input.Placeholder = "输入消息或 / 唤起命令菜单（Ctrl+K 全局检索）"
	} else {
		m.input.Placeholder = "Message or / for commands (Ctrl+K palette)"
	}
	m.paletteInput.Placeholder = T(m.locale, keyPalettePlaceholder)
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
		row := rows[clampIndex(m.selected, len(rows))]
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
		ids := m.filteredConversationIDs()
		if len(ids) == 0 {
			return "", false
		}
		return ids[clampIndex(m.selected, len(ids))], true
	default:
		return "", false
	}
}

func (m AppModel) selectedFriendUserID() (string, bool) {
	rows := m.buildContactRows()
	if len(rows) == 0 || m.selected < 0 || m.selected >= len(rows) {
		return "", false
	}
	if rows[m.selected].kind == contactRowFriend && rows[m.selected].id != "" {
		return rows[m.selected].id, true
	}
	return "", false
}

func (m AppModel) selectedContactSecondaryCommand() string {
	rows := m.buildContactRows()
	if len(rows) == 0 || m.selected < 0 || m.selected >= len(rows) {
		return ""
	}
	r := rows[m.selected]
	if r.id == "" {
		return ""
	}
	switch r.kind {
	case contactRowIncomingReq:
		return "/reject " + r.id
	case contactRowOutgoingReq:
		return "/cancel " + r.id
	case contactRowBlocked:
		return "/unblock " + r.id
	default:
		return ""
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
	ids := m.filteredConversationIDs()
	total := len(ids)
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
		return len(m.filteredConversationIDs())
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

func clampIndex(idx, n int) int {
	if n <= 0 || idx < 0 {
		return 0
	}
	if idx >= n {
		return n - 1
	}
	return idx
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

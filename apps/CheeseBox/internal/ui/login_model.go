package ui

import (
	"strings"

	"github.com/charmbracelet/bubbles/textinput"
	tea "github.com/charmbracelet/bubbletea"
	"github.com/charmbracelet/lipgloss"

	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
)

// LoginMode 区分直连 IM Token 登录与 S2S Quick Dev 联调登录。
type LoginMode int

const (
	LoginModeToken LoginMode = iota
	LoginModeQuickDev
)

// LoginModel 管理 CheeseBox 登录卡片与内置连接配置面板。
type LoginModel struct {
	inputs        []textinput.Model
	focus         int
	mode          LoginMode
	settingsOpen  bool
	settingInputs []textinput.Model
	settingFocus  int
	cfg           config.RuntimeConfig
	errMsg        string
	errMeta       *domain.ErrorMeta
	theme         ThemeName
	locale        LocaleName
}

func NewLoginModel() LoginModel {
	inputs := make([]textinput.Model, 2)
	for i := range inputs {
		input := textinput.New()
		input.Prompt = "❯ "
		input.Width = 48
		if i == 0 {
			input.Focus()
		}
		inputs[i] = input
	}

	settingInputs := make([]textinput.Model, 4)
	for i := range settingInputs {
		input := textinput.New()
		input.Prompt = "❯ "
		input.Width = 48
		if i == 3 {
			input.EchoMode = textinput.EchoPassword
			input.EchoCharacter = '•'
		}
		settingInputs[i] = input
	}

	model := LoginModel{
		inputs:        inputs,
		mode:          LoginModeQuickDev,
		settingInputs: settingInputs,
		theme:         defaultTheme().Name,
		locale:        defaultLocale(),
	}
	model.applyText()
	model.syncSettingInputs()
	return model
}

func (m LoginModel) Init() tea.Cmd {
	return textinput.Blink
}

func (m LoginModel) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.KeyMsg:
		switch msg.Type {
		case tea.KeyCtrlC:
			return m, tea.Quit
		case tea.KeyCtrlT:
			m.theme = nextTheme(m.theme)
			return m, nil
		case tea.KeyCtrlL:
			m.locale = nextLocale(m.locale)
			m.applyText()
			return m, nil
		case tea.KeyF3, tea.KeyCtrlO:
			m.ToggleSettings()
			return m, nil
		}

		if m.settingsOpen {
			return m.updateSettings(msg)
		}

		switch msg.Type {
		case tea.KeyF2, tea.KeyCtrlE:
			m.ToggleMode()
			return m, nil
		}

		switch msg.String() {
		case "tab", "shift+tab":
			delta := 1
			if msg.String() == "shift+tab" {
				delta = -1
			}
			m.inputs[m.focus].Blur()
			m.focus = (m.focus + delta + len(m.inputs)) % len(m.inputs)
			m.inputs[m.focus].Focus()
			return m, nil
		case "enter":
			m.errMsg = ""
			m.errMeta = nil
			return m, func() tea.Msg { return LoginSubmittedMsg{} }
		}
	}

	if m.settingsOpen {
		cmds := make([]tea.Cmd, len(m.settingInputs))
		for i := range m.settingInputs {
			m.settingInputs[i], cmds[i] = m.settingInputs[i].Update(msg)
		}
		return m, tea.Batch(cmds...)
	}

	cmds := make([]tea.Cmd, len(m.inputs))
	for i := range m.inputs {
		m.inputs[i], cmds[i] = m.inputs[i].Update(msg)
	}
	return m, tea.Batch(cmds...)
}

func (m LoginModel) updateSettings(msg tea.KeyMsg) (tea.Model, tea.Cmd) {
	switch msg.String() {
	case "esc":
		m.closeSettings(false)
		return m, nil
	case "tab", "down":
		m.settingInputs[m.settingFocus].Blur()
		m.settingFocus = (m.settingFocus + 1) % len(m.settingInputs)
		m.settingInputs[m.settingFocus].Focus()
		return m, nil
	case "shift+tab", "up":
		m.settingInputs[m.settingFocus].Blur()
		m.settingFocus = (m.settingFocus - 1 + len(m.settingInputs)) % len(m.settingInputs)
		m.settingInputs[m.settingFocus].Focus()
		return m, nil
	case "enter":
		updated := m.applySettingInputs()
		m.closeSettings(true)
		return m, func() tea.Msg { return LoginConfigUpdatedMsg{Config: updated} }
	}
	cmds := make([]tea.Cmd, len(m.settingInputs))
	for i := range m.settingInputs {
		m.settingInputs[i], cmds[i] = m.settingInputs[i].Update(msg)
	}
	return m, tea.Batch(cmds...)
}

func (m LoginModel) View() string {
	theme := themeByName(m.theme)
	cardW := 64
	innerW := cardW - 6

	brandLeft := lipgloss.JoinHorizontal(
		lipgloss.Center,
		theme.accentTextStyle().Render("◆ "),
		theme.titleStyle().Render(T(m.locale, keyLoginTitle)),
	)
	metaRight := theme.badgeStyle().Render(string(m.theme)) + " " + theme.badgeStyle().Render(string(m.locale))
	gap := max(1, innerW-lipgloss.Width(brandLeft)-lipgloss.Width(metaRight))
	header := brandLeft + strings.Repeat(" ", gap) + metaRight

	devPill := theme.modePillStyle(!m.settingsOpen && m.mode == LoginModeQuickDev).Render(T(m.locale, keyLoginModeQuickDev))
	tokenPill := theme.modePillStyle(!m.settingsOpen && m.mode == LoginModeToken).Render(T(m.locale, keyLoginModeToken))
	settingsPill := theme.modePillStyle(m.settingsOpen).Render("⚙ " + T(m.locale, keyLoginSettings))
	leftModes := lipgloss.JoinHorizontal(lipgloss.Top, devPill, " ", tokenPill)
	modeGap := max(1, innerW-lipgloss.Width(leftModes)-lipgloss.Width(settingsPill))
	modeRow := leftModes + strings.Repeat(" ", modeGap) + settingsPill

	lines := []string{
		header,
		theme.dividerStyle().Render(strings.Repeat("─", innerW)),
		modeRow,
		"",
	}

	if m.settingsOpen {
		labels := m.settingLabels()
		lines = append(lines, theme.sectionTitleStyle().Render(T(m.locale, keyLoginSettingsTitle)), "")
		for i := range m.settingInputs {
			lines = append(lines,
				theme.hintStyle().Render(labels[i]),
				theme.inputBoxStyle(m.settingFocus == i).Width(innerW).Render(m.settingInputs[i].View()),
			)
		}
		lines = append(lines,
			"",
			theme.dividerStyle().Render(strings.Repeat("─", innerW)),
			theme.subtleStyle().Render(truncateRunes(T(m.locale, keyLoginSettingsHint), innerW)),
		)
		return theme.cardStyle().Width(cardW).Render(strings.Join(lines, "\n"))
	}

	label0, label1 := m.fieldLabels()
	field0 := theme.inputBoxStyle(m.focus == 0).Width(innerW).Render(m.inputs[0].View())
	field1 := theme.inputBoxStyle(m.focus == 1).Width(innerW).Render(m.inputs[1].View())

	lines = append(lines,
		theme.sectionTitleStyle().Render(label0),
		field0,
		"",
		theme.sectionTitleStyle().Render(label1),
		field1,
	)

	displayErr := m.errMsg
	if m.errMeta != nil {
		displayErr = FormatErrorDisplay(m.locale, *m.errMeta)
	}
	if displayErr != "" {
		lines = append(lines, "", theme.errorStyle().Render("× "+displayErr))
	}

	lines = append(lines,
		"",
		theme.dividerStyle().Render(strings.Repeat("─", innerW)),
		theme.subtleStyle().Render(truncateRunes(T(m.locale, keyLoginHint), innerW)),
	)

	return theme.cardStyle().Width(cardW).Render(strings.Join(lines, "\n"))
}

func (m LoginModel) Values() []string {
	values := make([]string, len(m.inputs))
	for i := range m.inputs {
		values[i] = strings.TrimSpace(m.inputs[i].Value())
	}
	return values
}

func (m LoginModel) Mode() LoginMode {
	return m.mode
}

func (m LoginModel) SettingsOpen() bool {
	return m.settingsOpen
}

func (m LoginModel) Config() config.RuntimeConfig {
	return m.cfg
}

func (m *LoginModel) ToggleMode() {
	if m.mode == LoginModeToken {
		m.mode = LoginModeQuickDev
	} else {
		m.mode = LoginModeToken
	}
	m.errMsg = ""
	m.errMeta = nil
	m.applyText()
}

func (m *LoginModel) ToggleSettings() {
	if m.settingsOpen {
		m.closeSettings(false)
		return
	}
	m.openSettings()
}

func (m *LoginModel) openSettings() {
	m.settingsOpen = true
	m.errMsg = ""
	m.errMeta = nil
	m.inputs[m.focus].Blur()
	m.syncSettingInputs()
	m.settingFocus = 0
	for i := range m.settingInputs {
		if i == 0 {
			m.settingInputs[i].Focus()
		} else {
			m.settingInputs[i].Blur()
		}
	}
}

func (m *LoginModel) closeSettings(keepSaved bool) {
	m.settingsOpen = false
	for i := range m.settingInputs {
		m.settingInputs[i].Blur()
	}
	if !keepSaved {
		m.syncSettingInputs()
	}
	m.inputs[m.focus].Focus()
}

func (m *LoginModel) SetMode(mode LoginMode) {
	m.mode = mode
	m.applyText()
}

func (m *LoginModel) SetConfig(cfg config.RuntimeConfig) {
	m.cfg = cfg
	m.syncSettingInputs()
}

func (m *LoginModel) SetError(msg string) {
	m.errMsg = strings.TrimSpace(msg)
	m.errMeta = nil
}

func (m *LoginModel) SetErrorMeta(meta domain.ErrorMeta) {
	copied := meta
	m.errMeta = &copied
	m.errMsg = FormatErrorDisplay(m.locale, copied)
}

func (m LoginModel) Focus() int {
	return m.focus
}

func (m *LoginModel) SetTheme(name ThemeName) {
	m.theme = name
}

func (m *LoginModel) SetLocale(name LocaleName) {
	m.locale = name
	m.applyText()
}

func (m LoginModel) fieldLabels() (string, string) {
	if m.mode == LoginModeQuickDev {
		if m.locale == LocaleZhCN {
			return "用户 ID / 手机号", "昵称（可选）"
		}
		return "USER ID / PHONE", "NICKNAME (OPTIONAL)"
	}
	if m.locale == LocaleZhCN {
		return "用户 ID（本地直签时填写）", "IM Token"
	}
	return "USER ID (LOCAL DEV SIGNING)", "IM TOKEN"
}

func (m LoginModel) settingLabels() []string {
	if m.locale == LocaleZhCN {
		return []string{
			"HTTP API 地址",
			"TCP 网关地址",
			"设备 ID",
			"S2S Secret（Quick Dev / 群管理）",
		}
	}
	return []string{
		"HTTP API BASE URL",
		"TCP GATEWAY ADDR",
		"DEVICE ID",
		"S2S SECRET (QUICK DEV / GROUPS)",
	}
}

func (m *LoginModel) syncSettingInputs() {
	if len(m.settingInputs) < 4 {
		return
	}
	m.settingInputs[0].SetValue(firstNonEmpty(strings.TrimSpace(m.cfg.APIBaseURL), config.DefaultAPIBaseURL))
	m.settingInputs[1].SetValue(firstNonEmpty(strings.TrimSpace(m.cfg.TCPAddr), config.DefaultTCPAddr))
	m.settingInputs[2].SetValue(firstNonEmpty(strings.TrimSpace(m.cfg.DeviceID), config.DefaultDeviceID))
	m.settingInputs[3].SetValue(strings.TrimSpace(m.cfg.ServerAPISecret))
}

func (m *LoginModel) applySettingInputs() config.RuntimeConfig {
	updated := m.cfg
	updated.APIBaseURL = firstNonEmpty(strings.TrimSpace(m.settingInputs[0].Value()), config.DefaultAPIBaseURL)
	updated.TCPAddr = firstNonEmpty(strings.TrimSpace(m.settingInputs[1].Value()), config.DefaultTCPAddr)
	updated.DeviceID = firstNonEmpty(strings.TrimSpace(m.settingInputs[2].Value()), config.DefaultDeviceID)
	updated.ServerAPISecret = strings.TrimSpace(m.settingInputs[3].Value())
	if updated.Platform == "" {
		updated.Platform = config.DefaultPlatform
	}
	m.cfg = updated
	return updated
}

func (m *LoginModel) applyText() {
	if len(m.inputs) < 2 {
		return
	}
	if m.mode == LoginModeQuickDev {
		m.inputs[0].Placeholder = T(m.locale, keyLoginDevUser)
		m.inputs[1].Placeholder = T(m.locale, keyLoginDevNick)
		m.inputs[1].EchoMode = textinput.EchoNormal
	} else {
		m.inputs[0].Placeholder = T(m.locale, keyLoginUserID)
		m.inputs[1].Placeholder = T(m.locale, keyLoginToken)
		m.inputs[1].EchoMode = textinput.EchoPassword
		m.inputs[1].EchoCharacter = '•'
	}
	if len(m.settingInputs) >= 4 {
		m.settingInputs[0].Placeholder = config.DefaultAPIBaseURL
		m.settingInputs[1].Placeholder = config.DefaultTCPAddr
		m.settingInputs[2].Placeholder = config.DefaultDeviceID
		m.settingInputs[3].Placeholder = "CHEESEIM_SERVER_API_SECRET"
	}
}

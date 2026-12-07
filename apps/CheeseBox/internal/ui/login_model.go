package ui

import (
	"fmt"
	"strings"

	"github.com/charmbracelet/bubbles/textinput"
	tea "github.com/charmbracelet/bubbletea"
	"github.com/charmbracelet/lipgloss"

	"github.com/cheeseim/cheesebox/internal/config"
)

// LoginMode 区分直连 IM Token 登录与 S2S Quick Dev 联调登录。
type LoginMode int

const (
	LoginModeToken LoginMode = iota
	LoginModeQuickDev
)

type LoginModel struct {
	inputs []textinput.Model
	focus  int
	mode   LoginMode
	cfg    config.RuntimeConfig
	errMsg string
	theme  ThemeName
	locale LocaleName
}

func NewLoginModel() LoginModel {
	inputs := make([]textinput.Model, 2)
	for i := range inputs {
		input := textinput.New()
		input.Prompt = "› "
		input.Width = 46
		if i == 0 {
			input.Focus()
		}
		inputs[i] = input
	}
	model := LoginModel{
		inputs: inputs,
		mode:   LoginModeToken,
		theme:  defaultTheme().Name,
		locale: defaultLocale(),
	}
	model.applyText()
	return model
}

func (m LoginModel) Init() tea.Cmd {
	return textinput.Blink
}

func (m LoginModel) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.KeyMsg:
		switch msg.Type {
		case tea.KeyF2, tea.KeyCtrlE:
			m.ToggleMode()
			return m, nil
		case tea.KeyCtrlT:
			m.theme = nextTheme(m.theme)
			return m, nil
		case tea.KeyCtrlL:
			m.locale = nextLocale(m.locale)
			m.applyText()
			return m, nil
		case tea.KeyCtrlC:
			return m, tea.Quit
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
			return m, func() tea.Msg { return LoginSubmittedMsg{} }
		}
	}
	cmds := make([]tea.Cmd, len(m.inputs))
	for i := range m.inputs {
		m.inputs[i], cmds[i] = m.inputs[i].Update(msg)
	}
	return m, tea.Batch(cmds...)
}

func (m LoginModel) View() string {
	theme := themeByName(m.theme)
	cardW := 58

	header := lipgloss.JoinHorizontal(
		lipgloss.Center,
		theme.titleStyle().Render(T(m.locale, keyLoginTitle)),
		"  ",
		theme.hintStyle().Render(T(m.locale, keyLoginSubtitle)),
	)

	tokenPill := theme.modePillStyle(m.mode == LoginModeToken).Render(T(m.locale, keyLoginModeToken))
	devPill := theme.modePillStyle(m.mode == LoginModeQuickDev).Render(T(m.locale, keyLoginModeQuickDev))
	modeRow := lipgloss.JoinHorizontal(lipgloss.Top, tokenPill, " ", devPill)

	label0, label1 := m.fieldLabels()
	lines := []string{
		header,
		theme.dividerStyle().Render(strings.Repeat("─", cardW-6)),
		modeRow,
		"",
		theme.sectionTitleStyle().Render(label0),
		m.inputs[0].View(),
		"",
		theme.sectionTitleStyle().Render(label1),
		m.inputs[1].View(),
	}

	if m.errMsg != "" {
		lines = append(lines, "", theme.errorStyle().Render("× "+m.errMsg))
	}

	lines = append(lines,
		"",
		theme.dividerStyle().Render(strings.Repeat("─", cardW-6)),
		theme.hintStyle().Render(m.endpointSummary()),
		theme.subtleStyle().Render(T(m.locale, keyLoginHint)),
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

func (m *LoginModel) ToggleMode() {
	if m.mode == LoginModeToken {
		m.mode = LoginModeQuickDev
	} else {
		m.mode = LoginModeToken
	}
	m.errMsg = ""
	m.applyText()
}

func (m *LoginModel) SetMode(mode LoginMode) {
	m.mode = mode
	m.applyText()
}

func (m *LoginModel) SetConfig(cfg config.RuntimeConfig) {
	m.cfg = cfg
}

func (m *LoginModel) SetError(msg string) {
	m.errMsg = strings.TrimSpace(msg)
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

func (m LoginModel) endpointSummary() string {
	api := m.cfg.APIBaseURL
	if api == "" {
		api = "http://127.0.0.1:18079"
	}
	tcp := m.cfg.TCPAddr
	if tcp == "" {
		tcp = "127.0.0.1:5148"
	}
	dev := m.cfg.DeviceID
	if dev == "" {
		dev = "cheesebox-dev"
	}
	var flags []string
	if strings.TrimSpace(m.cfg.TokenSecret) != "" {
		flags = append(flags, "local-sign")
	}
	if strings.TrimSpace(m.cfg.ServerAPISecret) != "" {
		flags = append(flags, "s2s")
	}
	summary := fmt.Sprintf("API %s · TCP %s · %s", api, tcp, dev)
	if len(flags) > 0 {
		summary += " · [" + strings.Join(flags, ",") + "]"
	}
	return summary
}

func (m *LoginModel) applyText() {
	if len(m.inputs) < 2 {
		return
	}
	if m.mode == LoginModeQuickDev {
		m.inputs[0].Placeholder = T(m.locale, keyLoginDevUser)
		m.inputs[1].Placeholder = T(m.locale, keyLoginDevNick)
		m.inputs[1].EchoMode = textinput.EchoNormal
		return
	}
	m.inputs[0].Placeholder = T(m.locale, keyLoginUserID)
	m.inputs[1].Placeholder = T(m.locale, keyLoginToken)
	m.inputs[1].EchoMode = textinput.EchoPassword
	m.inputs[1].EchoCharacter = '•'
}

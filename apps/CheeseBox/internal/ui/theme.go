package ui

import (
	"github.com/charmbracelet/lipgloss"

	"github.com/cheeseim/cheesebox/internal/domain"
)

// ThemeName 表示 CheeseBox 终端配色方案标识。
type ThemeName string

const (
	ThemeSlate ThemeName = "slate"
	ThemePaper ThemeName = "paper"
	ThemeMono  ThemeName = "mono"

	// ThemeClassic 保留为 ThemeSlate 的兼容别名。
	ThemeClassic ThemeName = ThemeSlate
)

// Theme 封装与 CheeseWeb / CheeseDesk 同源的语义配色（Obsidian Optics / Warm Alabaster / Mono）
// 与 Claude/Codex 风格的细线排版原语。
type Theme struct {
	Name          ThemeName
	ink           lipgloss.Color
	muted         lipgloss.Color
	subtle        lipgloss.Color
	border        lipgloss.Color
	borderFocus   lipgloss.Color
	barBg         lipgloss.Color
	surfaceBg     lipgloss.Color
	accent        lipgloss.Color
	accentSoftBg  lipgloss.Color
	accentFg      lipgloss.Color
	selectBg      lipgloss.Color
	selectFg      lipgloss.Color
	selfInk       lipgloss.Color
	peerInk       lipgloss.Color
	onlineColor   lipgloss.Color
	syncColor     lipgloss.Color
	offlineColor  lipgloss.Color
	readColor     lipgloss.Color
	badgeBg       lipgloss.Color
	badgeFg       lipgloss.Color
	debugSendFg   lipgloss.Color
	debugRecvFg   lipgloss.Color
	debugErrFg    lipgloss.Color
	reverseSelect bool
}

func defaultTheme() Theme {
	return themeByName(ThemeSlate)
}

func themeByName(name ThemeName) Theme {
	switch name {
	case ThemePaper:
		// Warm Alabaster（对齐 @cheeseim/ui Light）
		return Theme{
			Name:         ThemePaper,
			ink:          lipgloss.Color("#111827"),
			muted:        lipgloss.Color("#4b5563"),
			subtle:       lipgloss.Color("#64748b"),
			border:       lipgloss.Color("#d1d5db"),
			borderFocus:  lipgloss.Color("#1d4ed8"),
			barBg:        lipgloss.Color("#eceff3"),
			surfaceBg:    lipgloss.Color("#f5f6f8"),
			accent:       lipgloss.Color("#1d4ed8"),
			accentSoftBg: lipgloss.Color("#dbeafe"),
			accentFg:     lipgloss.Color("#ffffff"),
			selectBg:     lipgloss.Color("#e5edff"),
			selectFg:     lipgloss.Color("#111827"),
			selfInk:      lipgloss.Color("#1d4ed8"),
			peerInk:      lipgloss.Color("#111827"),
			onlineColor:  lipgloss.Color("#15803d"),
			syncColor:    lipgloss.Color("#b45309"),
			offlineColor: lipgloss.Color("#b91c1c"),
			readColor:    lipgloss.Color("#15803d"),
			badgeBg:      lipgloss.Color("#e5e7eb"),
			badgeFg:      lipgloss.Color("#374151"),
			debugSendFg:  lipgloss.Color("#15803d"),
			debugRecvFg:  lipgloss.Color("#1d4ed8"),
			debugErrFg:   lipgloss.Color("#b91c1c"),
		}
	case ThemeMono:
		return Theme{
			Name:          ThemeMono,
			ink:           lipgloss.Color("255"),
			muted:         lipgloss.Color("246"),
			subtle:        lipgloss.Color("240"),
			border:        lipgloss.Color("239"),
			borderFocus:   lipgloss.Color("255"),
			barBg:         lipgloss.Color("235"),
			surfaceBg:     lipgloss.Color("236"),
			accent:        lipgloss.Color("255"),
			accentSoftBg:  lipgloss.Color("238"),
			accentFg:      lipgloss.Color("16"),
			selectBg:      lipgloss.Color("255"),
			selectFg:      lipgloss.Color("16"),
			selfInk:       lipgloss.Color("255"),
			peerInk:       lipgloss.Color("250"),
			onlineColor:   lipgloss.Color("255"),
			syncColor:     lipgloss.Color("250"),
			offlineColor:  lipgloss.Color("244"),
			readColor:     lipgloss.Color("255"),
			badgeBg:       lipgloss.Color("238"),
			badgeFg:       lipgloss.Color("252"),
			debugSendFg:   lipgloss.Color("255"),
			debugRecvFg:   lipgloss.Color("250"),
			debugErrFg:    lipgloss.Color("255"),
			reverseSelect: true,
		}
	default:
		// Obsidian Optics（对齐 @cheeseim/ui Dark）
		return Theme{
			Name:         ThemeSlate,
			ink:          lipgloss.Color("#f7f8f8"),
			muted:        lipgloss.Color("#9aa3b2"),
			subtle:       lipgloss.Color("#647084"),
			border:       lipgloss.Color("#262b38"),
			borderFocus:  lipgloss.Color("#5b93ff"),
			barBg:        lipgloss.Color("#0d0f16"),
			surfaceBg:    lipgloss.Color("#161a24"),
			accent:       lipgloss.Color("#5b93ff"),
			accentSoftBg: lipgloss.Color("#18243d"),
			accentFg:     lipgloss.Color("#ffffff"),
			selectBg:     lipgloss.Color("#1c2233"),
			selectFg:     lipgloss.Color("#f7f8f8"),
			selfInk:      lipgloss.Color("#7aa8ff"),
			peerInk:      lipgloss.Color("#e2e8f0"),
			onlineColor:  lipgloss.Color("#34d399"),
			syncColor:    lipgloss.Color("#fbbf24"),
			offlineColor: lipgloss.Color("#f87171"),
			readColor:    lipgloss.Color("#34d399"),
			badgeBg:      lipgloss.Color("#1d2332"),
			badgeFg:      lipgloss.Color("#b8c1d1"),
			debugSendFg:  lipgloss.Color("#34d399"),
			debugRecvFg:  lipgloss.Color("#5b93ff"),
			debugErrFg:   lipgloss.Color("#f87171"),
		}
	}
}

func nextTheme(name ThemeName) ThemeName {
	switch name {
	case ThemeSlate:
		return ThemePaper
	case ThemePaper:
		return ThemeMono
	default:
		return ThemeSlate
	}
}

func (t Theme) titleStyle() lipgloss.Style {
	return lipgloss.NewStyle().Bold(true).Foreground(t.ink)
}

func (t Theme) accentTextStyle() lipgloss.Style {
	return lipgloss.NewStyle().Bold(true).Foreground(t.accent)
}

func (t Theme) brandStyle() lipgloss.Style {
	return lipgloss.NewStyle().Bold(true).Foreground(t.ink).Background(t.barBg).Padding(0, 1)
}

func (t Theme) barTextStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted).Background(t.barBg)
}

func (t Theme) barStrongStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.ink).Background(t.barBg).Bold(true)
}

func (t Theme) paneStyle(focused bool) lipgloss.Style {
	borderColor := t.border
	if focused {
		borderColor = t.borderFocus
	}
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(borderColor).
		Padding(0, 1)
}

func (t Theme) cardStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(t.borderFocus).
		Padding(1, 2)
}

func (t Theme) inputBoxStyle(focused bool) lipgloss.Style {
	borderColor := t.border
	if focused {
		borderColor = t.borderFocus
	}
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(borderColor).
		Padding(0, 1)
}

// composerBoxStyle 渲染 Claude/Codex 风格的底部圆角输入框容器。
func (t Theme) composerBoxStyle(focused bool) lipgloss.Style {
	borderColor := t.border
	if focused {
		borderColor = t.borderFocus
	}
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(borderColor).
		Padding(0, 1)
}

// popupBoxStyle 渲染悬浮在输入框上方的 `/` 斜杠命令补全浮层。
func (t Theme) popupBoxStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(t.border).
		Padding(0, 1)
}

// modalBoxStyle 渲染居中命令面板（Ctrl+K）与帮助卡片。
func (t Theme) modalBoxStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Border(lipgloss.RoundedBorder()).
		BorderForeground(t.borderFocus).
		Padding(1, 2)
}

func (t Theme) statusPillStyle(status domain.ConnectionStatus) lipgloss.Style {
	color := t.offlineColor
	switch status {
	case domain.ConnectionStatusConnected:
		color = t.onlineColor
	case domain.ConnectionStatusConnecting, domain.ConnectionStatusSyncing:
		color = t.syncColor
	}
	return lipgloss.NewStyle().Foreground(color).Background(t.barBg).Bold(true)
}

func (t Theme) tabStyle(active bool) lipgloss.Style {
	if active {
		return lipgloss.NewStyle().
			Foreground(t.accentFg).
			Background(t.accent).
			Bold(true).
			Padding(0, 1)
	}
	return lipgloss.NewStyle().
		Foreground(t.muted).
		Background(t.barBg).
		Padding(0, 1)
}

func (t Theme) modePillStyle(active bool) lipgloss.Style {
	if active {
		return lipgloss.NewStyle().
			Foreground(t.accentFg).
			Background(t.accent).
			Bold(true).
			Padding(0, 1)
	}
	return lipgloss.NewStyle().
		Foreground(t.muted).
		Padding(0, 1)
}

func (t Theme) filterPillStyle(active bool) lipgloss.Style {
	if active {
		return lipgloss.NewStyle().
			Foreground(t.accentFg).
			Background(t.accent).
			Bold(true).
			Padding(0, 1)
	}
	return lipgloss.NewStyle().
		Foreground(t.muted).
		Padding(0, 1)
}

func (t Theme) listItemStyle(selected, focused bool) lipgloss.Style {
	if !selected {
		return lipgloss.NewStyle().Foreground(t.ink)
	}
	if focused {
		style := lipgloss.NewStyle().Foreground(t.selectFg).Background(t.selectBg).Bold(true)
		if t.reverseSelect {
			style = style.Reverse(false)
		}
		return style
	}
	return lipgloss.NewStyle().Foreground(t.ink).Bold(true)
}

func (t Theme) popupRowStyle(selected bool) lipgloss.Style {
	if selected {
		return lipgloss.NewStyle().Foreground(t.selectFg).Background(t.selectBg).Bold(true)
	}
	return lipgloss.NewStyle().Foreground(t.ink)
}

func (t Theme) unreadBadgeStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Foreground(t.accentFg).
		Background(t.accent).
		Bold(true).
		Padding(0, 1)
}

func (t Theme) badgeStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Foreground(t.badgeFg).
		Background(t.badgeBg).
		Padding(0, 1)
}

func (t Theme) softTagStyle() lipgloss.Style {
	return lipgloss.NewStyle().
		Foreground(t.accent).
		Background(t.accentSoftBg).
		Bold(true).
		Padding(0, 1)
}

func (t Theme) sectionTitleStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted).Bold(true)
}

func (t Theme) hintStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted)
}

func (t Theme) subtleStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.subtle)
}

func (t Theme) dividerStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.border)
}

func (t Theme) focusDividerStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.borderFocus)
}

func (t Theme) chatMetaStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted)
}

func (t Theme) senderSelfStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.selfInk).Bold(true)
}

func (t Theme) senderPeerStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.peerInk).Bold(true)
}

func (t Theme) chatContentSelf() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.ink)
}

func (t Theme) chatContentOther() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.ink)
}

func (t Theme) revokedStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted).Italic(true)
}

func (t Theme) readCheckStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.readColor).Bold(true)
}

func (t Theme) chatEmptyStateStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted)
}

func (t Theme) errorStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.offlineColor).Bold(true)
}

func (t Theme) successStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.onlineColor).Bold(true)
}

func (t Theme) warningStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.syncColor).Bold(true)
}

func (t Theme) keyCapStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.ink).Bold(true)
}

func (t Theme) debugHeaderStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted).Bold(true)
}

func (t Theme) debugInfoStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.muted)
}

func (t Theme) debugSendStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.debugSendFg)
}

func (t Theme) debugRecvStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.debugRecvFg)
}

func (t Theme) debugErrorStyle() lipgloss.Style {
	return lipgloss.NewStyle().Foreground(t.debugErrFg)
}

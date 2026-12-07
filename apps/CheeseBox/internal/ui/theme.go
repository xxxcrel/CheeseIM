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

// Theme 封装克制、高对比度的终端配色与组件样式。
type Theme struct {
	Name          ThemeName
	ink           lipgloss.Color
	muted         lipgloss.Color
	subtle        lipgloss.Color
	border        lipgloss.Color
	borderFocus   lipgloss.Color
	barBg         lipgloss.Color
	accent        lipgloss.Color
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
		return Theme{
			Name:         ThemePaper,
			ink:          lipgloss.Color("235"),
			muted:        lipgloss.Color("244"),
			subtle:       lipgloss.Color("248"),
			border:       lipgloss.Color("250"),
			borderFocus:  lipgloss.Color("25"),
			barBg:        lipgloss.Color("254"),
			accent:       lipgloss.Color("25"),
			accentFg:     lipgloss.Color("255"),
			selectBg:     lipgloss.Color("153"),
			selectFg:     lipgloss.Color("233"),
			selfInk:      lipgloss.Color("24"),
			peerInk:      lipgloss.Color("235"),
			onlineColor:  lipgloss.Color("28"),
			syncColor:    lipgloss.Color("130"),
			offlineColor: lipgloss.Color("160"),
			readColor:    lipgloss.Color("25"),
			badgeBg:      lipgloss.Color("252"),
			badgeFg:      lipgloss.Color("238"),
			debugSendFg:  lipgloss.Color("28"),
			debugRecvFg:  lipgloss.Color("25"),
			debugErrFg:   lipgloss.Color("160"),
		}
	case ThemeMono:
		return Theme{
			Name:          ThemeMono,
			ink:           lipgloss.Color("255"),
			muted:         lipgloss.Color("245"),
			subtle:        lipgloss.Color("240"),
			border:        lipgloss.Color("240"),
			borderFocus:   lipgloss.Color("255"),
			barBg:         lipgloss.Color("235"),
			accent:        lipgloss.Color("255"),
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
		return Theme{
			Name:         ThemeSlate,
			ink:          lipgloss.Color("252"),
			muted:        lipgloss.Color("243"),
			subtle:       lipgloss.Color("239"),
			border:       lipgloss.Color("238"),
			borderFocus:  lipgloss.Color("68"),
			barBg:        lipgloss.Color("235"),
			accent:       lipgloss.Color("68"),
			accentFg:     lipgloss.Color("15"),
			selectBg:     lipgloss.Color("237"),
			selectFg:     lipgloss.Color("255"),
			selfInk:      lipgloss.Color("153"),
			peerInk:      lipgloss.Color("252"),
			onlineColor:  lipgloss.Color("108"),
			syncColor:    lipgloss.Color("179"),
			offlineColor: lipgloss.Color("174"),
			readColor:    lipgloss.Color("75"),
			badgeBg:      lipgloss.Color("237"),
			badgeFg:      lipgloss.Color("249"),
			debugSendFg:  lipgloss.Color("108"),
			debugRecvFg:  lipgloss.Color("110"),
			debugErrFg:   lipgloss.Color("174"),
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

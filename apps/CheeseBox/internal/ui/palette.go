package ui

import (
	"fmt"
	"strings"

	"github.com/charmbracelet/lipgloss"

	"github.com/cheeseim/cheesebox/internal/store"
)

type paletteItemKind int

const (
	paletteKindConversation paletteItemKind = iota
	paletteKindFriend
	paletteKindGroup
	paletteKindMessage
	paletteKindAction
)

type paletteItem struct {
	kind           paletteItemKind
	title          string
	subtitle       string
	tag            string
	conversationID string
	actionID       string
}

const paletteMaxVisible = 10

// buildPaletteItems 聚合会话、联系人、本地消息与全局快捷操作，并按查询关键词实时过滤。
func buildPaletteItems(appStore *store.AppStore, query string, locale LocaleName) []paletteItem {
	q := strings.ToLower(strings.TrimSpace(query))
	var out []paletteItem

	tagChat, tagFriend, tagGroup, tagMsg, tagAction := "CHAT", "FRIEND", "GROUP", "MSG", "ACTION"
	if locale == LocaleZhCN {
		tagChat, tagFriend, tagGroup, tagMsg, tagAction = "会话", "好友", "群聊", "消息", "操作"
	}

	// 1. 会话
	for _, convID := range appStore.ConversationOrder {
		conv := appStore.Conversations[convID]
		title := displayConversationTitle(appStore, convID)
		sub := resolveConversationPreview(conv, locale, appStore.CurrentUserID)
		if sub == "" {
			sub = convID
		}
		hay := strings.ToLower(title + " " + convID + " " + sub)
		if q == "" || strings.Contains(hay, q) {
			out = append(out, paletteItem{
				kind:           paletteKindConversation,
				title:          title,
				subtitle:       sub,
				tag:            tagChat,
				conversationID: convID,
			})
		}
	}

	// 2. 好友与群聊（避免与已有会话重复展示，搜索词非空时全量匹配）
	seenConv := make(map[string]struct{}, len(appStore.Conversations))
	for id := range appStore.Conversations {
		seenConv[id] = struct{}{}
	}
	for _, f := range appStore.Friends {
		convID := ""
		if appStore.CurrentUserID != "" {
			convID = buildDirectConversationID(appStore.CurrentUserID, f.UserID)
		}
		if q == "" {
			if _, ok := seenConv[convID]; ok {
				continue
			}
		}
		hay := strings.ToLower(f.DisplayName + " " + f.UserID)
		if q == "" || strings.Contains(hay, q) {
			out = append(out, paletteItem{
				kind:           paletteKindFriend,
				title:          firstNonEmpty(f.DisplayName, f.UserID),
				subtitle:       f.UserID,
				tag:            tagFriend,
				conversationID: convID,
			})
		}
	}
	for _, g := range appStore.Groups {
		convID := "g:" + g.GroupID
		if q == "" {
			if _, ok := seenConv[convID]; ok {
				continue
			}
		}
		hay := strings.ToLower(g.GroupName + " " + g.GroupID)
		if q == "" || strings.Contains(hay, q) {
			out = append(out, paletteItem{
				kind:           paletteKindGroup,
				title:          firstNonEmpty(g.GroupName, g.GroupID),
				subtitle:       g.GroupID,
				tag:            tagGroup,
				conversationID: convID,
			})
		}
	}

	// 3. 本地缓存消息全文匹配（输入关键词时触发）
	if q != "" {
		msgHits := 0
		for _, convID := range appStore.ConversationOrder {
			convTitle := displayConversationTitle(appStore, convID)
			msgs := appStore.MessagesByConv[convID]
			for i := len(msgs) - 1; i >= 0; i-- {
				m := msgs[i]
				if m.Revoked || strings.TrimSpace(m.Content) == "" {
					continue
				}
				if strings.Contains(strings.ToLower(m.Content), q) {
					sender := firstNonEmpty(m.SenderLabel, m.SenderID)
					out = append(out, paletteItem{
						kind:           paletteKindMessage,
						title:          convTitle,
						subtitle:       fmt.Sprintf("%s: %s", sender, m.Content),
						tag:            tagMsg,
						conversationID: convID,
					})
					msgHits++
					if msgHits >= 12 {
						break
					}
				}
			}
			if msgHits >= 12 {
				break
			}
		}
	}

	// 4. 全局快捷操作
	type actionSpec struct {
		id     string
		zh     string
		en     string
		subZh  string
		subEn  string
		search string
	}
	actions := []actionSpec{
		{"toggle_inspector", "开关右侧会话详情抽屉", "Toggle conversation inspector", "Ctrl+O", "Ctrl+O", "inspector detail 详情 抽屉"},
		{"cycle_filter", "切换会话筛选（全部 / 未读 / 群聊）", "Cycle chat filter (All / Unread / Groups)", "f", "f", "filter unread group 筛选 未读 群聊"},
		{"cycle_theme", "切换配色主题（slate / paper / mono）", "Cycle theme (slate / paper / mono)", "Ctrl+T", "Ctrl+T", "theme dark light slate paper mono 主题"},
		{"cycle_locale", "切换界面语言（中文 / English）", "Toggle language (zh-CN / en-US)", "Ctrl+L", "Ctrl+L", "locale language 中文 english 语言"},
		{"toggle_logs", "开关右侧事件日志抽屉", "Toggle event log drawer", "Ctrl+D", "Ctrl+D", "debug log drawer 日志"},
		{"toggle_compact", "切换紧凑布局密度", "Toggle compact density", "Ctrl+F", "Ctrl+F", "compact density 紧凑"},
		{"reconnect", "重新连接 IM 网关并增量同步", "Reconnect to IM gateway", "R", "R", "reconnect sync 重连 同步"},
		{"open_help", "打开快捷键与斜杠命令速查", "Open keybindings & commands help", "?", "?", "help shortcut key 帮助 快捷键"},
		{"logout", "退出当前账号并返回登录页", "Sign out to login screen", "/logout", "/logout", "logout signout 退出 登出"},
	}
	for _, a := range actions {
		title, sub := a.en, a.subEn
		if locale == LocaleZhCN {
			title, sub = a.zh, a.subZh
		}
		hay := strings.ToLower(title + " " + a.en + " " + a.zh + " " + a.search)
		if q == "" || strings.Contains(hay, q) {
			out = append(out, paletteItem{
				kind:     paletteKindAction,
				title:    title,
				subtitle: sub,
				tag:      tagAction,
				actionID: a.id,
			})
		}
	}

	if len(out) > 32 {
		out = out[:32]
	}
	return out
}

// renderCommandPalette 渲染居中悬浮的 Ctrl+K 快速跳转与命令面板。
func renderCommandPalette(
	inputView string,
	items []paletteItem,
	selected int,
	locale LocaleName,
	theme Theme,
	totalW int,
	bodyH int,
) string {
	modalW := min(74, max(48, totalW-12))
	innerW := modalW - 6

	header := lipgloss.JoinHorizontal(
		lipgloss.Center,
		theme.accentTextStyle().Render("◆ "),
		theme.titleStyle().Render(T(locale, keyPaletteTitle)),
	)
	rule := theme.dividerStyle().Render(strings.Repeat("─", innerW))

	listMaxH := max(4, min(paletteMaxVisible, bodyH-10))
	var rows []string
	if len(items) == 0 {
		rows = append(rows, "", theme.chatEmptyStateStyle().Render("  "+T(locale, keyPaletteEmpty)), "")
	} else {
		if selected < 0 {
			selected = 0
		}
		if selected >= len(items) {
			selected = len(items) - 1
		}
		start := visibleOffset(selected, len(items), listMaxH)
		end := min(len(items), start+listMaxH)
		for i := start; i < end; i++ {
			it := items[i]
			isSel := i == selected
			marker := "  "
			if isSel {
				marker = "▎ "
			}
			tag := theme.badgeStyle().Render(it.tag)
			if it.kind == paletteKindAction {
				tag = theme.softTagStyle().Render(it.tag)
			}
			tagW := lipgloss.Width(tag)
			avail := max(12, innerW-tagW-4)
			titleBudget := min(24, max(10, avail*45/100))
			subBudget := max(6, avail-titleBudget-2)

			titleStr := truncateRunes(it.title, titleBudget)
			subStr := truncateRunes(it.subtitle, subBudget)

			if isSel {
				left := marker + titleStr
				if subStr != "" {
					left += "  " + subStr
				}
				gap := max(1, innerW-lipgloss.Width(left)-tagW)
				line := theme.popupRowStyle(true).Render(left+strings.Repeat(" ", gap)) + tag
				rows = append(rows, line)
			} else {
				left := marker + theme.listItemStyle(false, false).Render(titleStr)
				if subStr != "" {
					left += "  " + theme.subtleStyle().Render(subStr)
				}
				gap := max(1, innerW-lipgloss.Width(left)-tagW)
				rows = append(rows, left+strings.Repeat(" ", gap)+tag)
			}
		}
	}

	footerText := "↑↓ navigate · Enter open/run · Esc close"
	if locale == LocaleZhCN {
		footerText = "↑↓ 选择 · Enter 打开/执行 · Esc 关闭"
	}

	content := strings.Join([]string{
		header,
		"",
		theme.inputBoxStyle(true).Width(innerW).Render(inputView),
		rule,
		strings.Join(rows, "\n"),
		rule,
		theme.subtleStyle().Render(footerText),
	}, "\n")

	modal := theme.modalBoxStyle().Width(modalW).Render(content)
	return lipgloss.Place(totalW, bodyH, lipgloss.Center, lipgloss.Center, modal)
}

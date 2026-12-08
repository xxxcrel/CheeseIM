package ui

import (
	"fmt"
	"strings"

	"github.com/cheeseim/cheesebox/internal/domain"
)

const inspectorPanelWidth = 30

// renderInspectorPane 渲染右侧可折叠会话详情抽屉（对标 CheeseWeb / CheeseDesk ConversationInspector）。
func (m AppModel) renderInspectorPane(theme Theme, width, height int) string {
	innerW := max(20, width)
	title := theme.sectionTitleStyle().Render(strings.ToUpper(T(m.locale, keyInspectorTitle)))
	rule := theme.dividerStyle().Render(strings.Repeat("─", innerW))

	convID := m.store.ActiveConversation
	if convID == "" {
		return padLines([]string{title, rule, "", theme.chatEmptyStateStyle().Render(T(m.locale, keyToastNoConversation))}, height)
	}

	conv, ok := m.store.Conversations[convID]
	convTitle := displayConversationTitle(m.store, convID)
	kindLabel := "单聊 (DM)"
	if m.locale != LocaleZhCN {
		kindLabel = "Direct (DM)"
	}
	if strings.HasPrefix(convID, "g:") || (ok && conv.Kind == domain.ConversationKindGroup) {
		kindLabel = "群聊 (GROUP)"
		if m.locale != LocaleZhCN {
			kindLabel = "Group"
		}
	}

	pinVal := "No"
	muteVal := "Normal"
	if m.locale == LocaleZhCN {
		pinVal = "否"
		muteVal = "正常提醒"
	}
	if ok && conv.Pinned {
		if m.locale == LocaleZhCN {
			pinVal = "▪ 已置顶"
		} else {
			pinVal = "▪ Pinned"
		}
	}
	if ok && (conv.NotNotify || conv.ReceiveOpt == 2) {
		if m.locale == LocaleZhCN {
			muteVal = "⊘ 免打扰"
		} else {
			muteVal = "⊘ Muted"
		}
	} else if ok && conv.ReceiveOpt == 1 {
		if m.locale == LocaleZhCN {
			muteVal = "⊘ 已屏蔽"
		} else {
			muteVal = "⊘ Blocked"
		}
	}

	msgCount := len(m.store.MessagesByConv[convID])
	readSeq := int64(0)
	delivSeq := int64(0)
	if ok {
		readSeq = conv.PeerReadSeq
		delivSeq = conv.PeerDeliveredSeq
	}

	lines := []string{
		title,
		rule,
		theme.titleStyle().Render(truncateRunes(convTitle, innerW)),
		theme.badgeStyle().Render(kindLabel),
		"",
		theme.sectionTitleStyle().Render("ID"),
		theme.subtleStyle().Render(truncateRunes(convID, innerW)),
		"",
		theme.sectionTitleStyle().Render(labelByLocale(m.locale, "状态", "STATUS")),
		fmt.Sprintf("%s  %s", theme.hintStyle().Render(labelByLocale(m.locale, "置顶", "Pin ")), pinVal),
		fmt.Sprintf("%s  %s", theme.hintStyle().Render(labelByLocale(m.locale, "提醒", "Opt ")), muteVal),
		fmt.Sprintf("%s  %d", theme.hintStyle().Render(labelByLocale(m.locale, "缓存", "Msgs")), msgCount),
		fmt.Sprintf("%s  R:%d  D:%d", theme.hintStyle().Render(labelByLocale(m.locale, "水位", "Seq ")), readSeq, delivSeq),
		"",
		rule,
		theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
		theme.keyCapStyle().Render("p") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "置顶 / 取消置顶", "Toggle pin")),
		theme.keyCapStyle().Render("m") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "免打扰 / 恢复", "Toggle mute")),
		theme.keyCapStyle().Render("r") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "撤回上一条消息", "Revoke last")),
		theme.keyCapStyle().Render("/find") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "检索会话消息", "Search msgs")),
		theme.keyCapStyle().Render("/delconv") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "移除会话", "Delete chat")),
		theme.keyCapStyle().Render("Ctrl+O") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "收起详情栏", "Close panel")),
	}
	return padLines(lines, height)
}

// renderContactsDetailPane 渲染通讯录右侧名片与操作面板（对标 CheeseWeb / CheeseDesk ContactsPane）。
func (m AppModel) renderContactsDetailPane(theme Theme, innerW, height int) string {
	rows := m.buildContactRows()
	header := theme.sectionTitleStyle().Render(labelByLocale(m.locale, "通讯录详情", "CONTACT DETAILS"))
	rule := theme.dividerStyle().Render(strings.Repeat("─", max(16, innerW)))

	if len(rows) == 0 || m.selected < 0 || m.selected >= len(rows) || rows[m.selected].kind == contactRowSection {
		empty := []string{
			header,
			rule,
			"",
			theme.chatEmptyStateStyle().Render(labelByLocale(m.locale, "选择左侧好友、申请、群聊或黑名单条目查看详情", "Select a friend, request, group, or blocked user on the left")),
			"",
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "常用命令", "COMMANDS")),
			"  " + theme.keyCapStyle().Render("/addfriend <uid> [msg]") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "发送好友申请", "Send friend request")),
			"  " + theme.keyCapStyle().Render("/group create <name> <u1,u2>") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "创建群聊", "Create group")),
			"  " + theme.keyCapStyle().Render("/requests") + "  " + theme.hintStyle().Render(labelByLocale(m.locale, "刷新联系人与群列表", "Refresh roster")),
		}
		return padLines(empty, height)
	}

	r := rows[m.selected]
	lines := []string{header, rule, ""}

	switch r.kind {
	case contactRowFriend:
		lines = append(lines,
			theme.softTagStyle().Render(labelByLocale(m.locale, "好友", "FRIEND")),
			"",
			theme.titleStyle().Render(truncateRunes(r.label, innerW)),
			theme.hintStyle().Render("User ID: "+r.id),
			"",
			rule,
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
			"  "+theme.keyCapStyle().Render("Enter")+"   "+theme.hintStyle().Render(labelByLocale(m.locale, "发起 / 进入单聊", "Start direct chat")),
			"  "+theme.keyCapStyle().Render("b")+"       "+theme.hintStyle().Render(labelByLocale(m.locale, "加入黑名单", "Block user")),
		)
	case contactRowIncomingReq:
		lines = append(lines,
			theme.warningStyle().Render(labelByLocale(m.locale, "● 收到好友申请", "● INCOMING REQUEST")),
			"",
			theme.titleStyle().Render(r.id),
			theme.hintStyle().Render(labelByLocale(m.locale, "验证消息: ", "Message: ")+firstNonEmpty(r.detail, "-")),
			"",
			rule,
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
			"  "+theme.keyCapStyle().Render("Enter")+"   "+theme.successStyle().Render(labelByLocale(m.locale, "同意好友申请", "Accept request")),
			"  "+theme.keyCapStyle().Render("x")+"       "+theme.errorStyle().Render(labelByLocale(m.locale, "拒绝好友申请", "Reject request")),
		)
	case contactRowOutgoingReq:
		lines = append(lines,
			theme.badgeStyle().Render(labelByLocale(m.locale, "已发出的好友申请", "OUTGOING REQUEST")),
			"",
			theme.titleStyle().Render(r.id),
			theme.hintStyle().Render(labelByLocale(m.locale, "附言: ", "Message: ")+firstNonEmpty(r.detail, "-")),
			"",
			rule,
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
			"  "+theme.keyCapStyle().Render("x")+"       "+theme.warningStyle().Render(labelByLocale(m.locale, "撤回好友申请", "Cancel request")),
		)
	case contactRowGroup:
		lines = append(lines,
			theme.softTagStyle().Render(labelByLocale(m.locale, "群聊", "GROUP")),
			"",
			theme.titleStyle().Render(truncateRunes(r.label, innerW)),
			theme.hintStyle().Render("Group ID: "+r.id),
			"",
			rule,
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
			"  "+theme.keyCapStyle().Render("Enter")+"   "+theme.hintStyle().Render(labelByLocale(m.locale, "进入群聊窗口", "Open group chat")),
			"  "+theme.keyCapStyle().Render("/group add "+r.id+" <u1,u2>")+"  "+theme.hintStyle().Render(labelByLocale(m.locale, "邀请成员", "Add members")),
			"  "+theme.keyCapStyle().Render("/group dismiss "+r.id)+"  "+theme.hintStyle().Render(labelByLocale(m.locale, "解散群聊", "Dismiss group")),
		)
	case contactRowBlocked:
		lines = append(lines,
			theme.errorStyle().Render(labelByLocale(m.locale, "⊘ 黑名单用户", "⊘ BLOCKED USER")),
			"",
			theme.titleStyle().Render(r.id),
			"",
			rule,
			theme.sectionTitleStyle().Render(labelByLocale(m.locale, "快捷操作", "ACTIONS")),
			"  "+theme.keyCapStyle().Render("x")+"       "+theme.hintStyle().Render(labelByLocale(m.locale, "移出黑名单", "Unblock user")),
		)
	}

	return padLines(lines, height)
}

func labelByLocale(locale LocaleName, zh, en string) string {
	if locale == LocaleZhCN {
		return zh
	}
	return en
}

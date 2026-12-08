package ui

import (
	"strings"

	"github.com/charmbracelet/lipgloss"
)

type slashCommandSpec struct {
	name      string
	usage     string
	descZh    string
	descEn    string
	needsArgs bool
}

var slashCommands = []slashCommandSpec{
	{"/chat", "/chat <userId>", "发起或打开单聊会话", "Open direct conversation", true},
	{"/pin", "/pin", "置顶当前会话", "Pin active conversation", false},
	{"/unpin", "/unpin", "取消置顶当前会话", "Unpin active conversation", false},
	{"/mute", "/mute", "开启当前会话免打扰", "Mute active conversation", false},
	{"/unmute", "/unmute", "恢复当前会话提醒", "Unmute active conversation", false},
	{"/find", "/find [keyword]", "检索当前会话本地消息（留空清除）", "Filter local messages (blank clears)", true},
	{"/older", "/older", "加载更早一页历史消息", "Pull older history page", false},
	{"/revoke", "/revoke [id|last]", "撤回消息（默认上一条自发消息）", "Revoke message (default last own)", false},
	{"/delconv", "/delconv [confirm]", "删除当前会话（二次确认）", "Delete active conversation", false},
	{"/addfriend", "/addfriend <uid> [msg]", "发送好友申请", "Send friend request", true},
	{"/requests", "/requests", "刷新好友、申请与群列表", "Refresh friends, requests & groups", false},
	{"/accept", "/accept <userId>", "同意好友申请", "Accept friend request", true},
	{"/reject", "/reject <userId>", "拒绝好友申请", "Reject friend request", true},
	{"/cancel", "/cancel <userId>", "撤回发出的好友申请", "Cancel outgoing friend request", true},
	{"/block", "/block <userId>", "加入黑名单", "Block user", true},
	{"/unblock", "/unblock <userId>", "移出黑名单", "Unblock user", true},
	{"/blacklist", "/blacklist", "刷新黑名单列表", "Refresh blacklist", false},
	{"/group", "/group create|add|remove|dismiss", "群聊管理命令（S2S）", "Manage groups (S2S)", true},
	{"/recvopt", "/recvopt <0|1|2>", "设置全局接收策略（0正常/1屏蔽/2勿扰）", "Global receive opt (0/1/2)", true},
	{"/kick", "/kick <deviceId>", "踢出指定设备下线", "Kick a specific device", true},
	{"/kickall", "/kickall", "强制全端下线", "Kick all online devices", false},
	{"/logout", "/logout", "退出当前账号并返回登录页", "Sign out to login screen", false},
}

const slashMenuMaxVisible = 6

// matchingSlashCommands 返回当前输入前缀匹配的斜杠命令列表；
// 当用户已输入空格开始填写参数时收起浮层，保持输入体验清爽。
func matchingSlashCommands(rawInput string) []slashCommandSpec {
	trimmed := strings.TrimLeft(rawInput, " ")
	if !strings.HasPrefix(trimmed, "/") {
		return nil
	}
	if strings.Contains(trimmed, " ") {
		return nil
	}
	lower := strings.ToLower(trimmed)
	out := make([]slashCommandSpec, 0, len(slashCommands))
	for _, spec := range slashCommands {
		if strings.HasPrefix(spec.name, lower) {
			out = append(out, spec)
		}
	}
	return out
}

// renderSlashPopup 渲染 Claude Code / Codex 风格的悬浮斜杠命令补全菜单。
func renderSlashPopup(matches []slashCommandSpec, selected int, locale LocaleName, theme Theme, innerW int) string {
	if len(matches) == 0 {
		return ""
	}
	if selected < 0 {
		selected = 0
	}
	if selected >= len(matches) {
		selected = len(matches) - 1
	}

	visible := min(len(matches), slashMenuMaxVisible)
	start := visibleOffset(selected, len(matches), visible)
	end := min(len(matches), start+visible)

	contentW := max(24, innerW-4)
	usageColW := min(26, max(16, contentW*42/100))
	descColW := max(8, contentW-usageColW-3)

	rows := make([]string, 0, visible+1)
	for i := start; i < end; i++ {
		spec := matches[i]
		isSel := i == selected
		prefix := "  "
		if isSel {
			prefix = "▎ "
		}
		desc := spec.descEn
		if locale == LocaleZhCN {
			desc = spec.descZh
		}
		usageText := lipgloss.NewStyle().Width(usageColW).Render(truncateRunes(spec.usage, usageColW))
		descText := truncateRunes(desc, descColW)
		if isSel {
			line := prefix + usageText + " " + descText
			rows = append(rows, theme.popupRowStyle(true).Width(contentW).Render(line))
		} else {
			line := prefix + theme.accentTextStyle().Render(usageText) + " " + theme.hintStyle().Render(descText)
			rows = append(rows, line)
		}
	}

	footerHint := "↑↓ select · Tab complete · Enter run · Esc dismiss"
	if locale == LocaleZhCN {
		footerHint = "↑↓ 选择 · Tab 补全 · Enter 执行 · Esc 收起"
	}
	rows = append(rows, theme.subtleStyle().Render(truncateRunes(footerHint, contentW)))

	return theme.popupBoxStyle().Width(max(28, innerW-2)).Render(strings.Join(rows, "\n"))
}

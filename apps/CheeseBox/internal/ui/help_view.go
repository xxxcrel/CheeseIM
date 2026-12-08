package ui

import (
	"strings"

	"github.com/charmbracelet/lipgloss"
)

type helpRow struct {
	key  string
	desc string
}

// helpView 渲染双列快捷键与斜杠命令速查卡片。
func helpView(locale LocaleName, theme Theme, width int) string {
	leftTitle := "NAVIGATION & HOTKEYS"
	rightTitle := "SLASH COMMANDS"
	leftRows := []helpRow{
		{"Ctrl+K", "Open command & quick-switch palette"},
		{"1 / 2 / 3 / 4", "Switch Chats / Contacts / Settings / Logs"},
		{"Tab / Esc", "Cycle focus (List / Composer) / Dismiss"},
		{"j / k  ↑ / ↓", "Move selection (or pick / command)"},
		{"Enter", "Open chat / Send / Apply selected item"},
		{"f", "Cycle chat filter (All / Unread / Groups)"},
		{"Ctrl+O  (or i)", "Toggle right conversation inspector"},
		{"/", "Open interactive slash command menu"},
		{"p / m / r", "Pin / Mute / Revoke last own message"},
		{"x / b", "Contacts: Reject·Cancel·Unblock / Block"},
		{"[ / ]", "Load older history / Scroll to bottom"},
		{"R", "Reconnect to gateway"},
		{"Ctrl+T / Ctrl+L", "Cycle theme (slate/paper/mono) / Locale"},
		{"Ctrl+D / Ctrl+F", "Toggle log drawer / Compact density"},
		{"? / q", "Toggle help / Quit"},
	}
	rightRows := []helpRow{
		{"/chat <uid>", "Open direct conversation"},
		{"/pin  /unpin", "Pin or unpin active conversation"},
		{"/mute  /unmute", "Mute (DND) or unmute conversation"},
		{"/delconv [confirm]", "Delete active conversation"},
		{"/revoke [id|last]", "Revoke message (default: last own)"},
		{"/older", "Pull older history page"},
		{"/find [keyword]", "Filter local messages (blank clears)"},
		{"/addfriend <uid>", "Send friend request"},
		{"/requests", "Refresh friends, requests & groups"},
		{"/accept|reject|cancel", "Handle friend request <uid>"},
		{"/block|unblock <uid>", "Manage blacklist (/blacklist)"},
		{"/group create|add|...", "S2S group ops (create/add/remove/dismiss)"},
		{"/recvopt <0|1|2>", "Global receive opt (0 normal/1 block/2 dnd)"},
		{"/kick <dev>  /kickall", "Kick device or all sessions (/logout)"},
	}

	if locale == LocaleZhCN {
		leftTitle = "导航与快捷键"
		rightTitle = "斜杠命令"
		leftRows = []helpRow{
			{"Ctrl+K", "打开全局命令与会话快速检索面板"},
			{"1 / 2 / 3 / 4", "切换 会话 / 联系人 / 设置 / 日志"},
			{"Tab / Esc", "切换焦点（列表 / 输入框）/ 关闭浮层"},
			{"j / k  ↑ / ↓", "移动选中项（输入 / 时选择命令）"},
			{"Enter", "打开会话 / 发送消息 / 执行选中项"},
			{"f", "切换会话筛选（全部 / 未读 / 群聊）"},
			{"Ctrl+O（或 i）", "开关右侧会话详情抽屉"},
			{"/", "唤起交互式斜杠命令补全菜单"},
			{"p / m / r", "置顶 / 免打扰 / 撤回上一条自发消息"},
			{"x / b", "联系人：拒绝·撤回·解封 / 拉黑"},
			{"[ / ]", "拉取更早历史 / 回到最新消息"},
			{"R", "手动重连网关"},
			{"Ctrl+T / Ctrl+L", "切换主题（slate/paper/mono）/ 语言"},
			{"Ctrl+D / Ctrl+F", "开关右侧日志抽屉 / 紧凑密度"},
			{"? / q", "开关帮助 / 退出"},
		}
		rightRows = []helpRow{
			{"/chat <uid>", "发起单聊会话"},
			{"/pin  /unpin", "置顶或取消置顶当前会话"},
			{"/mute  /unmute", "免打扰或恢复当前会话通知"},
			{"/delconv [confirm]", "删除当前会话（需确认）"},
			{"/revoke [id|last]", "撤回消息（默认上一条自发消息）"},
			{"/older", "向上加载更早历史消息"},
			{"/find [keyword]", "本地消息检索（留空清除过滤）"},
			{"/addfriend <uid>", "发送好友申请"},
			{"/requests", "刷新好友、申请与群列表"},
			{"/accept|reject|cancel", "处理好友申请 <uid>"},
			{"/block|unblock <uid>", "黑名单管理（/blacklist 刷新）"},
			{"/group create|add|...", "群管理（create/add/remove/dismiss）"},
			{"/recvopt <0|1|2>", "全局接收策略（0正常 / 1屏蔽 / 2勿扰）"},
			{"/kick <dev>  /kickall", "踢指定设备或全端下线（/logout 退出）"},
		}
	}

	renderCol := func(title string, rows []helpRow, colW int) string {
		lines := []string{theme.sectionTitleStyle().Render(title), ""}
		keyW := 22
		for _, r := range rows {
			k := lipgloss.NewStyle().Width(keyW).Render(theme.keyCapStyle().Render(r.key))
			d := theme.hintStyle().Render(r.desc)
			lines = append(lines, k+" "+d)
		}
		return lipgloss.NewStyle().Width(colW).Render(strings.Join(lines, "\n"))
	}

	title := theme.titleStyle().Render(T(locale, keyHelpTitle))
	if width > 0 && width < 92 {
		body := renderCol(leftTitle, leftRows, max(40, width-4)) + "\n\n" + renderCol(rightTitle, rightRows, max(40, width-4))
		return title + "\n" + theme.dividerStyle().Render(strings.Repeat("─", max(24, width-4))) + "\n" + body
	}

	colW := 46
	if width > 100 {
		colW = (width - 10) / 2
	}
	columns := lipgloss.JoinHorizontal(
		lipgloss.Top,
		renderCol(leftTitle, leftRows, colW),
		"   ",
		renderCol(rightTitle, rightRows, colW),
	)
	ruleW := colW*2 + 3
	return title + "\n" + theme.dividerStyle().Render(strings.Repeat("─", ruleW)) + "\n" + columns
}

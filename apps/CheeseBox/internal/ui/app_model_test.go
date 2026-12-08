package ui

import (
	"strings"
	"testing"

	tea "github.com/charmbracelet/bubbletea"

	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
)

func TestAppModelNavigationSwitching(t *testing.T) {
	appStore := store.New()
	model := NewAppModel(appStore, config.RuntimeConfig{})

	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("2")})
	model = updated.(AppModel)
	if appStore.ActiveNav != domain.NavKeyContacts {
		t.Fatalf("nav = %q, want contacts", appStore.ActiveNav)
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("3")})
	model = updated.(AppModel)
	if appStore.ActiveNav != domain.NavKeySettings {
		t.Fatalf("nav = %q, want settings", appStore.ActiveNav)
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("4")})
	model = updated.(AppModel)
	if appStore.ActiveNav != domain.NavKeyLogs {
		t.Fatalf("nav = %q, want logs", appStore.ActiveNav)
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("1")})
	model = updated.(AppModel)
	if appStore.ActiveNav != domain.NavKeyChats {
		t.Fatalf("nav = %q, want chats", appStore.ActiveNav)
	}
}

func TestAppModelTabAndEscFocus(t *testing.T) {
	model := NewAppModel(store.New(), config.RuntimeConfig{})
	if model.Focus() != int(focusList) {
		t.Fatalf("initial focus = %d, want focusList", model.Focus())
	}
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyTab})
	model = updated.(AppModel)
	if model.Focus() != int(focusInput) {
		t.Fatalf("focus = %d, want focusInput", model.Focus())
	}
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyEsc})
	model = updated.(AppModel)
	if model.Focus() != int(focusList) {
		t.Fatalf("focus = %d, want focusList", model.Focus())
	}
}

func TestAppModelHelpReconnectAndRevokeHotkeys(t *testing.T) {
	appStore := store.New()
	model := NewAppModel(appStore, config.RuntimeConfig{})
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("?")})
	model = updated.(AppModel)
	if !model.ShowHelp() {
		t.Fatal("ShowHelp = false, want true")
	}

	// 未选中会话时 r 触发 ReconnectMsg。
	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("r")})
	msg := cmd()
	if _, ok := msg.(ReconnectMsg); !ok {
		t.Fatalf("msg = %#v, want ReconnectMsg", msg)
	}

	// 已连接且处于激活会话时 r 触发快捷撤回，R 始终触发重连。
	appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
	appStore.SetActiveConversation("s:u1:u2")
	_, cmd = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("r")})
	if _, ok := cmd().(RevokeLastMsg); !ok {
		t.Fatal("expected RevokeLastMsg when active & connected")
	}
	_, cmd = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("R")})
	if _, ok := cmd().(ReconnectMsg); !ok {
		t.Fatal("expected ReconnectMsg on Shift+R")
	}
}

func TestAppModelTopBarAndThemes(t *testing.T) {
	appStore := store.New()
	appStore.SetCurrentUserID("alice")
	appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:  "s:alice:bob",
		Title:           "Bob",
		UnreadCount:     4,
		Pinned:          true,
		NotNotify:       true,
		LastMessageTime: 10,
	})
	model := NewAppModel(appStore, config.RuntimeConfig{DeviceID: "box-1"})
	model.SetSize(120, 32)
	view := model.View()

	if !strings.Contains(view, "CheeseBox") || !strings.Contains(view, "● ONLINE") || !strings.Contains(view, "alice@box-1") {
		t.Fatalf("top bar missing expected fields: %q", view)
	}
	if !strings.Contains(view, "[slate]") {
		t.Fatalf("expected default slate theme tag, got %q", view)
	}
	if !strings.Contains(view, "▪") || !strings.Contains(view, "⊘") || !strings.Contains(view, "4") {
		t.Fatalf("expected pin/mute glyphs and unread badge in view: %q", view)
	}

	// 轮换主题：slate -> paper -> mono -> slate
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyCtrlT})
	model = updated.(AppModel)
	if model.ThemeName() != ThemePaper {
		t.Fatalf("theme = %q, want paper", model.ThemeName())
	}
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyCtrlT})
	model = updated.(AppModel)
	if model.ThemeName() != ThemeMono {
		t.Fatalf("theme = %q, want mono", model.ThemeName())
	}
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyCtrlT})
	model = updated.(AppModel)
	if model.ThemeName() != ThemeSlate {
		t.Fatalf("theme = %q, want slate", model.ThemeName())
	}
}

func TestAppModelLocaleToggleChangesLabels(t *testing.T) {
	model := NewAppModel(store.New(), config.RuntimeConfig{})
	model.SetLocale(LocaleEnUS)
	view := model.View()
	if !strings.Contains(view, "[1] Chats") || !strings.Contains(view, "[2] Contacts") || !strings.Contains(view, "[3] Settings") || !strings.Contains(view, "[4] Logs") {
		t.Fatalf("view = %q", view)
	}
}

func TestAppModelContactsShowsRequestsGroupsAndBlacklist(t *testing.T) {
	appStore := store.New()
	appStore.SetActiveNav(domain.NavKeyContacts)
	appStore.SetCurrentUserID("u100")
	appStore.SetFriends([]domain.FriendSummary{{UserID: "u200", DisplayName: "Bob"}})
	appStore.SetFriendRequests(
		[]domain.FriendRequestSummary{{UserID: "user-2", RequestMessage: "hello"}},
		[]domain.FriendRequestSummary{{UserID: "user-3", RequestMessage: "hi"}},
	)
	appStore.SetGroups([]domain.GroupSummary{{GroupID: "g1", GroupName: "Core"}})
	appStore.SetBlacklist([]string{"spam-9"})

	model := NewAppModel(appStore, config.RuntimeConfig{})
	model.SetSize(120, 32)
	view := model.View()
	for _, want := range []string{"Bob", "/accept user-2", "/cancel user-3", "Core", "⊘ spam-9"} {
		if !strings.Contains(view, want) {
			t.Fatalf("contacts view missing %q:\n%s", want, view)
		}
	}
}

func TestAppModelInputSubmitAndSlashAutocomplete(t *testing.T) {
	model := NewAppModel(store.New(), config.RuntimeConfig{})
	model.SetSize(120, 32)

	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("/")})
	model = updated.(AppModel)
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("p")})
	model = updated.(AppModel)
	view := model.View()
	if !strings.Contains(view, "/pin") {
		t.Fatalf("expected slash autocomplete hint for /pin, got %q", view)
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("i")})
	model = updated.(AppModel)
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("n")})
	model = updated.(AppModel)
	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	msg := cmd()

	submit, ok := msg.(SubmitInputMsg)
	if !ok || submit.Text != "/pin" {
		t.Fatalf("msg = %#v, want SubmitInputMsg(/pin)", msg)
	}
}

func TestAppModelChatViewShowsDeliveryCheckmarksAndRevoked(t *testing.T) {
	appStore := store.New()
	appStore.SetActiveConversation("s:u100:u200")
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:   "s:u100:u200",
		Title:            "Bob",
		PeerDeliveredSeq: 2,
		PeerReadSeq:      1,
	})
	appStore.SetMessages("s:u100:u200", []domain.MessageItem{
		{ID: "m1", SenderID: "u100", SenderLabel: "me", Content: "sent", Self: true, DeliveryState: "broker_accepted", SendTime: 1700000000000},
		{ID: "m2", SenderID: "u100", SenderLabel: "me", Content: "read-msg", Self: true, DeliveryState: "read", SendTime: 1700000060000},
		{ID: "m3", SenderID: "u200", SenderLabel: "Bob", Content: "[message revoked]", Revoked: true, RevokedBy: "Bob", SendTime: 1700000120000},
	})
	model := NewAppModel(appStore, config.RuntimeConfig{})
	view := model.chatView(defaultTheme(), 70, 20)

	for _, want := range []string{"Bob", "DM", "R:1 D:2", "✓", "✓✓", "[revoked by Bob]"} {
		if !strings.Contains(view, want) {
			t.Fatalf("chat view missing %q:\n%s", want, view)
		}
	}
}

func TestAppModelPinAndMuteHotkeys(t *testing.T) {
	appStore := store.New()
	appStore.SetActiveConversation("s:u1:u2")
	model := NewAppModel(appStore, config.RuntimeConfig{})

	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("p")})
	if pin, ok := cmd().(TogglePinMsg); !ok || pin.ConversationID != "s:u1:u2" {
		t.Fatalf("expected TogglePinMsg, got %#v", cmd())
	}

	_, cmd = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("m")})
	if mute, ok := cmd().(ToggleMuteMsg); !ok || mute.ConversationID != "s:u1:u2" {
		t.Fatalf("expected ToggleMuteMsg, got %#v", cmd())
	}
}

func TestAppModelLeftRightAlignmentAndSimplifiedEnterFlow(t *testing.T) {
	appStore := store.New()
	appStore.SetCurrentUserID("u100")
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:  "s:u100:u200",
		LastMessageTime: 20,
	})
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:  "s:u100:u300",
		LastMessageTime: 10,
	})
	model := NewAppModel(appStore, config.RuntimeConfig{})

	// 列表按 Enter 直接打开会话并自动聚焦输入框
	updated, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	model = updated.(AppModel)
	if model.Focus() != int(focusInput) {
		t.Fatalf("expected focusInput after Enter on conversation, got %d", model.Focus())
	}
	if open, ok := cmd().(OpenConversationMsg); !ok || open.ConversationID != "s:u100:u200" {
		t.Fatalf("expected OpenConversationMsg(s:u100:u200), got %#v", cmd())
	}

	// 输入框为空时按 Down 可直接切换到下一个会话
	updated, cmd = model.Update(tea.KeyMsg{Type: tea.KeyDown})
	model = updated.(AppModel)
	if open, ok := cmd().(OpenConversationMsg); !ok || open.ConversationID != "s:u100:u300" {
		t.Fatalf("expected OpenConversationMsg(s:u100:u300) on Down, got %#v", cmd())
	}

	// 验证左右两端渲染：自己消息有明显左缩进（靠右），对方消息靠左起头
	lines := model.renderMessageLines([]domain.MessageItem{
		{ID: "m1", SenderID: "u200", SenderLabel: "u200", Content: "from-peer", Self: false, SendTime: 1700000000000},
		{ID: "m2", SenderID: "u100", SenderLabel: "me", Content: "from-self", Self: true, DeliveryState: "read", SendTime: 1700000060000},
	}, defaultTheme(), 60)

	var peerLine, selfLine string
	for _, l := range lines {
		if strings.Contains(l, "from-peer") {
			peerLine = l
		}
		if strings.Contains(l, "from-self") {
			selfLine = l
		}
	}
	if peerLine == "" || selfLine == "" {
		t.Fatalf("missing rendered lines: %#v", lines)
	}
	if strings.HasPrefix(peerLine, "     ") {
		t.Fatalf("peer message should be left-aligned, got %q", peerLine)
	}
	if !strings.HasPrefix(selfLine, "          ") {
		t.Fatalf("self message should be right-aligned with leading spaces, got %q", selfLine)
	}
	if got := humanConversationTitle("s:u100:u200", "u100"); got != "u200" {
		t.Fatalf("humanConversationTitle = %q, want u200", got)
	}
}

func TestAppModelCommandPaletteSearchAndJump(t *testing.T) {
	appStore := store.New()
	appStore.SetCurrentUserID("u100")
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:     "s:u100:u200",
		Title:              "Alice",
		LastMessagePreview: "deploy tonight",
		LastMessageTime:    100,
	})
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:     "g:team-core",
		Title:              "Core Team",
		Kind:               domain.ConversationKindGroup,
		LastMessagePreview: "standup",
		LastMessageTime:    90,
	})
	model := NewAppModel(appStore, config.RuntimeConfig{})
	model.SetSize(120, 32)

	// Ctrl+K 打开命令面板
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyCtrlK})
	model = updated.(AppModel)
	if !model.PaletteOpen() {
		t.Fatal("expected paletteOpen = true after Ctrl+K")
	}

	// 输入关键词过滤群聊
	for _, r := range "Core" {
		updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune{r}})
		model = updated.(AppModel)
	}
	view := model.View()
	if !strings.Contains(view, "Core Team") {
		t.Fatalf("expected palette view to include Core Team, got:\n%s", view)
	}

	// Enter 跳转并自动聚焦输入框
	updated, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	model = updated.(AppModel)
	if model.PaletteOpen() {
		t.Fatal("expected palette closed after Enter")
	}
	if model.Focus() != int(focusInput) {
		t.Fatalf("expected focusInput after palette jump, got %d", model.Focus())
	}
	if open, ok := cmd().(OpenConversationMsg); !ok || open.ConversationID != "g:team-core" {
		t.Fatalf("expected OpenConversationMsg(g:team-core), got %#v", cmd())
	}
}

func TestAppModelInteractiveSlashMenuNavigationAndTabComplete(t *testing.T) {
	model := NewAppModel(store.New(), config.RuntimeConfig{})
	model.SetSize(120, 32)

	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("/")})
	model = updated.(AppModel)
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("a")})
	model = updated.(AppModel)

	// /a 匹配 /addfriend 和 /accept，按 Down 切到 /accept，再按 Tab 补全 "/accept "
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyDown})
	model = updated.(AppModel)
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyTab})
	model = updated.(AppModel)
	if got := model.input.Value(); got != "/accept " {
		t.Fatalf("input after Tab completion = %q, want %q", got, "/accept ")
	}
}

func TestAppModelChatFilterAndInspectorDrawer(t *testing.T) {
	appStore := store.New()
	appStore.SetCurrentUserID("u100")
	appStore.SetActiveConversation("g:team-core")
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:  "s:u100:u200",
		Title:           "Alice",
		UnreadCount:     0,
		LastMessageTime: 200,
	})
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:  "g:team-core",
		Title:           "Core Team",
		Kind:            domain.ConversationKindGroup,
		UnreadCount:     3,
		Pinned:          true,
		LastMessageTime: 100,
	})
	model := NewAppModel(appStore, config.RuntimeConfig{})
	model.SetSize(130, 32)

	// 按 f 切到未读筛选，只剩 Core Team
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("f")})
	model = updated.(AppModel)
	if ids := model.filteredConversationIDs(); len(ids) != 1 || ids[0] != "g:team-core" {
		t.Fatalf("unread filter ids = %#v, want [g:team-core]", ids)
	}

	// Ctrl+O 打开右侧会话详情抽屉
	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyCtrlO})
	model = updated.(AppModel)
	if !model.InspectorOpen() {
		t.Fatal("expected InspectorOpen = true after Ctrl+O")
	}
	view := model.View()
	if !strings.Contains(view, "会话详情") || !strings.Contains(view, "g:team-core") {
		t.Fatalf("expected inspector drawer content, got:\n%s", view)
	}
}

func TestAppModelContactsDetailAndSecondaryActions(t *testing.T) {
	appStore := store.New()
	appStore.SetCurrentUserID("u100")
	appStore.SetActiveNav(domain.NavKeyContacts)
	appStore.SetFriendRequests(
		[]domain.FriendRequestSummary{{UserID: "u999", RequestMessage: "hi there"}},
		nil,
	)
	model := NewAppModel(appStore, config.RuntimeConfig{})
	model.SetSize(120, 32)

	// 定位到入站申请行
	rows := model.buildContactRows()
	for i, r := range rows {
		if r.kind == contactRowIncomingReq {
			model.selected = i
			break
		}
	}
	view := model.View()
	if !strings.Contains(view, "hi there") {
		t.Fatalf("expected contacts detail pane to show request message, got:\n%s", view)
	}
	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyRunes, Runes: []rune("x")})
	if submit, ok := cmd().(SubmitInputMsg); !ok || submit.Text != "/reject u999" {
		t.Fatalf("expected SubmitInputMsg(/reject u999), got %#v", cmd())
	}
}

func TestAppModelDateDividerAndThreeMinuteGrouping(t *testing.T) {
	model := NewAppModel(store.New(), config.RuntimeConfig{})
	model.SetLocale(LocaleEnUS)

	day1 := int64(1700000000000)
	day1Plus60s := day1 + 60*1000
	day2 := day1 + 25*3600*1000
	lines := model.renderMessageLines([]domain.MessageItem{
		{ID: "m1", SenderID: "u200", SenderLabel: "Bob", Content: "first", Self: false, SendTime: day1},
		{ID: "m2", SenderID: "u200", SenderLabel: "Bob", Content: "second", Self: false, SendTime: day1Plus60s},
		{ID: "m3", SenderID: "u200", SenderLabel: "Bob", Content: "next day", Self: false, SendTime: day2},
	}, defaultTheme(), 60)

	joined := strings.Join(lines, "\n")
	// 同一天 3 分钟内合并，Bob 发送者头应出现 2 次（day1 一次 + day2 一次），而非 3 次
	if count := strings.Count(joined, "Bob"); count != 2 {
		t.Fatalf("expected grouped sender header count=2, got %d:\n%s", count, joined)
	}
	if !strings.Contains(joined, "────") {
		t.Fatalf("expected date divider rule in timeline:\n%s", joined)
	}
}

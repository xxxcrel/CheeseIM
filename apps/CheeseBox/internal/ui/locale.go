package ui

type LocaleName string

const (
	LocaleZhCN LocaleName = "zh-CN"
	LocaleEnUS LocaleName = "en-US"
)

type localeKey string

const (
	keyStatusOnline        localeKey = "status.online"
	keyStatusSyncing       localeKey = "status.syncing"
	keyStatusConnecting    localeKey = "status.connecting"
	keyStatusOffline       localeKey = "status.offline"
	keyTabChats            localeKey = "tab.chats"
	keyTabContacts         localeKey = "tab.contacts"
	keyTabSettings         localeKey = "tab.settings"
	keyTabLogs             localeKey = "tab.logs"
	keyFilterAll           localeKey = "filter.all"
	keyFilterUnread        localeKey = "filter.unread"
	keyFilterGroups        localeKey = "filter.groups"
	keyLoginTitle          localeKey = "login.title"
	keyLoginModeToken      localeKey = "login.mode.token"
	keyLoginModeQuickDev   localeKey = "login.mode.quick_dev"
	keyLoginSettings       localeKey = "login.settings"
	keyLoginSettingsTitle  localeKey = "login.settings.title"
	keyLoginSettingsHint   localeKey = "login.settings.hint"
	keyLoginUserID         localeKey = "login.user_id"
	keyLoginToken          localeKey = "login.im_token"
	keyLoginDevUser        localeKey = "login.dev_user"
	keyLoginDevNick        localeKey = "login.dev_nick"
	keyLoginHint           localeKey = "login.hint"
	keyChatTitle           localeKey = "chat.title"
	keyChatSelectPrompt    localeKey = "chat.select"
	keyListEmpty           localeKey = "list.empty"
	keySectionPinned       localeKey = "section.pinned"
	keySectionRecent       localeKey = "section.recent"
	keySectionFriends      localeKey = "section.friends"
	keySectionRequests     localeKey = "section.requests"
	keySectionGroups       localeKey = "section.groups"
	keySectionBlacklist    localeKey = "section.blacklist"
	keyInspectorTitle      localeKey = "inspector.title"
	keyPaletteTitle        localeKey = "palette.title"
	keyPalettePlaceholder  localeKey = "palette.placeholder"
	keyPaletteEmpty        localeKey = "palette.empty"
	keySettingsTitle       localeKey = "settings.title"
	keySettingsEndpoints   localeKey = "settings.endpoints"
	keySettingsReceiveOpt  localeKey = "settings.receive_opt"
	keySettingsSecurity    localeKey = "settings.security"
	keySettingsAppearance  localeKey = "settings.appearance"
	keyLogsTitle           localeKey = "logs.title"
	keyLogsEmpty           localeKey = "logs.empty"
	keyHelpTitle           localeKey = "help.title"
	keyToastNoConversation localeKey = "toast.no_conversation"
	keyOlderHint           localeKey = "chat.older_hint"
	keyDateToday           localeKey = "date.today"
	keyDateYesterday       localeKey = "date.yesterday"
)

var localeTable = map[LocaleName]map[localeKey]string{
	LocaleZhCN: {
		keyStatusOnline:        "● ONLINE",
		keyStatusSyncing:       "◌ SYNCING",
		keyStatusConnecting:    "◌ CONNECTING",
		keyStatusOffline:       "○ OFFLINE",
		keyTabChats:            "会话",
		keyTabContacts:         "联系人",
		keyTabSettings:         "设置",
		keyTabLogs:             "日志",
		keyFilterAll:           "全部",
		keyFilterUnread:        "未读",
		keyFilterGroups:        "群聊",
		keyLoginTitle:          "CheeseBox",
		keyLoginModeToken:      "IM Token",
		keyLoginModeQuickDev:   "Quick Dev",
		keyLoginSettings:       "连接设置",
		keyLoginSettingsTitle:  "连接与服务地址",
		keyLoginSettingsHint:   "Enter 保存 · Esc 取消 · Tab / ↑↓ 切字段",
		keyLoginUserID:         "用户 ID（本地直签时必填，粘贴 Token 可留空）",
		keyLoginToken:          "IM Token（留空则用 CHEESEIM_TOKEN_SECRET 签发）",
		keyLoginDevUser:        "用户 ID / 手机号（如 13800138001）",
		keyLoginDevNick:        "昵称（可选，默认同用户 ID）",
		keyLoginHint:           "Enter 登录 · Tab 切字段 · F2 切模式 · F3/Ctrl+O 连接设置 · Ctrl+T 主题",
		keyChatTitle:           "会话",
		keyChatSelectPrompt:    "选择左侧会话，按 Ctrl+K 快速检索，或输入 /chat <userId>",
		keyListEmpty:           "暂无数据",
		keySectionPinned:       "置顶",
		keySectionRecent:       "最近会话",
		keySectionFriends:      "好友",
		keySectionRequests:     "好友申请",
		keySectionGroups:       "群组",
		keySectionBlacklist:    "黑名单",
		keyInspectorTitle:      "会话详情",
		keyPaletteTitle:        "快速跳转与命令面板",
		keyPalettePlaceholder:  "搜索会话、好友、群组、消息或快捷操作...",
		keyPaletteEmpty:        "无匹配结果",
		keySettingsTitle:       "设置与安全",
		keySettingsEndpoints:   "连接与运行时",
		keySettingsReceiveOpt:  "全局接收策略（↑↓ 选择 Enter 生效，或按 n/b/d）",
		keySettingsSecurity:    "设备与会话安全",
		keySettingsAppearance:  "外观与偏好",
		keyLogsTitle:           "事件日志",
		keyLogsEmpty:           "暂无事件记录",
		keyHelpTitle:           "快捷键与命令速查",
		keyToastNoConversation: "当前未选中会话",
		keyOlderHint:           "还有 %d 条更早消息（按 [ 或 /older 加载）",
		keyDateToday:           "今天",
		keyDateYesterday:       "昨天",
	},
	LocaleEnUS: {
		keyStatusOnline:        "● ONLINE",
		keyStatusSyncing:       "◌ SYNCING",
		keyStatusConnecting:    "◌ CONNECTING",
		keyStatusOffline:       "○ OFFLINE",
		keyTabChats:            "Chats",
		keyTabContacts:         "Contacts",
		keyTabSettings:         "Settings",
		keyTabLogs:             "Logs",
		keyFilterAll:           "All",
		keyFilterUnread:        "Unread",
		keyFilterGroups:        "Groups",
		keyLoginTitle:          "CheeseBox",
		keyLoginModeToken:      "IM Token",
		keyLoginModeQuickDev:   "Quick Dev",
		keyLoginSettings:       "Connection",
		keyLoginSettingsTitle:  "Endpoints & Credentials",
		keyLoginSettingsHint:   "Enter save · Esc cancel · Tab / ↑↓ navigate",
		keyLoginUserID:         "User ID (required for local signing, optional with token)",
		keyLoginToken:          "IM Token (or blank to mint with CHEESEIM_TOKEN_SECRET)",
		keyLoginDevUser:        "User ID / Phone (e.g. 13800138001)",
		keyLoginDevNick:        "Nickname (optional, defaults to User ID)",
		keyLoginHint:           "Enter sign in · Tab next · F2 mode · F3/Ctrl+O connection · Ctrl+T theme",
		keyChatTitle:           "Chat",
		keyChatSelectPrompt:    "Select a conversation, press Ctrl+K to jump, or run /chat <userId>",
		keyListEmpty:           "Empty",
		keySectionPinned:       "Pinned",
		keySectionRecent:       "Recent",
		keySectionFriends:      "Friends",
		keySectionRequests:     "Requests",
		keySectionGroups:       "Groups",
		keySectionBlacklist:    "Blacklist",
		keyInspectorTitle:      "Conversation Details",
		keyPaletteTitle:        "Command Palette & Quick Switcher",
		keyPalettePlaceholder:  "Search chats, contacts, messages, or actions...",
		keyPaletteEmpty:        "No matching results",
		keySettingsTitle:       "Settings & Security",
		keySettingsEndpoints:   "Connection & Runtime",
		keySettingsReceiveOpt:  "Global Receive Option (↑↓ Enter, or press n/b/d)",
		keySettingsSecurity:    "Device & Session Security",
		keySettingsAppearance:  "Appearance & Preferences",
		keyLogsTitle:           "Event Logs",
		keyLogsEmpty:           "No events recorded yet",
		keyHelpTitle:           "Keybindings & Commands",
		keyToastNoConversation: "no active conversation",
		keyOlderHint:           "%d earlier messages hidden ([ or /older to load)",
		keyDateToday:           "Today",
		keyDateYesterday:       "Yesterday",
	},
}

func defaultLocale() LocaleName {
	return LocaleZhCN
}

func nextLocale(name LocaleName) LocaleName {
	if name == LocaleZhCN {
		return LocaleEnUS
	}
	return LocaleZhCN
}

func T(locale LocaleName, key localeKey) string {
	if table, ok := localeTable[locale]; ok {
		if value, ok := table[key]; ok {
			return value
		}
	}
	return localeTable[LocaleEnUS][key]
}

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
	keyLoginTitle          localeKey = "login.title"
	keyLoginSubtitle       localeKey = "login.subtitle"
	keyLoginModeToken      localeKey = "login.mode.token"
	keyLoginModeQuickDev   localeKey = "login.mode.quick_dev"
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
		keyLoginTitle:          "CheeseBox",
		keyLoginSubtitle:       "CheeseIM 终端客户端",
		keyLoginModeToken:      "IM Token",
		keyLoginModeQuickDev:   "Quick Dev (S2S)",
		keyLoginUserID:         "用户 ID（本地直签时必填，粘贴 Token 可留空）",
		keyLoginToken:          "IM Token（留空则用 CHEESEIM_TOKEN_SECRET 签发）",
		keyLoginDevUser:        "用户 ID / 手机号（如 13800138001 或 alice）",
		keyLoginDevNick:        "昵称（可选，默认同用户 ID）",
		keyLoginHint:           "Enter 登录 · Tab 切字段 · F2/Ctrl+E 切登录模式 · Ctrl+T 主题",
		keyChatTitle:           "会话",
		keyChatSelectPrompt:    "选择左侧会话，或使用 /chat <userId> 发起私聊",
		keyListEmpty:           "暂无数据",
		keySectionPinned:       "置顶",
		keySectionRecent:       "最近会话",
		keySectionFriends:      "好友",
		keySectionRequests:     "好友申请",
		keySectionGroups:       "群组",
		keySectionBlacklist:    "黑名单",
		keySettingsTitle:       "设置与安全",
		keySettingsEndpoints:   "连接与运行时",
		keySettingsReceiveOpt:  "全局接收策略（按 n=正常 / b=屏蔽 / d=勿扰 或 /recvopt <0|1|2>）",
		keySettingsSecurity:    "设备与会话安全",
		keySettingsAppearance:  "外观与语言",
		keyLogsTitle:           "事件日志",
		keyLogsEmpty:           "暂无事件记录",
		keyHelpTitle:           "快捷键与命令速查",
		keyToastNoConversation: "当前未选中会话",
		keyOlderHint:           "还有 %d 条更早消息（/older 加载更多）",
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
		keyLoginTitle:          "CheeseBox",
		keyLoginSubtitle:       "CheeseIM Terminal Client",
		keyLoginModeToken:      "IM Token",
		keyLoginModeQuickDev:   "Quick Dev (S2S)",
		keyLoginUserID:         "User ID (required for local signing, optional with token)",
		keyLoginToken:          "IM Token (or blank to mint with CHEESEIM_TOKEN_SECRET)",
		keyLoginDevUser:        "User ID / Phone (e.g. 13800138001 or alice)",
		keyLoginDevNick:        "Nickname (optional, defaults to User ID)",
		keyLoginHint:           "Enter sign in · Tab next field · F2/Ctrl+E switch mode · Ctrl+T theme",
		keyChatTitle:           "Chat",
		keyChatSelectPrompt:    "Select a conversation or run /chat <userId>",
		keyListEmpty:           "Empty",
		keySectionPinned:       "Pinned",
		keySectionRecent:       "Recent",
		keySectionFriends:      "Friends",
		keySectionRequests:     "Requests",
		keySectionGroups:       "Groups",
		keySectionBlacklist:    "Blacklist",
		keySettingsTitle:       "Settings & Security",
		keySettingsEndpoints:   "Connection & Runtime",
		keySettingsReceiveOpt:  "Global Receive Option (press n=normal / b=block / d=dnd or /recvopt <0|1|2>)",
		keySettingsSecurity:    "Device & Session Security",
		keySettingsAppearance:  "Appearance & Locale",
		keyLogsTitle:           "Event Logs",
		keyLogsEmpty:           "No events recorded yet",
		keyHelpTitle:           "Keybindings & Commands",
		keyToastNoConversation: "no active conversation",
		keyOlderHint:           "%d earlier messages hidden (/older to load more)",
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

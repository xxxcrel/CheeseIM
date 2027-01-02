package agent

import (
	"strings"
	"sync"

	"github.com/cheeseim/cheesebot/internal/config"
)

// Message 描述待评估的群入站消息。
type Message struct {
	ServerMsgID string
	GroupID     string
	SenderID    string
	SenderIsBot bool
	Content     string
}

// Decision 表示门禁判定结果。
type Decision struct {
	Allow  bool
	Reason string
	Prompt string
}

// Guard 为 P3 @Agent 只读门禁骨架：校验群白名单、显式 @Bot 前缀、非 Bot/非自身发送者与 serverMsgId 幂等性。
type Guard struct {
	enabled       bool
	mentionPrefix string
	selfUserID    string
	allowedGroups map[string]struct{}
	botUserIDs    map[string]struct{}

	mu   sync.Mutex
	seen map[string]struct{}
}

// NewGuard 根据配置创建 @Agent 门禁实例。
func NewGuard(cfg config.AgentConfig, selfUserID string) *Guard {
	allowed := make(map[string]struct{}, len(cfg.AllowedGroupIDs))
	for _, gid := range cfg.AllowedGroupIDs {
		if v := strings.TrimPrefix(strings.TrimSpace(gid), "g:"); v != "" {
			allowed[v] = struct{}{}
		}
	}
	bots := make(map[string]struct{}, len(cfg.BotUserIDs))
	for _, uid := range cfg.BotUserIDs {
		if v := strings.TrimSpace(uid); v != "" {
			bots[v] = struct{}{}
		}
	}
	return &Guard{
		enabled:       cfg.Enabled,
		mentionPrefix: strings.TrimSpace(cfg.MentionPrefix),
		selfUserID:    strings.TrimSpace(selfUserID),
		allowedGroups: allowed,
		botUserIDs:    bots,
		seen:          make(map[string]struct{}),
	}
}

// ShouldHandle 判断消息是否满足触发条件；命中时记录 serverMsgId 防止重复执行。
func (g *Guard) ShouldHandle(msg Message) Decision {
	if !g.enabled {
		return Decision{Reason: "agent_disabled"}
	}
	gid := strings.TrimPrefix(strings.TrimSpace(msg.GroupID), "g:")
	if _, ok := g.allowedGroups[gid]; !ok {
		return Decision{Reason: "group_not_allowed"}
	}
	senderID := strings.TrimSpace(msg.SenderID)
	if senderID == "" {
		return Decision{Reason: "empty_sender"}
	}
	if msg.SenderIsBot {
		return Decision{Reason: "sender_is_bot"}
	}
	if g.selfUserID != "" && senderID == g.selfUserID {
		return Decision{Reason: "sender_is_self"}
	}
	if _, isBot := g.botUserIDs[senderID]; isBot {
		return Decision{Reason: "sender_in_bot_list"}
	}
	if g.mentionPrefix == "" {
		return Decision{Reason: "mention_prefix_unset"}
	}
	content := strings.TrimSpace(msg.Content)
	if !strings.HasPrefix(content, g.mentionPrefix) {
		return Decision{Reason: "missing_mention_prefix"}
	}
	prompt := strings.TrimSpace(strings.TrimPrefix(content, g.mentionPrefix))
	serverMsgID := strings.TrimSpace(msg.ServerMsgID)
	if serverMsgID == "" {
		return Decision{Reason: "empty_server_msg_id"}
	}

	g.mu.Lock()
	defer g.mu.Unlock()
	if _, dup := g.seen[serverMsgID]; dup {
		return Decision{Reason: "duplicate_server_msg_id"}
	}
	g.seen[serverMsgID] = struct{}{}
	return Decision{
		Allow:  true,
		Reason: "allowed",
		Prompt: prompt,
	}
}

package agent

import (
	"testing"

	"github.com/cheeseim/cheesebot/internal/config"
)

func TestGuardShouldHandle(t *testing.T) {
	guard := NewGuard(config.AgentConfig{
		Enabled:         true,
		MentionPrefix:   "@CheeseBot",
		AllowedGroupIDs: []string{"10001"},
		BotUserIDs:      []string{"bot-other"},
	}, "bot-self")

	// 合法消息放行并剥离前缀
	d1 := guard.ShouldHandle(Message{
		ServerMsgID: "srv-1",
		GroupID:     "g:10001",
		SenderID:    "user-1",
		Content:     "@CheeseBot explain failure 81",
	})
	if !d1.Allow || d1.Prompt != "explain failure 81" {
		t.Fatalf("expected allow with stripped prompt, got %+v", d1)
	}

	// 相同 serverMsgId 幂等拒绝
	dDup := guard.ShouldHandle(Message{
		ServerMsgID: "srv-1",
		GroupID:     "10001",
		SenderID:    "user-1",
		Content:     "@CheeseBot explain failure 81",
	})
	if dDup.Allow || dDup.Reason != "duplicate_server_msg_id" {
		t.Fatalf("expected duplicate rejection, got %+v", dDup)
	}

	cases := []struct {
		name string
		msg  Message
		want string
	}{
		{
			name: "non-whitelisted group",
			msg:  Message{ServerMsgID: "srv-2", GroupID: "99999", SenderID: "user-1", Content: "@CheeseBot hi"},
			want: "group_not_allowed",
		},
		{
			name: "missing mention prefix",
			msg:  Message{ServerMsgID: "srv-3", GroupID: "10001", SenderID: "user-1", Content: "hello world"},
			want: "missing_mention_prefix",
		},
		{
			name: "ignore self",
			msg:  Message{ServerMsgID: "srv-4", GroupID: "10001", SenderID: "bot-self", Content: "@CheeseBot hi"},
			want: "sender_is_self",
		},
		{
			name: "ignore bot flag",
			msg:  Message{ServerMsgID: "srv-5", GroupID: "10001", SenderID: "user-2", SenderIsBot: true, Content: "@CheeseBot hi"},
			want: "sender_is_bot",
		},
		{
			name: "ignore bot list",
			msg:  Message{ServerMsgID: "srv-6", GroupID: "10001", SenderID: "bot-other", Content: "@CheeseBot hi"},
			want: "sender_in_bot_list",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			d := guard.ShouldHandle(tc.msg)
			if d.Allow || d.Reason != tc.want {
				t.Fatalf("expected reject(%s), got %+v", tc.want, d)
			}
		})
	}
}

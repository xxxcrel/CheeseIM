package protocol

import (
	"reflect"
	"strings"
	"testing"
)

func TestCardFormatAndParseRoundTrip(t *testing.T) {
	card := CardMessage{
		Template: CardTemplateRelease,
		Tone:     CardToneViolet,
		Title:    "CheeseCode v0.6.0 发布完成",
		Subtitle: "github.com/cheeseocean/CheeseIM · 1.0.0",
		Badge:    "Release",
		Metrics: []CardMetric{
			{Label: "单测", Value: "82 通过"},
			{Label: "宿主测试", Value: "37 通过"},
			{Label: "产物", Value: "370 KB"},
		},
		Fields: []CardField{
			{Key: "版本", Value: "v0.6.0"},
			{Key: "安装包", Value: "cheeseim-vscode-0.6.0.vsix"},
		},
		Actions: []CardAction{
			{Label: "查看 Release", URL: "https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0"},
		},
		Body: "- 新增 **Bot 富文本卡片**（`alert` / `release` / `digest` / `custom` 模板）\n- 升级 CI 卡片配色与 2×2 元数据网格",
	}

	encoded, err := FormatCardMessage(card)
	if err != nil {
		t.Fatalf("FormatCardMessage failed: %v", err)
	}
	if !strings.HasPrefix(encoded, "[CheeseIM Card v1] release · violet\n") {
		t.Fatalf("unexpected header:\n%s", encoded)
	}
	if !strings.HasSuffix(encoded, "\n[End CheeseIM Card]") {
		t.Fatalf("missing footer:\n%s", encoded)
	}

	got, err := ParseCardMessage(encoded)
	if err != nil {
		t.Fatalf("ParseCardMessage failed: %v", err)
	}
	if !reflect.DeepEqual(got, card) {
		t.Fatalf("round-trip mismatch:\ngot:  %+v\nwant: %+v", got, card)
	}
}

func TestDeterministicCardMsgIDLengthAndStability(t *testing.T) {
	card := BuildReleaseCard(
		"CheeseCode v0.6.0",
		"v0.6.0",
		"cheeseim-vscode-0.6.0.vsix",
		"https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
		[]CardMetric{{Label: "单测", Value: "82 通过"}},
		"- release notes",
	)
	id1 := DeterministicCardMsgID(card)
	id2 := DeterministicCardMsgID(card)
	if id1 != id2 {
		t.Fatalf("expected deterministic ID, got %q vs %q", id1, id2)
	}
	if !strings.HasPrefix(id1, "cd:") || len(id1) != 16 {
		t.Fatalf("expected strictly 16-byte cd: ID, got %q (len=%d)", id1, len(id1))
	}
}

func TestCardValidationAndPresets(t *testing.T) {
	alert := BuildAlertCard(
		"构建失败",
		"Warning",
		"请检查日志",
		[]CardField{{Key: "分支", Value: "main"}},
		[]CardAction{{Label: "查看", URL: "https://github.com/team/repo/actions/runs/1"}},
	)
	if alert.Tone != CardToneAmber || alert.Template != CardTemplateAlert {
		t.Fatalf("unexpected alert preset: %+v", alert)
	}
	digest := BuildDigestCard("每日构建汇总", "", []CardMetric{{Label: "通过率", Value: "98%"}}, nil, "- 一切正常")
	if digest.Template != CardTemplateDigest || digest.Tone != CardToneSky || digest.Badge != "Digest" {
		t.Fatalf("unexpected digest preset: %+v", digest)
	}

	base := CardMessage{
		Template: CardTemplateCustom,
		Tone:     CardToneSlate,
		Title:    "Notice",
	}
	cases := []struct {
		name string
		edit func(*CardMessage)
	}{
		{"invalid template", func(c *CardMessage) { c.Template = "unknown" }},
		{"invalid tone", func(c *CardMessage) { c.Tone = "pink" }},
		{"missing title", func(c *CardMessage) { c.Title = "" }},
		{"too many metrics", func(c *CardMessage) {
			c.Metrics = make([]CardMetric, 5)
		}},
		{"too many fields", func(c *CardMessage) {
			c.Fields = make([]CardField, 9)
		}},
		{"too many actions", func(c *CardMessage) {
			c.Actions = make([]CardAction, 4)
		}},
		{"http action url", func(c *CardMessage) {
			c.Actions = []CardAction{{Label: "Open", URL: "http://github.com/a/b"}}
		}},
		{"untrusted action domain", func(c *CardMessage) {
			c.TrustedDomains = []string{"github.com"}
			c.Actions = []CardAction{{Label: "Open", URL: "https://evil.example/a/b"}}
		}},
		{"pipe in metric label", func(c *CardMessage) {
			c.Metrics = []CardMetric{{Label: "a|b", Value: "1"}}
		}},
		{"standalone end marker in body", func(c *CardMessage) {
			c.Body = "hello\n[End CheeseIM Card]\nworld"
		}},
		{"oversized body", func(c *CardMessage) {
			c.Body = strings.Repeat("a", MaxPayloadBytes)
		}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c := base
			tc.edit(&c)
			if _, err := FormatCardMessage(c); err == nil {
				t.Fatalf("expected validation error for %s", tc.name)
			}
		})
	}
}

func TestCardTaskMetadataAndCommandActions(t *testing.T) {
	card := CardMessage{
		Template: CardTemplateAlert,
		Tone:     CardToneAmber,
		Title:    "等待拥有者审批",
		Badge:    "待审批",
		TaskID:   "t_123456",
		Stage:    "approval",
		Version:  2,
		Status:   AgentTaskStatusWaitingApproval,
		Actions: []CardAction{
			{Label: "批准执行", URL: "cmd:/agent approve t_123456 n_abcdef"},
			{Label: "拒绝", URL: "cmd:/agent reject t_123456 n_abcdef"},
		},
		Body: "- 请确认",
	}
	raw, err := FormatCardMessage(card)
	if err != nil {
		t.Fatalf("format card: %v", err)
	}
	parsed, err := ParseCardMessage(raw)
	if err != nil {
		t.Fatalf("parse card: %v", err)
	}
	if parsed.TaskID != "t_123456" || parsed.Stage != "approval" || parsed.Version != 2 || parsed.Status != AgentTaskStatusWaitingApproval {
		t.Fatalf("unexpected task metadata: %+v", parsed)
	}
	if len(parsed.Actions) != 2 || parsed.Actions[0].URL != "cmd:/agent approve t_123456 n_abcdef" {
		t.Fatalf("unexpected actions: %+v", parsed.Actions)
	}
	agID := DeterministicAgentCardMsgID(parsed.TaskID, parsed.Stage, parsed.Version)
	if len(agID) != 16 || !strings.HasPrefix(agID, "ag:") {
		t.Fatalf("expected 16-byte ag: id, got %q", agID)
	}
}

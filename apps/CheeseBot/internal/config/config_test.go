package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoadAndMatchProject(t *testing.T) {
	t.Setenv("TEST_BOT_TOKEN", "bot-token-123")
	t.Setenv("TEST_GH_SECRET", "gh-secret-456")

	cfgPath := filepath.Join(t.TempDir(), "cheesebot.json")
	content := `{
  "im": {
    "api_base_url": "https://im.example.com",
    "tcp_addr": "im.example.com:8088",
    "bot_token_env": "TEST_BOT_TOKEN"
  },
  "projects": [
    {
      "repo": "github.com/team/order",
      "group_id": "10001",
      "sources": ["github-actions"],
      "webhook_secret_env": "TEST_GH_SECRET",
      "trusted_domains": ["github.com"],
      "allowed_branches": ["main"]
    }
  ]
}`
	if err := os.WriteFile(cfgPath, []byte(content), 0o600); err != nil {
		t.Fatalf("write config: %v", err)
	}

	cfg, err := Load(cfgPath)
	if err != nil {
		t.Fatalf("Load failed: %v", err)
	}
	tok, err := cfg.BotToken()
	if err != nil || tok != "bot-token-123" {
		t.Fatalf("unexpected bot token: %q err=%v", tok, err)
	}

	rule, ok := cfg.MatchProject("github-actions", "GitHub.com/Team/Order")
	if !ok || rule.GroupID != "10001" {
		t.Fatalf("expected match for github-actions repo, got ok=%v rule=%+v", ok, rule)
	}
	if sec, err := rule.WebhookSecret(); err != nil || sec != "gh-secret-456" {
		t.Fatalf("unexpected webhook secret: %q err=%v", sec, err)
	}
	if !rule.AllowsBranch("main") || rule.AllowsBranch("feature/x") {
		t.Fatalf("branch filter mismatch")
	}
	if _, ok := cfg.MatchProject("gitlab-ci", "github.com/team/order"); ok {
		t.Fatalf("source mismatch should not match")
	}
	if _, ok := cfg.MatchProject("github-actions", "github.com/evil/repo"); ok {
		t.Fatalf("unmapped repo should not match")
	}
}

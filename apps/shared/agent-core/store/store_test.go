package store

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"sync/atomic"
	"testing"

	"github.com/cheeseim/agent-core/acp"
)

func TestStoreCRUDAndResetAllowlist(t *testing.T) {
	dir := t.TempDir()
	s, err := Open(dir)
	if err != nil {
		t.Fatalf("Open failed: %v", err)
	}
	defer func() { _ = s.Close() }()

	// 文件权限 0600
	fi, err := os.Stat(s.Path())
	if err != nil {
		t.Fatalf("stat db failed: %v", err)
	}
	if perm := fi.Mode().Perm(); perm != 0o600 {
		t.Fatalf("expected db perm 0600, got %o", perm)
	}

	ctx := context.Background()
	p, err := s.UpsertProfile(ctx, AgentProfile{
		BotUserID:   "bot-agy",
		Name:        "Antigravity",
		Engine:      acp.EngineAgy,
		DefaultMode: PermissionAsk,
		OwnerUserID: "u-1",
		Enabled:     true,
	})
	if err != nil {
		t.Fatalf("UpsertProfile failed: %v", err)
	}
	if p.Engine != acp.EngineAgy || !p.Enabled {
		t.Fatalf("unexpected profile: %+v", p)
	}

	th, err := s.UpsertThread(ctx, AgentThread{
		ConversationID:   "g:1001",
		Title:            "Demo Thread",
		RepoRoot:         "/tmp/repo",
		ActiveAgentID:    "bot-agy",
		ACPSessionID:     "sess-abc",
		PermissionMode:   PermissionAsk,
		UseWorktree:      true,
		IsPersonalThread: true,
		OwnerUserID:      "u-1",
	})
	if err != nil {
		t.Fatalf("UpsertThread failed: %v", err)
	}
	if th.ACPSessionID != "sess-abc" {
		t.Fatalf("unexpected thread: %+v", th)
	}

	if err := s.AllowToolForSession(ctx, "g:1001", "edit"); err != nil {
		t.Fatalf("AllowToolForSession failed: %v", err)
	}
	allowed, err := s.IsToolAllowedForSession(ctx, "g:1001", "edit")
	if err != nil || !allowed {
		t.Fatalf("expected edit allowed, got %v err=%v", allowed, err)
	}

	if err := s.ResetThreadSession(ctx, "g:1001"); err != nil {
		t.Fatalf("ResetThreadSession failed: %v", err)
	}
	th2, err := s.GetThread(ctx, "g:1001")
	if err != nil {
		t.Fatalf("GetThread failed: %v", err)
	}
	if th2.ACPSessionID != "" {
		t.Fatalf("expected empty acpSessionId after reset, got %q", th2.ACPSessionID)
	}
	allowed, err = s.IsToolAllowedForSession(ctx, "g:1001", "edit")
	if err != nil || allowed {
		t.Fatalf("expected allowlist cleared after reset, got %v err=%v", allowed, err)
	}

	if err := s.UpsertTurnLedger(ctx, TurnLedger{
		TaskID:         "task-1",
		ConversationID: "g:1001",
		AgentID:        "bot-agy",
		Status:         "running",
		Prompt:         "hi",
	}); err != nil {
		t.Fatalf("UpsertTurnLedger failed: %v", err)
	}
	l, err := s.GetTurnLedger(ctx, "task-1")
	if err != nil || l.Status != "running" {
		t.Fatalf("unexpected turn ledger: %+v err=%v", l, err)
	}
}

func TestRuntimeTakeoverCallsYield(t *testing.T) {
	dir := t.TempDir()
	var yieldCalled atomic.Bool
	var authHeader string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost && r.URL.Path == "/v1/runtime/yield" {
			authHeader = r.Header.Get("Authorization")
			yieldCalled.Store(true)
			_ = RemoveRuntimeInfoIfOwner(dir, 999999)
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()

	u, _ := url.Parse(srv.URL)
	if err := WriteRuntimeInfo(dir, RuntimeInfo{
		PID:       999999,
		HostKind:  HostCheeseAgentD,
		Addr:      u.Host,
		AuthToken: "tok-old",
	}); err != nil {
		t.Fatalf("WriteRuntimeInfo failed: %v", err)
	}

	fi, err := os.Stat(RuntimeFilePath(dir))
	if err != nil {
		t.Fatalf("stat runtime.json failed: %v", err)
	}
	if perm := fi.Mode().Perm(); perm != 0o600 {
		t.Fatalf("expected runtime.json perm 0600, got %o", perm)
	}

	err = AcquireOrTakeover(context.Background(), dir, RuntimeInfo{
		PID:       os.Getpid(),
		HostKind:  HostCheeseDesk,
		Addr:      "127.0.0.1:12345",
		AuthToken: "tok-new",
	})
	if err != nil {
		t.Fatalf("AcquireOrTakeover failed: %v", err)
	}
	if !yieldCalled.Load() {
		t.Fatalf("expected yield endpoint to be called")
	}
	if authHeader != "Bearer tok-old" {
		t.Fatalf("unexpected auth header: %q", authHeader)
	}

	cur, err := ReadRuntimeInfo(dir)
	if err != nil {
		t.Fatalf("ReadRuntimeInfo failed: %v", err)
	}
	if cur.HostKind != HostCheeseDesk || cur.PID != os.Getpid() {
		t.Fatalf("unexpected runtime info after takeover: %+v", cur)
	}
}

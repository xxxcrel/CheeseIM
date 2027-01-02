package agent

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/cheeseim/cheesebot/internal/config"
	"github.com/cheeseim/cheesebot/internal/protocol"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

type fakeSender struct {
	mu   sync.Mutex
	sent []sentRecord
}

type sentRecord struct {
	clientMsgID string
	convID      string
	text        string
}

func (f *fakeSender) SendConversationText(_ context.Context, clientMsgID, convID, text string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, sentRecord{clientMsgID: clientMsgID, convID: convID, text: text})
	return nil
}

func (f *fakeSender) list() []sentRecord {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]sentRecord, len(f.sent))
	copy(out, f.sent)
	return out
}

type stubRunner struct {
	fn func(ctx context.Context, req TaskRequest) (TaskResult, error)
}

func (s *stubRunner) Name() string { return "stub" }
func (s *stubRunner) Run(ctx context.Context, req TaskRequest) (TaskResult, error) {
	return s.fn(ctx, req)
}

func TestTaskLedgerPersistenceApprovalAndRecovery(t *testing.T) {
	dir := t.TempDir()
	ledgerPath := filepath.Join(dir, "ledger.json")
	ledger, err := OpenTaskLedger(ledgerPath)
	if err != nil {
		t.Fatalf("open ledger: %v", err)
	}

	rec, created, err := ledger.CreateOrGet("srv_1", "g:g1", "u_member", "fix test", "err log", ModeProposeDiff)
	if err != nil || !created {
		t.Fatalf("expected new task, created=%v err=%v", created, err)
	}
	dup, created2, err := ledger.CreateOrGet("srv_1", "g:g1", "u_member", "fix test", "", ModeProposeDiff)
	if err != nil || created2 || dup.TaskID != rec.TaskID {
		t.Fatalf("expected idempotent dedup, got created=%v id=%s", created2, dup.TaskID)
	}

	pending, err := ledger.RequestApproval(rec.TaskID, "approval", "propose patch", 5*time.Minute)
	if err != nil || pending.ApprovalNonce == "" {
		t.Fatalf("request approval failed: %v", err)
	}

	// Non-owner cannot approve.
	if _, err := ledger.ConsumeApproval(rec.TaskID, pending.ApprovalNonce, "u_member", "u_owner", true, time.Now()); err == nil {
		t.Fatal("expected non-owner approval to fail")
	}
	// Wrong nonce fails.
	if _, err := ledger.ConsumeApproval(rec.TaskID, "n_wrong", "u_owner", "u_owner", true, time.Now()); err == nil {
		t.Fatal("expected wrong nonce to fail")
	}
	// Owner with valid nonce succeeds and consumes nonce.
	approved, err := ledger.ConsumeApproval(rec.TaskID, pending.ApprovalNonce, "u_owner", "u_owner", true, time.Now())
	if err != nil || approved.Status != protocol.AgentTaskStatusRunning {
		t.Fatalf("expected approved running task, got %+v err=%v", approved, err)
	}
	// Replay of same nonce fails.
	if _, err := ledger.ConsumeApproval(rec.TaskID, pending.ApprovalNonce, "u_owner", "u_owner", true, time.Now()); err == nil {
		t.Fatal("expected replay of consumed nonce to fail")
	}

	// Re-open ledger simulates daemon restart: RUNNING task recovers as FAILED(runner_restarted).
	reopened, err := OpenTaskLedger(ledgerPath)
	if err != nil {
		t.Fatalf("reopen ledger: %v", err)
	}
	recovered, err := reopened.RecoverOnStartup()
	if err != nil || len(recovered) != 1 || recovered[0].Status != protocol.AgentTaskStatusFailed || recovered[0].Error != "runner_restarted" {
		t.Fatalf("unexpected recovery result: %+v err=%v", recovered, err)
	}
}

func TestOpenAICompatRunnerAndRedaction(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer test-secret-key" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]string{"content": "- 根因: 连接超时\n- 泄露示例: sk-1234567890abcdef12345"}},
			},
			"usage": map[string]int{"total_tokens": 128},
		})
	}))
	defer srv.Close()
	t.Setenv("TEST_AGENT_API_KEY", "test-secret-key")

	runner := &OpenAICompatRunner{
		BaseURL:    srv.URL,
		APIKeyEnv:  "TEST_AGENT_API_KEY",
		Model:      "gpt-4o-mini",
		HTTPClient: srv.Client(),
	}
	res, err := runner.Run(context.Background(), TaskRequest{
		Prompt:     "分析原因",
		QuotedText: "timeout at handler.go:42",
	})
	if err != nil {
		t.Fatalf("runner error: %v", err)
	}
	if strings.Contains(res.Summary, "sk-1234567890abcdef12345") || !strings.Contains(res.Summary, "[REDACTED]") {
		t.Fatalf("expected secret redaction, got %q", res.Summary)
	}
	if res.TokensUsed != 128 {
		t.Fatalf("expected 128 tokens, got %d", res.TokensUsed)
	}
}

func TestOrchestratorStagesAndMaxHops(t *testing.T) {
	var seenStages []string
	runner := &stubRunner{
		fn: func(_ context.Context, req TaskRequest) (TaskResult, error) {
			seenStages = append(seenStages, req.Stage)
			return TaskResult{Summary: "out-" + req.Stage, TokensUsed: 10, Model: "test"}, nil
		},
	}
	orch := NewOrchestrator([]config.AgentStageConfig{
		{Name: "plan", Role: "Planner"},
		{Name: "code", Role: "Coder"},
		{Name: "review", Role: "Reviewer"},
	}, 5, runner)

	var callbacks []string
	res, err := orch.RunPipeline(context.Background(), TaskRecord{TaskID: "t_1", Prompt: "fix bug"}, func(stage, _ string) {
		callbacks = append(callbacks, stage)
	})
	if err != nil {
		t.Fatalf("pipeline failed: %v", err)
	}
	if strings.Join(seenStages, ",") != "plan,code,review" {
		t.Fatalf("unexpected stages: %v", seenStages)
	}
	if strings.Join(callbacks, ",") != "plan,code" {
		t.Fatalf("unexpected intermediate callbacks: %v", callbacks)
	}
	if res.TokensUsed != 30 {
		t.Fatalf("expected 30 total tokens, got %d", res.TokensUsed)
	}

	// Hard max_hops cap blocks runaway pipeline.
	capped := NewOrchestrator([]config.AgentStageConfig{
		{Name: "s1", Role: "A"},
		{Name: "s2", Role: "B"},
	}, 1, runner)
	if _, err := capped.RunPipeline(context.Background(), TaskRecord{TaskID: "t_2", Prompt: "hi"}, nil); err == nil {
		t.Fatal("expected max_hops error")
	}
}

func TestWorkerApprovalFlowAndPauseControl(t *testing.T) {
	ledger, err := OpenTaskLedger("")
	if err != nil {
		t.Fatalf("open ledger: %v", err)
	}
	snd := &fakeSender{}
	doneCh := make(chan struct{}, 1)
	runner := &stubRunner{
		fn: func(_ context.Context, req TaskRequest) (TaskResult, error) {
			defer func() { doneCh <- struct{}{} }()
			return TaskResult{Summary: "- 已分析: " + req.Prompt + " | quote=" + req.QuotedText, Model: "stub"}, nil
		},
	}
	worker := NewWorker(config.AgentConfig{
		Enabled:          true,
		OwnerUserID:      "u_owner",
		MentionPrefix:    "@Agent",
		AllowedGroupIDs:  []string{"g1"},
		Mode:             ModeProposeDiff,
		RateLimitPerHour: 5,
		MaxDurationSec:   10,
	}, "agent_bot", ledger, runner, snd, nil)

	// Record a prior message to be quoted.
	worker.HandleIncoming(context.Background(), "g:g1", &types.Message{
		ServerMsgID: "srv_ci_1",
		GroupID:     "g1",
		SenderID:    "ci_bot",
		Content:     []byte("CI failed at TestOrder"),
	})

	// Non-owner triggers propose_diff -> enters WAITING_APPROVAL with cmd: buttons.
	worker.HandleIncoming(context.Background(), "g:g1", &types.Message{
		ServerMsgID: "srv_req_1",
		GroupID:     "g1",
		SenderID:    "u_member",
		Content:     []byte("@Agent 分析并给修复方案"),
		Attributes:  map[string]string{"replyToMsgId": "srv_ci_1"},
	})

	sent := snd.list()
	if len(sent) != 1 {
		t.Fatalf("expected 1 approval card, got %d", len(sent))
	}
	card, err := protocol.ParseCardMessage(sent[0].text)
	if err != nil {
		t.Fatalf("parse approval card: %v", err)
	}
	if card.Status != protocol.AgentTaskStatusWaitingApproval || len(card.Actions) != 2 {
		t.Fatalf("unexpected approval card: %+v", card)
	}
	approveCmd := strings.TrimPrefix(card.Actions[0].URL, protocol.CardCommandPrefix)

	// Owner clicks approve -> executes task with quoted CI context.
	worker.HandleIncoming(context.Background(), "g:g1", &types.Message{
		ServerMsgID: "srv_apv_1",
		GroupID:     "g1",
		SenderID:    "u_owner",
		Content:     []byte(approveCmd),
	})

	select {
	case <-doneCh:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for approved task execution")
	}

	// Owner pauses sharing -> subsequent member message is blocked.
	worker.HandleIncoming(context.Background(), "g:g1", &types.Message{
		ServerMsgID: "srv_pause_1",
		GroupID:     "g1",
		SenderID:    "u_owner",
		Content:     []byte("/agent pause"),
	})
	if !ledger.IsPaused("g:g1") {
		t.Fatal("expected group g:g1 to be paused")
	}
}

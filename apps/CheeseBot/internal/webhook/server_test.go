package webhook

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"github.com/cheeseim/cheesebot/internal/config"
	"github.com/cheeseim/cheesebot/internal/dedup"
	"github.com/cheeseim/cheesebot/internal/protocol"
)

type sentMessage struct {
	ClientMsgID string
	GroupID     string
	Text        string
}

type fakeSender struct {
	mu   sync.Mutex
	msgs []sentMessage
}

func (f *fakeSender) SendGroupText(_ context.Context, clientMsgID, groupID, text string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.msgs = append(f.msgs, sentMessage{
		ClientMsgID: clientMsgID,
		GroupID:     groupID,
		Text:        text,
	})
	return nil
}

func (f *fakeSender) Close() error { return nil }

func signHMACSHA256(secret string, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil))
}

func newTestServer(t *testing.T) (*Server, *fakeSender, *dedup.Store) {
	t.Helper()
	t.Setenv("GH_SECRET", "gh-secret-1")
	t.Setenv("GL_TOKEN", "gl-token-1")
	t.Setenv("GT_SECRET", "gt-secret-1")

	cfg := &config.Config{
		IM: config.IMConfig{
			APIBaseURL:  "https://im.example.com",
			TCPAddr:     "im.example.com:8088",
			BotTokenEnv: "BOT_TOKEN",
		},
		Projects: []config.ProjectRule{
			{
				Repo:             "github.com/team/order",
				GroupID:          "10001",
				Sources:          []string{protocol.SourceGitHubActions},
				WebhookSecretEnv: "GH_SECRET",
				TrustedDomains:   []string{"github.com"},
				AllowedBranches:  []string{"main"},
			},
			{
				Repo:             "gitlab.internal/team/order",
				GroupID:          "10002",
				Sources:          []string{protocol.SourceGitLabCI},
				WebhookSecretEnv: "GL_TOKEN",
				TrustedDomains:   []string{"gitlab.internal"},
			},
			{
				Repo:             "gitea.internal/team/order",
				GroupID:          "10003",
				Sources:          []string{protocol.SourceGiteaActions},
				WebhookSecretEnv: "GT_SECRET",
				TrustedDomains:   []string{"gitea.internal"},
			},
		},
	}
	store, err := dedup.Open("")
	if err != nil {
		t.Fatalf("open memory store: %v", err)
	}
	snd := &fakeSender{}
	return NewServer(cfg, store, snd, nil), snd, store
}

func postGitHub(srv *Server, body []byte, sigHeader string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, "/webhooks/github", bytes.NewReader(body))
	if sigHeader != "" {
		req.Header.Set("X-Hub-Signature-256", sigHeader)
	}
	rec := httptest.NewRecorder()
	srv.ServeHTTP(rec, req)
	return rec
}

func githubBody(repoFullName string, runID, runNumber int64, status, conclusion, htmlURL string) []byte {
	return []byte(fmt.Sprintf(`{
  "action": "completed",
  "group_id": "99999-spoofed",
  "repository": {
    "full_name": %q,
    "html_url": "https://github.com/%s"
  },
  "workflow_run": {
    "id": %d,
    "run_number": %d,
    "name": "build-81",
    "status": %q,
    "conclusion": %q,
    "head_branch": "main",
    "head_sha": "0123456789abcdef0123456789abcdef01234567",
    "html_url": %q
  }
}`, repoFullName, repoFullName, runID, runNumber, status, conclusion, htmlURL))
}

func TestWebhookSection81SequenceAndSecurity(t *testing.T) {
	srv, snd, store := newTestServer(t)

	// 1. version=4 failed 连续投递 3 次 -> 仅发送 1 条
	v4 := githubBody("team/order", 81, 4, "completed", "failure", "https://github.com/team/order/actions/runs/81")
	sig4 := "sha256=" + signHMACSHA256("gh-secret-1", v4)
	for range 3 {
		rec := postGitHub(srv, v4, sig4)
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d body=%s", rec.Code, rec.Body.String())
		}
	}
	if len(snd.msgs) != 1 {
		t.Fatalf("expected 1 message after 3 deliveries, got %d", len(snd.msgs))
	}
	if snd.msgs[0].GroupID != "10001" {
		t.Fatalf("expected static whitelist group 10001 (ignore spoofed group_id), got %q", snd.msgs[0].GroupID)
	}
	parsedV4, err := protocol.ParseCIEvent(snd.msgs[0].Text)
	if err != nil {
		t.Fatalf("parse sent v4: %v", err)
	}
	if parsedV4.Status != protocol.StatusFailed || parsedV4.Version != 4 {
		t.Fatalf("unexpected parsed v4: %+v", parsedV4)
	}

	// 2. version=5 succeeded -> 自动映射为 recovered 且 clientMsgId 不同
	v5 := githubBody("team/order", 82, 5, "completed", "success", "https://github.com/team/order/actions/runs/82")
	rec := postGitHub(srv, v5, "sha256="+signHMACSHA256("gh-secret-1", v5))
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for v5, got %d", rec.Code)
	}
	if len(snd.msgs) != 2 {
		t.Fatalf("expected 2 messages, got %d", len(snd.msgs))
	}
	if snd.msgs[1].ClientMsgID == snd.msgs[0].ClientMsgID {
		t.Fatalf("expected distinct clientMsgId for recovered v5")
	}
	parsedV5, err := protocol.ParseCIEvent(snd.msgs[1].Text)
	if err != nil {
		t.Fatalf("parse sent v5: %v", err)
	}
	if parsedV5.Status != protocol.StatusRecovered || parsedV5.Version != 5 {
		t.Fatalf("expected recovered v5, got %+v", parsedV5)
	}

	// 3. 迟到 version=3 running -> 独立 clientMsgId 发送，但不回退最新状态
	v3 := githubBody("team/order", 80, 3, "in_progress", "", "https://github.com/team/order/actions/runs/80")
	rec = postGitHub(srv, v3, "sha256="+signHMACSHA256("gh-secret-1", v3))
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for late v3, got %d", rec.Code)
	}
	if len(snd.msgs) != 3 {
		t.Fatalf("expected 3 messages, got %d", len(snd.msgs))
	}
	if snd.msgs[2].ClientMsgID == snd.msgs[0].ClientMsgID || snd.msgs[2].ClientMsgID == snd.msgs[1].ClientMsgID {
		t.Fatalf("expected distinct clientMsgId for late v3")
	}
	latest, ok := store.LatestState("github.com/team/order", "build-81")
	if !ok || latest.Version != 5 || latest.Status != protocol.StatusRecovered {
		t.Fatalf("latest state should stay v5 recovered, got ok=%v %+v", ok, latest)
	}

	// 4. 非法签名 -> 401 且零发送
	badSigRec := postGitHub(srv, v4, "sha256=deadbeef")
	if badSigRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for bad signature, got %d", badSigRec.Code)
	}

	// 5. 未登记仓库 -> 403 且零发送
	unmapped := githubBody("evil/other", 99, 1, "completed", "failure", "https://github.com/evil/other/actions/runs/99")
	unmappedRec := postGitHub(srv, unmapped, "sha256="+signHMACSHA256("gh-secret-1", unmapped))
	if unmappedRec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for unmapped repo, got %d", unmappedRec.Code)
	}

	if len(snd.msgs) != 3 {
		t.Fatalf("rejected webhooks must not send, got %d total sends", len(snd.msgs))
	}
}

func TestGitLabAndGiteaWebhooks(t *testing.T) {
	srv, snd, _ := newTestServer(t)

	// GitLab pipeline
	glBody := []byte(`{
  "object_kind": "pipeline",
  "project": {
    "path_with_namespace": "team/order",
    "web_url": "https://gitlab.internal/team/order"
  },
  "object_attributes": {
    "id": 301,
    "status": "failed",
    "ref": "main",
    "sha": "0123456789abcdef0123456789abcdef01234567",
    "duration": 95,
    "url": "https://gitlab.internal/team/order/-/pipelines/301"
  }
}`)
	reqBad := httptest.NewRequest(http.MethodPost, "/webhooks/gitlab", bytes.NewReader(glBody))
	reqBad.Header.Set("X-Gitlab-Token", "wrong")
	recBad := httptest.NewRecorder()
	srv.ServeHTTP(recBad, reqBad)
	if recBad.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for bad gitlab token, got %d", recBad.Code)
	}

	reqGL := httptest.NewRequest(http.MethodPost, "/webhooks/gitlab", bytes.NewReader(glBody))
	reqGL.Header.Set("X-Gitlab-Token", "gl-token-1")
	recGL := httptest.NewRecorder()
	srv.ServeHTTP(recGL, reqGL)
	if recGL.Code != http.StatusOK {
		t.Fatalf("expected 200 for gitlab webhook, got %d body=%s", recGL.Code, recGL.Body.String())
	}

	// Gitea workflow_run with untrusted callback URL (must be stripped, still send)
	gtBody := []byte(`{
  "action": "completed",
  "repository": {
    "full_name": "team/order",
    "html_url": "https://gitea.internal/team/order"
  },
  "workflow_run": {
    "id": 501,
    "run_number": 9,
    "name": "ci",
    "status": "completed",
    "conclusion": "success",
    "head_branch": "main",
    "head_sha": "0123456789abcdef0123456789abcdef01234567",
    "html_url": "https://evil.example/phish"
  }
}`)
	reqGT := httptest.NewRequest(http.MethodPost, "/webhooks/gitea", bytes.NewReader(gtBody))
	reqGT.Header.Set("X-Gitea-Signature", signHMACSHA256("gt-secret-1", gtBody))
	recGT := httptest.NewRecorder()
	srv.ServeHTTP(recGT, reqGT)
	if recGT.Code != http.StatusOK {
		t.Fatalf("expected 200 for gitea webhook, got %d body=%s", recGT.Code, recGT.Body.String())
	}

	if len(snd.msgs) != 2 {
		t.Fatalf("expected 2 sent messages, got %d", len(snd.msgs))
	}
	if snd.msgs[0].GroupID != "10002" {
		t.Fatalf("expected gitlab group 10002, got %s", snd.msgs[0].GroupID)
	}
	parsedGL, err := protocol.ParseCIEvent(snd.msgs[0].Text)
	if err != nil || parsedGL.Source != protocol.SourceGitLabCI || parsedGL.Duration != "1m35s" {
		t.Fatalf("unexpected gitlab parsed event: %+v err=%v", parsedGL, err)
	}

	if snd.msgs[1].GroupID != "10003" {
		t.Fatalf("expected gitea group 10003, got %s", snd.msgs[1].GroupID)
	}
	parsedGT, err := protocol.ParseCIEvent(snd.msgs[1].Text)
	if err != nil || parsedGT.Source != protocol.SourceGiteaActions || parsedGT.URL != "" {
		t.Fatalf("expected untrusted gitea url to be dropped, got %+v err=%v", parsedGT, err)
	}
}

package webhook

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"

	"github.com/cheeseim/cheesebot/internal/config"
	"github.com/cheeseim/cheesebot/internal/dedup"
	"github.com/cheeseim/cheesebot/internal/protocol"
	"github.com/cheeseim/cheesebot/internal/sender"
)

const maxWebhookBodyBytes = 1 << 20 // 1 MiB

// Server 暴露 CI Webhook HTTP 入口，严格依据静态白名单与验签结果路由至群聊。
type Server struct {
	cfg    *config.Config
	store  *dedup.Store
	sender sender.Sender
	logger *slog.Logger
	mux    *http.ServeMux
}

// NewServer 创建 Webhook HTTP 服务处理器。
func NewServer(cfg *config.Config, store *dedup.Store, snd sender.Sender, logger *slog.Logger) *Server {
	if logger == nil {
		logger = slog.Default()
	}
	s := &Server{
		cfg:    cfg,
		store:  store,
		sender: snd,
		logger: logger,
		mux:    http.NewServeMux(),
	}
	s.mux.HandleFunc("GET /healthz", s.handleHealthz)
	s.mux.HandleFunc("POST /webhooks/github", s.handleGitHub)
	s.mux.HandleFunc("POST /webhooks/gitlab", s.handleGitLab)
	s.mux.HandleFunc("POST /webhooks/gitea", s.handleGitea)
	return s
}

// ServeHTTP 实现 http.Handler 接口。
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mux.ServeHTTP(w, r)
}

func (s *Server) handleHealthz(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) handleGitHub(w http.ResponseWriter, r *http.Request) {
	s.processWebhook(w, r, protocol.SourceGitHubActions, ParseGitHubRepo, func(secret string, body []byte) bool {
		return VerifyGitHubSignature(secret, r.Header.Get("X-Hub-Signature-256"), body)
	}, ParseGitHubWorkflowRun)
}

func (s *Server) handleGitLab(w http.ResponseWriter, r *http.Request) {
	s.processWebhook(w, r, protocol.SourceGitLabCI, ParseGitLabRepo, func(secret string, _ []byte) bool {
		return VerifyGitLabToken(secret, r.Header.Get("X-Gitlab-Token"))
	}, ParseGitLabPipeline)
}

func (s *Server) handleGitea(w http.ResponseWriter, r *http.Request) {
	s.processWebhook(w, r, protocol.SourceGiteaActions, ParseGiteaRepo, func(secret string, body []byte) bool {
		return VerifyGiteaSignature(secret, r.Header.Get("X-Gitea-Signature"), body)
	}, ParseGiteaWorkflowRun)
}

func (s *Server) processWebhook(
	w http.ResponseWriter,
	r *http.Request,
	source string,
	extractRepo func([]byte) (string, error),
	verify func(secret string, body []byte) bool,
	parseEvent func([]byte) (protocol.CIEvent, error),
) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxWebhookBodyBytes))
	if err != nil {
		writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": "request body too large"})
		return
	}

	repo, err := extractRepo(body)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}

	rule, ok := s.cfg.MatchProject(source, repo)
	if !ok {
		s.logger.Warn("webhook rejected: unmapped repo", "source", source, "repo", repo)
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "repository not allowed"})
		return
	}

	secret, err := rule.WebhookSecret()
	if err != nil || !verify(secret, body) {
		s.logger.Warn("webhook rejected: invalid signature", "source", source, "repo", repo)
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "invalid webhook signature"})
		return
	}

	ev, err := parseEvent(body)
	if errors.Is(err, ErrIgnoredEvent) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ignored"})
		return
	}
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}

	if !rule.AllowsBranch(ev.Branch) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "branch_filtered"})
		return
	}

	if ev.URL != "" {
		if err := protocol.ValidateURL(ev.URL, rule.TrustedDomains); err != nil {
			s.logger.Warn("webhook dropped untrusted url", "source", source, "repo", repo, "reason", err.Error())
			ev.URL = ""
		}
	}

	prepared, clientMsgID, shouldSend := s.store.PrepareEvent(ev)
	if !shouldSend {
		writeJSON(w, http.StatusOK, map[string]string{
			"status":        "duplicate",
			"client_msg_id": clientMsgID,
		})
		return
	}

	payload, err := protocol.FormatCIEvent(prepared)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}

	if err := s.sender.SendGroupText(r.Context(), clientMsgID, rule.GroupID, payload); err != nil {
		s.logger.Error("webhook send failed", "source", source, "repo", repo, "client_msg_id", clientMsgID, "err", err)
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": "failed to send message"})
		return
	}

	if err := s.store.MarkSent(prepared, clientMsgID); err != nil {
		s.logger.Error("webhook persist state failed", "client_msg_id", clientMsgID, "err", err)
	}

	writeJSON(w, http.StatusOK, map[string]string{
		"status":        "sent",
		"client_msg_id": clientMsgID,
		"event_status":  prepared.Status,
	})
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

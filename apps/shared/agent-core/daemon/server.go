package daemon

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/cheeseim/agent-core/acp"
	"github.com/cheeseim/agent-core/store"
	"github.com/cheeseim/agent-core/worktree"
	"github.com/coder/websocket"
)

const imRunningThrottleInterval = 3 * time.Second

type activeTurn struct {
	taskID         string
	conversationID string
	sessionID      string
	runner         ACPSessionRunner
	cancel         context.CancelFunc
}

// Server 为本机环回 HTTP + WebSocket 控制面（供 CheeseDesk 与 CheeseCode 共用）。
type Server struct {
	cfg      Config
	store    *store.Store
	worktree *worktree.Manager
	hub      *eventHub
	perms    *permissionRegistry

	listener net.Listener
	httpSrv  *http.Server
	addr     string
	token    string
	hostKind store.HostKind

	mu          sync.Mutex
	activeTurns map[string]*activeTurn
	imBridge    IMBridge

	yielding atomic.Bool
	stopOnce sync.Once
	doneCh   chan struct{}
}

// NewServer 初始化本地控制面实例。
func NewServer(cfg Config) (*Server, error) {
	if cfg.HostKind == "" {
		cfg.HostKind = store.HostCheeseAgentD
	}
	if strings.TrimSpace(cfg.DataDir) == "" {
		dir, err := store.DefaultDataDir()
		if err != nil {
			return nil, err
		}
		cfg.DataDir = dir
	}
	if strings.TrimSpace(cfg.ListenAddr) == "" {
		cfg.ListenAddr = "127.0.0.1:0"
	}
	if strings.TrimSpace(cfg.AuthToken) == "" {
		tok, err := randomHex(24)
		if err != nil {
			return nil, fmt.Errorf("generate auth token: %w", err)
		}
		cfg.AuthToken = tok
	}
	if cfg.EngineDetector == nil {
		cfg.EngineDetector = acp.DetectEngines
	}
	if cfg.ACPFactory == nil {
		cfg.ACPFactory = defaultACPFactory
	}

	st, err := store.Open(cfg.DataDir)
	if err != nil {
		return nil, err
	}
	wt, err := worktree.NewManager(cfg.WorktreesDir)
	if err != nil {
		_ = st.Close()
		return nil, err
	}

	return &Server{
		cfg:         cfg,
		store:       st,
		worktree:    wt,
		hub:         newEventHub(),
		perms:       newPermissionRegistry(),
		token:       cfg.AuthToken,
		hostKind:    cfg.HostKind,
		activeTurns: make(map[string]*activeTurn),
		imBridge:    cfg.IMBridge,
		doneCh:      make(chan struct{}),
	}, nil
}

// Start 启动环回监听、接管 runtime.json 并开始服务。
func (s *Server) Start(ctx context.Context) error {
	ln, err := net.Listen("tcp", s.cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("listen %s: %w", s.cfg.ListenAddr, err)
	}
	s.listener = ln
	s.addr = ln.Addr().String()

	if err := store.AcquireOrTakeover(ctx, s.cfg.DataDir, store.RuntimeInfo{
		PID:       os.Getpid(),
		HostKind:  s.hostKind,
		Addr:      s.addr,
		AuthToken: s.token,
	}); err != nil {
		_ = ln.Close()
		return err
	}

	mux := s.buildMux()
	s.httpSrv = &http.Server{
		Handler:           s.authAndOriginMiddleware(mux),
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		_ = s.httpSrv.Serve(ln)
	}()
	return nil
}

// Addr 返回实际监听地址（如 127.0.0.1:54321）。
func (s *Server) Addr() string {
	return s.addr
}

// AuthToken 返回当前实例的 Bearer 鉴权令牌。
func (s *Server) AuthToken() string {
	return s.token
}

// Done 在服务器完成优雅退出后关闭。
func (s *Server) Done() <-chan struct{} {
	return s.doneCh
}

// SetIMBridge 允许宿主在启动后挂载或替换 CheeseIM 桥接器。
func (s *Server) SetIMBridge(bridge IMBridge) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.imBridge = bridge
}

// Yield 通知当前守护进程停止 Bot 长连接、广播 runtime_yielding 并优雅退出。
func (s *Server) Yield(ctx context.Context) {
	s.stopOnce.Do(func() {
		s.yielding.Store(true)
		s.hub.broadcast(EventRuntimeYielding, "", "", map[string]any{
			"hostKind": s.hostKind,
			"pid":      os.Getpid(),
		})

		s.mu.Lock()
		bridge := s.imBridge
		s.imBridge = nil
		turns := make([]*activeTurn, 0, len(s.activeTurns))
		for _, t := range s.activeTurns {
			turns = append(turns, t)
		}
		s.mu.Unlock()

		for _, t := range turns {
			if t.runner != nil && t.sessionID != "" {
				_ = t.runner.Cancel(t.sessionID)
			}
			t.cancel()
		}
		if bridge != nil {
			_ = bridge.Stop(ctx)
		}

		// 给 WS 客户端留出短暂窗口接收 runtime_yielding 事件。
		time.Sleep(50 * time.Millisecond)

		shutdownCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
		defer cancel()
		if s.httpSrv != nil {
			_ = s.httpSrv.Shutdown(shutdownCtx)
		}
		_ = store.RemoveRuntimeInfoIfOwner(s.cfg.DataDir, os.Getpid())
		_ = s.store.Close()
		close(s.doneCh)

		if s.cfg.OnYieldComplete != nil {
			go s.cfg.OnYieldComplete()
		}
	})
}

// Close 关闭服务器并释放资源。
func (s *Server) Close() error {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	s.Yield(ctx)
	return nil
}

// ResolvePermissionByCommand 供 IM 指令 `/agent perm <taskId> <nonce> once|session|deny` 调用。
func (s *Server) ResolvePermissionByCommand(nonce string, decision acp.PermissionDecision, actorUserID string, isOwner bool) error {
	p, err := s.perms.resolve(nonce, decision, actorUserID, isOwner)
	if err != nil {
		return err
	}
	if decision == acp.DecisionSession {
		_ = s.store.AllowToolForSession(context.Background(), p.conversationID, p.toolKind)
	}
	s.hub.broadcast(EventPermissionResolved, p.conversationID, p.taskID, map[string]any{
		"nonce":       p.nonce,
		"decision":    decision,
		"actorUserId": actorUserID,
	})
	return nil
}

func (s *Server) buildMux() *http.ServeMux {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", s.handleHealth)
	mux.HandleFunc("GET /v1/agents/detect", s.handleDetectAgents)
	mux.HandleFunc("GET /v1/profiles", s.handleListProfiles)
	mux.HandleFunc("POST /v1/profiles", s.handleUpsertProfile)
	mux.HandleFunc("DELETE /v1/profiles/{botUserId}", s.handleDeleteProfile)

	mux.HandleFunc("GET /v1/threads", s.handleListThreads)
	mux.HandleFunc("POST /v1/threads", s.handleCreateThread)
	mux.HandleFunc("PATCH /v1/threads/{conversationId}", s.handlePatchThread)
	mux.HandleFunc("POST /v1/threads/{conversationId}/reset", s.handleResetThread)
	mux.HandleFunc("POST /v1/threads/{conversationId}/turns", s.handleStartTurn)
	mux.HandleFunc("POST /v1/turns/{taskId}/cancel", s.handleCancelTurn)
	mux.HandleFunc("POST /v1/permissions/{nonce}", s.handleResolvePermission)

	mux.HandleFunc("GET /v1/threads/{conversationId}/diff", s.handleDiff)
	mux.HandleFunc("POST /v1/threads/{conversationId}/commit", s.handleCommit)
	mux.HandleFunc("POST /v1/threads/{conversationId}/merge", s.handleMerge)
	mux.HandleFunc("POST /v1/threads/{conversationId}/cleanup", s.handleCleanup)

	mux.HandleFunc("POST /v1/runtime/yield", s.handleYield)
	mux.HandleFunc("GET /v1/events", s.handleEventsWS)
	return mux
}

func (s *Server) authAndOriginMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !isAllowedOrigin(r.Header.Get("Origin")) {
			writeError(w, http.StatusForbidden, "origin not allowed")
			return
		}
		if !s.isAuthorized(r) {
			writeError(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) isAuthorized(r *http.Request) bool {
	auth := strings.TrimSpace(r.Header.Get("Authorization"))
	if strings.HasPrefix(auth, "Bearer ") {
		tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
		if subtle.ConstantTimeCompare([]byte(tok), []byte(s.token)) == 1 {
			return true
		}
	}
	if r.URL.Path == "/v1/events" {
		tok := strings.TrimSpace(r.URL.Query().Get("token"))
		if subtle.ConstantTimeCompare([]byte(tok), []byte(s.token)) == 1 {
			return true
		}
	}
	return false
}

func isAllowedOrigin(origin string) bool {
	o := strings.TrimSpace(origin)
	if o == "" {
		return true
	}
	u, err := url.Parse(o)
	if err != nil {
		return false
	}
	if u.Scheme == "vscode-webview" || u.Scheme == "wails" {
		return true
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return false
	}
	host := u.Hostname()
	return host == "127.0.0.1" || host == "localhost" || host == "::1"
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	profiles, _ := s.store.ListProfiles(r.Context())
	active := 0
	for _, p := range profiles {
		if p.Enabled {
			active++
		}
	}
	writeJSON(w, http.StatusOK, HealthResponse{
		OK:           !s.yielding.Load(),
		HostKind:     s.hostKind,
		PID:          os.Getpid(),
		Addr:         s.addr,
		ActiveAgents: active,
	})
}

func (s *Server) handleDetectAgents(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.cfg.EngineDetector())
}

func (s *Server) handleListProfiles(w http.ResponseWriter, r *http.Request) {
	profiles, err := s.store.ListProfiles(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, profiles)
}

func (s *Server) handleUpsertProfile(w http.ResponseWriter, r *http.Request) {
	var p store.AgentProfile
	if err := json.NewDecoder(r.Body).Decode(&p); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	saved, err := s.store.UpsertProfile(r.Context(), p)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, saved)
}

func (s *Server) handleDeleteProfile(w http.ResponseWriter, r *http.Request) {
	botID := unescapePathValue(r, "botUserId")
	if err := s.store.DeleteProfile(r.Context(), botID); err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleListThreads(w http.ResponseWriter, r *http.Request) {
	includeArchived := r.URL.Query().Get("includeArchived") == "true"
	threads, err := s.store.ListThreads(r.Context(), includeArchived)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, threads)
}

func (s *Server) handleCreateThread(w http.ResponseWriter, r *http.Request) {
	var req CreateThreadRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	if strings.TrimSpace(req.ConversationID) == "" {
		writeError(w, http.StatusBadRequest, "conversationId is required")
		return
	}
	isPersonal := true
	if req.IsPersonalThread != nil {
		isPersonal = *req.IsPersonalThread
	}
	mode := req.PermissionMode
	if !mode.Valid() {
		mode = store.PermissionAsk
	}

	th := store.AgentThread{
		ConversationID:   req.ConversationID,
		Title:            req.Title,
		RepoRoot:         req.RepoRoot,
		ActiveAgentID:    req.ActiveAgentID,
		PermissionMode:   mode,
		UseWorktree:      req.UseWorktree,
		IsPersonalThread: isPersonal,
		OwnerUserID:      req.OwnerUserID,
	}

	if req.UseWorktree && strings.TrimSpace(req.RepoRoot) != "" {
		wtInfo, err := s.worktree.Create(r.Context(), req.RepoRoot, req.ConversationID, req.Slug)
		if err != nil {
			writeError(w, http.StatusBadRequest, "create worktree failed: "+err.Error())
			return
		}
		th.RepoRoot = wtInfo.RepoRoot
		th.WorktreePath = wtInfo.WorktreePath
		th.BranchName = wtInfo.BranchName
		th.BaseRev = wtInfo.BaseRev
	}

	saved, err := s.store.UpsertThread(r.Context(), th)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if saved.WorktreePath != "" {
		s.hub.broadcast(EventWorktreeChanged, saved.ConversationID, "", map[string]any{
			"worktreePath": saved.WorktreePath,
			"branchName":   saved.BranchName,
			"baseRev":      saved.BaseRev,
		})
	}
	writeJSON(w, http.StatusOK, saved)
}

func (s *Server) handlePatchThread(w http.ResponseWriter, r *http.Request) {
	convID := unescapePathValue(r, "conversationId")
	th, err := s.store.GetThread(r.Context(), convID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, "thread not found")
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	var req PatchThreadRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	if req.Title != nil {
		th.Title = *req.Title
	}
	if req.ActiveAgentID != nil && *req.ActiveAgentID != th.ActiveAgentID {
		th.ActiveAgentID = *req.ActiveAgentID
		// 切换 Agent 后清理旧引擎 sessionId 以便新 Agent 以干净会话启动。
		th.ACPSessionID = ""
	}
	if req.PermissionMode != nil && req.PermissionMode.Valid() {
		th.PermissionMode = *req.PermissionMode
	}
	if req.UseWorktree != nil {
		th.UseWorktree = *req.UseWorktree
	}
	if req.Archived != nil {
		th.Archived = *req.Archived
	}
	saved, err := s.store.UpsertThread(r.Context(), th)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, saved)
}

func (s *Server) handleResetThread(w http.ResponseWriter, r *http.Request) {
	convID := unescapePathValue(r, "conversationId")
	if err := s.store.ResetThreadSession(r.Context(), convID); err != nil {
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, http.StatusNotFound, "thread not found")
			return
		}
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleStartTurn(w http.ResponseWriter, r *http.Request) {
	convID := unescapePathValue(r, "conversationId")
	th, err := s.store.GetThread(r.Context(), convID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, "thread not found")
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	var req StartTurnRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	if strings.TrimSpace(req.Prompt) == "" {
		writeError(w, http.StatusBadRequest, "prompt is required")
		return
	}
	profile, err := s.store.GetProfile(r.Context(), th.ActiveAgentID)
	if err != nil {
		writeError(w, http.StatusBadRequest, "active agent profile not found: "+th.ActiveAgentID)
		return
	}

	taskID, err := randomHex(8)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	taskID = "turn-" + taskID

	_ = s.store.UpsertTurnLedger(r.Context(), store.TurnLedger{
		TaskID:         taskID,
		ConversationID: th.ConversationID,
		AgentID:        profile.BotUserID,
		ACPSessionID:   th.ACPSessionID,
		SenderID:       req.SenderID,
		IsOwner:        req.IsOwner,
		Status:         "running",
		Prompt:         req.Prompt,
		BaseRev:        th.BaseRev,
	})

	turnCtx, cancel := context.WithCancel(context.Background())
	at := &activeTurn{
		taskID:         taskID,
		conversationID: th.ConversationID,
		sessionID:      th.ACPSessionID,
		cancel:         cancel,
	}
	s.mu.Lock()
	s.activeTurns[taskID] = at
	s.mu.Unlock()

	go s.runTurn(turnCtx, at, th, profile, req)

	writeJSON(w, http.StatusAccepted, StartTurnResponse{TaskID: taskID})
}

func (s *Server) runTurn(ctx context.Context, at *activeTurn, th store.AgentThread, profile store.AgentProfile, req StartTurnRequest) {
	defer func() {
		s.mu.Lock()
		delete(s.activeTurns, at.taskID)
		s.mu.Unlock()
		at.cancel()
	}()

	cwd := th.RepoRoot
	if th.UseWorktree && th.WorktreePath != "" {
		cwd = th.WorktreePath
	}

	s.hub.broadcast(EventTurnStarted, th.ConversationID, at.taskID, map[string]any{
		"agentId":   profile.BotUserID,
		"agentName": profile.Name,
		"cwd":       cwd,
	})

	var (
		textBuf      strings.Builder
		steps        []string
		stepsMu      sync.Mutex
		lastIMUpdate time.Time
		imMu         sync.Mutex
	)

	sendThrottledIM := func(summary string) {
		imMu.Lock()
		now := time.Now()
		if !lastIMUpdate.IsZero() && now.Sub(lastIMUpdate) < imRunningThrottleInterval {
			imMu.Unlock()
			return
		}
		lastIMUpdate = now
		imMu.Unlock()
		if br := s.getIMBridge(); br != nil {
			_ = br.SendRunningUpdate(ctx, th.ConversationID, at.taskID, profile.Name, summary)
		}
	}

	onUpdate := func(ev acp.SessionUpdateEvent) {
		switch ev.Type {
		case acp.UpdateAgentMessageChunk:
			if ev.Text != "" {
				stepsMu.Lock()
				textBuf.WriteString(ev.Text)
				stepsMu.Unlock()
				s.hub.broadcast(EventTextDelta, th.ConversationID, at.taskID, map[string]any{
					"text": ev.Text,
				})
			}
		case acp.UpdateAgentThoughtChunk:
			if ev.Text != "" {
				s.hub.broadcast(EventThoughtDelta, th.ConversationID, at.taskID, map[string]any{
					"text": ev.Text,
				})
			}
		case acp.UpdateToolCall, acp.UpdateToolCallUpdate, acp.UpdatePlan:
			label := ev.Title
			if label == "" {
				label = ev.Text
			}
			if label == "" {
				label = string(ev.Type)
			}
			stepsMu.Lock()
			steps = append(steps, label)
			stepsMu.Unlock()
			s.hub.broadcast(EventToolStep, th.ConversationID, at.taskID, map[string]any{
				"toolCallId": ev.ToolCallID,
				"title":      label,
				"kind":       ev.Kind,
				"status":     ev.Status,
			})
			sendThrottledIM(label)
		}
	}

	onPermission := func(pCtx context.Context, permReq acp.PermissionRequest) (acp.PermissionDecision, error) {
		pattern := normalizeToolPattern(permReq)
		mutating := isMutatingTool(permReq)
		inAllowlist, _ := s.store.IsToolAllowedForSession(pCtx, th.ConversationID, pattern)
		action, ownerOnly := evaluatePermissionPolicy(th.PermissionMode, th.IsPersonalThread, req.IsOwner, mutating, inAllowlist)

		switch action {
		case "deny":
			return acp.DecisionDeny, nil
		case "allow":
			return acp.DecisionOnce, nil
		}

		reg, err := s.perms.register(th.ConversationID, at.taskID, pattern, permReq.ToolCall.Title, th.OwnerUserID, ownerOnly)
		if err != nil {
			return acp.DecisionDeny, err
		}
		defer s.perms.remove(reg.nonce)

		s.hub.broadcast(EventPermissionRequest, th.ConversationID, at.taskID, map[string]any{
			"nonce":     reg.nonce,
			"toolKind":  pattern,
			"toolTitle": permReq.ToolCall.Title,
			"ownerOnly": ownerOnly,
			"expiresAt": reg.expiresAt.UnixMilli(),
		})
		if br := s.getIMBridge(); br != nil {
			_ = br.SendPermissionCard(pCtx, th.ConversationID, at.taskID, reg.nonce, permReq.ToolCall.Title, pattern)
		}

		timer := time.NewTimer(time.Until(reg.expiresAt))
		defer timer.Stop()

		select {
		case decision := <-reg.resultCh:
			return decision, nil
		case <-timer.C:
			return acp.DecisionDeny, errors.New("permission request expired")
		case <-pCtx.Done():
			return acp.DecisionDeny, pCtx.Err()
		}
	}

	runner, err := s.cfg.ACPFactory(ctx, profile, cwd, onUpdate, onPermission)
	if err != nil {
		s.finishTurn(th, at.taskID, profile.Name, "", nil, "", "failed", err.Error(), th.ACPSessionID)
		return
	}
	defer func() { _ = runner.Close() }()
	at.runner = runner

	if _, err := runner.Initialize(ctx, "cheeseim-agent-core", "0.1.0"); err != nil {
		s.finishTurn(th, at.taskID, profile.Name, "", nil, "", "failed", err.Error(), th.ACPSessionID)
		return
	}

	sessionID := th.ACPSessionID
	if sessionID != "" {
		if err := runner.LoadSession(ctx, sessionID, cwd); err != nil {
			sessionID = ""
		}
	}
	if sessionID == "" {
		res, err := runner.NewSession(ctx, cwd)
		if err != nil {
			s.finishTurn(th, at.taskID, profile.Name, "", nil, "", "failed", err.Error(), "")
			return
		}
		sessionID = res.SessionID
		th.ACPSessionID = sessionID
		_, _ = s.store.UpsertThread(context.Background(), th)
	}
	at.sessionID = sessionID

	fullPrompt := req.Prompt
	if strings.TrimSpace(req.QuotedText) != "" {
		fullPrompt = "> " + strings.TrimSpace(req.QuotedText) + "\n\n" + req.Prompt
	}

	promptRes, err := runner.Prompt(ctx, sessionID, fullPrompt)
	stepsMu.Lock()
	finalText := textBuf.String()
	finalSteps := append([]string(nil), steps...)
	stepsMu.Unlock()

	diffSummary := ""
	if th.UseWorktree && th.WorktreePath != "" {
		if files, diffErr := s.worktree.DiffNumstat(context.Background(), th.WorktreePath, th.BaseRev); diffErr == nil && len(files) > 0 {
			adds, dels := 0, 0
			for _, f := range files {
				adds += f.Additions
				dels += f.Deletions
			}
			diffSummary = fmt.Sprintf("%d files changed +%d -%d", len(files), adds, dels)
			s.hub.broadcast(EventWorktreeChanged, th.ConversationID, at.taskID, map[string]any{
				"files":       files,
				"diffSummary": diffSummary,
			})
		}
	}

	if err != nil {
		status := "failed"
		if errors.Is(err, context.Canceled) {
			status = "cancelled"
		}
		s.finishTurn(th, at.taskID, profile.Name, finalText, finalSteps, diffSummary, status, err.Error(), sessionID)
		return
	}
	status := "completed"
	if promptRes.StopReason == "cancelled" {
		status = "cancelled"
	}
	s.finishTurn(th, at.taskID, profile.Name, finalText, finalSteps, diffSummary, status, "", sessionID)
}

func (s *Server) finishTurn(th store.AgentThread, taskID, agentName, text string, steps []string, diffSummary, status, errMsg, sessionID string) {
	now := time.Now().UnixMilli()
	_ = s.store.UpsertTurnLedger(context.Background(), store.TurnLedger{
		TaskID:         taskID,
		ConversationID: th.ConversationID,
		AgentID:        th.ActiveAgentID,
		ACPSessionID:   sessionID,
		Status:         status,
		ResponseText:   text,
		BaseRev:        th.BaseRev,
		DiffSummary:    diffSummary,
		ErrorMessage:   errMsg,
		CompletedAt:    now,
	})
	s.hub.broadcast(EventTurnCompleted, th.ConversationID, taskID, map[string]any{
		"status":      status,
		"text":        text,
		"steps":       steps,
		"diffSummary": diffSummary,
		"error":       errMsg,
	})
	if br := s.getIMBridge(); br != nil {
		_ = br.SendTurnCompleted(context.Background(), th.ConversationID, taskID, agentName, text, steps, diffSummary)
	}
}

func (s *Server) handleCancelTurn(w http.ResponseWriter, r *http.Request) {
	taskID := unescapePathValue(r, "taskId")
	s.mu.Lock()
	at, ok := s.activeTurns[taskID]
	s.mu.Unlock()
	if !ok {
		writeError(w, http.StatusNotFound, "active turn not found")
		return
	}
	if at.runner != nil && at.sessionID != "" {
		_ = at.runner.Cancel(at.sessionID)
	}
	at.cancel()
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleResolvePermission(w http.ResponseWriter, r *http.Request) {
	nonce := unescapePathValue(r, "nonce")
	var req ResolvePermissionRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	err := s.ResolvePermissionByCommand(nonce, req.Decision, req.ActorUserID, req.IsOwner)
	switch {
	case errors.Is(err, ErrInvalidDecision):
		writeError(w, http.StatusBadRequest, err.Error())
	case errors.Is(err, ErrPermissionNotFound):
		writeError(w, http.StatusNotFound, err.Error())
	case errors.Is(err, ErrPermissionDenied):
		writeError(w, http.StatusForbidden, err.Error())
	case err != nil:
		writeError(w, http.StatusInternalServerError, err.Error())
	default:
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	}
}

func (s *Server) handleDiff(w http.ResponseWriter, r *http.Request) {
	th, err := s.requireThread(r)
	if err != nil {
		writeError(w, http.StatusNotFound, err.Error())
		return
	}
	target := th.WorktreePath
	if target == "" {
		target = th.RepoRoot
	}
	files, err := s.worktree.DiffNumstat(r.Context(), target, th.BaseRev)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	patch, err := s.worktree.DiffPatch(r.Context(), target, th.BaseRev)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, DiffResponse{
		BaseRev: th.BaseRev,
		Files:   files,
		Patch:   patch,
	})
}

func (s *Server) handleCommit(w http.ResponseWriter, r *http.Request) {
	th, err := s.requireThread(r)
	if err != nil {
		writeError(w, http.StatusNotFound, err.Error())
		return
	}
	if th.WorktreePath == "" {
		writeError(w, http.StatusBadRequest, "thread has no managed worktree")
		return
	}
	var req CommitRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json: "+err.Error())
		return
	}
	sha, err := s.worktree.Commit(r.Context(), th.WorktreePath, req.Message)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.hub.broadcast(EventWorktreeChanged, th.ConversationID, "", map[string]any{
		"action": "commit",
		"sha":    sha,
	})
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "sha": sha})
}

func (s *Server) handleMerge(w http.ResponseWriter, r *http.Request) {
	th, err := s.requireThread(r)
	if err != nil {
		writeError(w, http.StatusNotFound, err.Error())
		return
	}
	if th.RepoRoot == "" || th.BranchName == "" {
		writeError(w, http.StatusBadRequest, "thread has no managed worktree branch")
		return
	}
	if err := s.worktree.MergeToMain(r.Context(), th.RepoRoot, th.BranchName); err != nil {
		writeError(w, http.StatusConflict, err.Error())
		return
	}
	s.hub.broadcast(EventWorktreeChanged, th.ConversationID, "", map[string]any{
		"action": "merge",
		"branch": th.BranchName,
	})
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleCleanup(w http.ResponseWriter, r *http.Request) {
	th, err := s.requireThread(r)
	if err != nil {
		writeError(w, http.StatusNotFound, err.Error())
		return
	}
	if th.WorktreePath == "" {
		writeError(w, http.StatusBadRequest, "thread has no managed worktree")
		return
	}
	var req CleanupRequest
	_ = json.NewDecoder(r.Body).Decode(&req)
	if err := s.worktree.Remove(r.Context(), th.RepoRoot, th.WorktreePath, req.Force); err != nil {
		writeError(w, http.StatusConflict, err.Error())
		return
	}
	th.WorktreePath = ""
	th.BranchName = ""
	th.UseWorktree = false
	_, _ = s.store.UpsertThread(r.Context(), th)
	s.hub.broadcast(EventWorktreeChanged, th.ConversationID, "", map[string]any{
		"action": "cleanup",
	})
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleYield(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "yielding": true})
	go s.Yield(context.Background())
}

func (s *Server) handleEventsWS(w http.ResponseWriter, r *http.Request) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		InsecureSkipVerify: true, // Origin 已在 authAndOriginMiddleware 中严格校验。
	})
	if err != nil {
		return
	}
	defer func() { _ = conn.Close(websocket.StatusNormalClosure, "closing") }()
	s.hub.serveConn(r.Context(), conn)
}

func (s *Server) requireThread(r *http.Request) (store.AgentThread, error) {
	convID := unescapePathValue(r, "conversationId")
	th, err := s.store.GetThread(r.Context(), convID)
	if err != nil {
		return store.AgentThread{}, errors.New("thread not found")
	}
	return th, nil
}

func (s *Server) getIMBridge() IMBridge {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.imBridge
}

func defaultACPFactory(ctx context.Context, profile store.AgentProfile, cwd string, onUpdate acp.UpdateHandler, onPermission acp.PermissionHandler) (ACPSessionRunner, error) {
	cmd := profile.Command
	args := profile.Args
	if strings.TrimSpace(cmd) == "" {
		spec, ok := acp.FindEngineSpec(profile.Engine)
		if !ok {
			return nil, fmt.Errorf("unknown acp engine: %s", profile.Engine)
		}
		cmd = spec.Command
		args = spec.Args
	}
	return acp.StartClient(ctx, acp.ClientOptions{
		Command:      cmd,
		Args:         args,
		Cwd:          cwd,
		OnUpdate:     onUpdate,
		OnPermission: onPermission,
	})
}

func unescapePathValue(r *http.Request, key string) string {
	raw := r.PathValue(key)
	if unescaped, err := url.PathUnescape(raw); err == nil {
		return unescaped
	}
	return raw
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]any{"error": msg})
}

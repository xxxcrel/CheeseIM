package daemon

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"sync"
	"testing"
	"time"

	"github.com/cheeseim/agent-core/acp"
	"github.com/cheeseim/agent-core/store"
	"github.com/coder/websocket"
)

func TestPermissionPolicyInvariants(t *testing.T) {
	// Plan 拒绝所有写/终端工具，允许只读工具
	if act, _ := evaluatePermissionPolicy(store.PermissionPlan, true, true, true, true); act != "deny" {
		t.Fatalf("plan must deny mutating tools even with allowlist, got %s", act)
	}
	if act, _ := evaluatePermissionPolicy(store.PermissionPlan, true, true, false, false); act != "allow" {
		t.Fatalf("plan should allow read-only tools, got %s", act)
	}

	// Auto 仅个人 Thread 且 owner 时自动放行
	if act, _ := evaluatePermissionPolicy(store.PermissionAuto, true, true, true, false); act != "allow" {
		t.Fatalf("auto personal+owner must allow, got %s", act)
	}
	// 群聊非 owner 触发强制降级为 ask 且仅 owner 可批
	if act, ownerOnly := evaluatePermissionPolicy(store.PermissionAuto, false, false, true, true); act != "ask" || !ownerOnly {
		t.Fatalf("group non-owner under auto must force ask+ownerOnly, got act=%s ownerOnly=%v", act, ownerOnly)
	}

	// Ask 命中白名单自动放行（个人/owner）
	if act, _ := evaluatePermissionPolicy(store.PermissionAsk, true, true, true, true); act != "allow" {
		t.Fatalf("ask allowlist hit must allow, got %s", act)
	}
	if act, ownerOnly := evaluatePermissionPolicy(store.PermissionAsk, true, true, true, false); act != "ask" || ownerOnly {
		t.Fatalf("ask personal miss must ask without ownerOnly, got act=%s ownerOnly=%v", act, ownerOnly)
	}
}

type fakeIMBridge struct {
	mu          sync.Mutex
	runningCnt  int
	permCards   []string
	completions int
	stopped     bool
}

func (f *fakeIMBridge) SendRunningUpdate(_ context.Context, _, _, _, _ string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.runningCnt++
	return nil
}

func (f *fakeIMBridge) SendPermissionCard(_ context.Context, _, _, nonce, _, _ string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.permCards = append(f.permCards, nonce)
	return nil
}

func (f *fakeIMBridge) SendTurnCompleted(_ context.Context, _, _, _, _ string, _ []string, _ string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.completions++
	return nil
}

func (f *fakeIMBridge) Stop(_ context.Context) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.stopped = true
	return nil
}

type fakeACPRunner struct {
	onUpdate     acp.UpdateHandler
	onPermission acp.PermissionHandler
	sessionID    string
	promptMode   string
}

func (f *fakeACPRunner) Initialize(_ context.Context, _, _ string) (acp.InitializeResult, error) {
	return acp.InitializeResult{ProtocolVersion: 1}, nil
}

func (f *fakeACPRunner) NewSession(_ context.Context, _ string) (acp.SessionResult, error) {
	f.sessionID = "fake-sess-1"
	return acp.SessionResult{SessionID: f.sessionID}, nil
}

func (f *fakeACPRunner) LoadSession(_ context.Context, sessionID, _ string) error {
	f.sessionID = sessionID
	return nil
}

func (f *fakeACPRunner) Prompt(ctx context.Context, _ string, text string) (acp.PromptResult, error) {
	f.onUpdate(acp.SessionUpdateEvent{Type: acp.UpdateAgentThoughtChunk, Text: "plan"})
	f.onUpdate(acp.SessionUpdateEvent{Type: acp.UpdateToolCall, ToolCallID: "t1", Title: "edit file", Kind: "edit", Status: "running"})
	f.onUpdate(acp.SessionUpdateEvent{Type: acp.UpdateToolCallUpdate, ToolCallID: "t2", Title: "run test", Kind: "read", Status: "running"})

	if f.promptMode == "ask-edit" {
		decision, err := f.onPermission(ctx, acp.PermissionRequest{
			SessionID: f.sessionID,
			ToolCall:  acp.PermissionToolCall{ToolCallID: "t1", Title: "Edit main.go", Kind: "edit"},
		})
		if err != nil {
			return acp.PromptResult{}, err
		}
		f.onUpdate(acp.SessionUpdateEvent{Type: acp.UpdateAgentMessageChunk, Text: "perm=" + string(decision)})
	} else {
		f.onUpdate(acp.SessionUpdateEvent{Type: acp.UpdateAgentMessageChunk, Text: "echo:" + text})
	}
	return acp.PromptResult{StopReason: "end_turn"}, nil
}

func (f *fakeACPRunner) Cancel(_ string) error { return nil }
func (f *fakeACPRunner) Close() error          { return nil }

func TestDaemonHTTPWSAndPermissionFlow(t *testing.T) {
	dataDir := t.TempDir()
	wtDir := t.TempDir()
	bridge := &fakeIMBridge{}
	promptMode := "ask-edit"

	srv, err := NewServer(Config{
		HostKind:     store.HostCheeseDesk,
		DataDir:      dataDir,
		WorktreesDir: wtDir,
		AuthToken:    "secret-tok",
		IMBridge:     bridge,
		ACPFactory: func(_ context.Context, _ store.AgentProfile, _ string, onUpdate acp.UpdateHandler, onPerm acp.PermissionHandler) (ACPSessionRunner, error) {
			return &fakeACPRunner{onUpdate: onUpdate, onPermission: onPerm, promptMode: promptMode}, nil
		},
	})
	if err != nil {
		t.Fatalf("NewServer failed: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.Start(ctx); err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	defer func() { _ = srv.Close() }()

	baseURL := "http://" + srv.Addr()
	doReq := func(method, path string, body any, origin string) *http.Response {
		var buf bytes.Buffer
		if body != nil {
			_ = json.NewEncoder(&buf).Encode(body)
		}
		req, _ := http.NewRequestWithContext(ctx, method, baseURL+path, &buf)
		req.Header.Set("Authorization", "Bearer secret-tok")
		if origin != "" {
			req.Header.Set("Origin", origin)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("%s %s failed: %v", method, path, err)
		}
		return resp
	}

	// 鉴权与跨域 Origin 拦截
	unauthReq, _ := http.NewRequestWithContext(ctx, http.MethodGet, baseURL+"/v1/health", nil)
	if resp, err := http.DefaultClient.Do(unauthReq); err != nil || resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got resp=%v err=%v", resp, err)
	}
	if resp := doReq(http.MethodGet, "/v1/health", nil, "https://evil.example.com"); resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for cross-origin request, got %d", resp.StatusCode)
	}
	if resp := doReq(http.MethodGet, "/v1/health", nil, "http://127.0.0.1:3000"); resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 for loopback origin, got %d", resp.StatusCode)
	}

	// 连接 WS 事件流
	wsConn, _, err := websocket.Dial(ctx, "ws://"+srv.Addr()+"/v1/events?token=secret-tok", nil)
	if err != nil {
		t.Fatalf("ws dial failed: %v", err)
	}
	defer func() { _ = wsConn.Close(websocket.StatusNormalClosure, "") }()

	eventsCh := make(chan EventEnvelope, 64)
	go func() {
		for {
			_, data, err := wsConn.Read(ctx)
			if err != nil {
				return
			}
			var ev EventEnvelope
			if json.Unmarshal(data, &ev) == nil {
				eventsCh <- ev
			}
		}
	}()

	// 注册 profile 与 thread
	resp := doReq(http.MethodPost, "/v1/profiles", store.AgentProfile{
		BotUserID: "bot-1",
		Name:      "Agy",
		Engine:    acp.EngineAgy,
		Enabled:   true,
	}, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upsert profile status=%d", resp.StatusCode)
	}

	isPersonal := false
	resp = doReq(http.MethodPost, "/v1/threads", CreateThreadRequest{
		ConversationID:   "g:2001",
		Title:            "Group Thread",
		RepoRoot:         t.TempDir(),
		ActiveAgentID:    "bot-1",
		PermissionMode:   store.PermissionAuto, // 群聊非 owner 触发时必须降级为 Ask
		IsPersonalThread: &isPersonal,
		OwnerUserID:      "owner-1",
	}, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("create thread status=%d", resp.StatusCode)
	}

	// 非 owner 启动轮次 -> 触发 permission_requested 且 ownerOnly=true
	resp = doReq(http.MethodPost, "/v1/threads/g:2001/turns", StartTurnRequest{
		Prompt:   "edit something",
		SenderID: "member-2",
		IsOwner:  false,
	}, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("start turn status=%d", resp.StatusCode)
	}

	var permNonce string
	deadline := time.After(3 * time.Second)
	for permNonce == "" {
		select {
		case ev := <-eventsCh:
			if ev.Type == EventPermissionRequest {
				m, _ := ev.Payload.(map[string]any)
				permNonce, _ = m["nonce"].(string)
				if ownerOnly, _ := m["ownerOnly"].(bool); !ownerOnly {
					t.Fatalf("expected ownerOnly=true for group non-owner trigger")
				}
			}
		case <-deadline:
			t.Fatalf("timed out waiting for permission_requested")
		}
	}

	// 非 owner 审批应被 403 拒绝
	resp = doReq(http.MethodPost, "/v1/permissions/"+permNonce, ResolvePermissionRequest{
		Decision:    acp.DecisionOnce,
		ActorUserID: "member-2",
		IsOwner:     false,
	}, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 when non-owner tries to approve, got %d", resp.StatusCode)
	}

	// owner 放行（once）
	resp = doReq(http.MethodPost, "/v1/permissions/"+permNonce, ResolvePermissionRequest{
		Decision:    acp.DecisionOnce,
		ActorUserID: "owner-1",
		IsOwner:     true,
	}, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 when owner approves, got %d", resp.StatusCode)
	}

	var gotCompleted, gotText bool
	deadline = time.After(3 * time.Second)
	for !gotCompleted {
		select {
		case ev := <-eventsCh:
			if ev.Type == EventTextDelta {
				gotText = true
			}
			if ev.Type == EventTurnCompleted {
				gotCompleted = true
			}
		case <-deadline:
			t.Fatalf("timed out waiting for turn_completed")
		}
	}
	if !gotText {
		t.Fatalf("expected text_delta event")
	}

	// 验证 IM 节流：同一轮连续两个 tool_call 在 3s 内只发 1 次 running update
	bridge.mu.Lock()
	if bridge.runningCnt != 1 || len(bridge.permCards) != 1 || bridge.completions != 1 {
		t.Fatalf("unexpected im bridge counts: running=%d perms=%d completions=%d", bridge.runningCnt, len(bridge.permCards), bridge.completions)
	}
	bridge.mu.Unlock()

	// Reset 清空 sessionId 和 allowlist
	resp = doReq(http.MethodPost, "/v1/threads/g:2001/reset", nil, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("reset thread status=%d", resp.StatusCode)
	}

	// Yield 优雅退出并推送 runtime_yielding
	resp = doReq(http.MethodPost, "/v1/runtime/yield", nil, "")
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("yield status=%d", resp.StatusCode)
	}
	var gotYield bool
	deadline = time.After(2 * time.Second)
	for !gotYield {
		select {
		case ev := <-eventsCh:
			if ev.Type == EventRuntimeYielding {
				gotYield = true
			}
		case <-deadline:
			t.Fatalf("timed out waiting for runtime_yielding")
		}
	}
	<-srv.Done()
	bridge.mu.Lock()
	if !bridge.stopped {
		t.Fatalf("expected IMBridge.Stop called on yield")
	}
	bridge.mu.Unlock()
}

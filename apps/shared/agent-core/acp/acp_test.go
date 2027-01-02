package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestDetectEngines(t *testing.T) {
	mock := func(bin string) (string, error) {
		switch bin {
		case "agy":
			return "/usr/local/bin/agy", nil
		case "opencode":
			return "/opt/homebrew/bin/opencode", nil
		default:
			return "", errors.New("not found")
		}
	}
	engines := DetectEnginesWithLookup(mock)
	if len(engines) != 4 {
		t.Fatalf("expected 4 engines, got %d", len(engines))
	}
	byKind := map[EngineKind]EngineInfo{}
	for _, e := range engines {
		byKind[e.Kind] = e
	}
	if !byKind[EngineAgy].Available || byKind[EngineAgy].Resolved == "" {
		t.Fatalf("expected agy available: %+v", byKind[EngineAgy])
	}
	if !byKind[EngineOpenCode].Available {
		t.Fatalf("expected opencode available: %+v", byKind[EngineOpenCode])
	}
	if byKind[EngineClaudeACP].Available || !strings.Contains(byKind[EngineClaudeACP].InstallHint, "@zed-industries/claude-code-acp") {
		t.Fatalf("expected claude_acp unavailable with install hint: %+v", byKind[EngineClaudeACP])
	}
	if byKind[EngineCodexACP].Available || !strings.Contains(byKind[EngineCodexACP].InstallHint, "@zed-industries/codex-acp") {
		t.Fatalf("expected codex_acp unavailable with install hint: %+v", byKind[EngineCodexACP])
	}
}

func TestACPClientFullLifecycle(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	var (
		mu       sync.Mutex
		events   []SessionUpdateEvent
		permSeen PermissionRequest
		permMode = DecisionOnce
	)

	client, err := StartClient(ctx, ClientOptions{
		Command: os.Args[0],
		Args:    []string{"-test.run=TestHelperACPServer"},
		Env:     append(os.Environ(), "GO_WANT_ACP_HELPER=1"),
		OnUpdate: func(ev SessionUpdateEvent) {
			mu.Lock()
			events = append(events, ev)
			mu.Unlock()
		},
		OnPermission: func(ctx context.Context, req PermissionRequest) (PermissionDecision, error) {
			mu.Lock()
			permSeen = req
			d := permMode
			mu.Unlock()
			time.Sleep(25 * time.Millisecond) // 模拟等待用户异步点击审批
			return d, nil
		},
	})
	if err != nil {
		t.Fatalf("StartClient failed: %v", err)
	}
	defer func() { _ = client.Close() }()

	initRes, err := client.Initialize(ctx, "cheeseim-test", "0.1.0")
	if err != nil {
		t.Fatalf("Initialize failed: %v", err)
	}
	if initRes.ProtocolVersion != ProtocolVersion {
		t.Fatalf("unexpected protocolVersion: %d", initRes.ProtocolVersion)
	}

	sess, err := client.NewSession(ctx, "/tmp/repo")
	if err != nil {
		t.Fatalf("NewSession failed: %v", err)
	}
	if sess.SessionID != "sess-1" {
		t.Fatalf("unexpected sessionId: %s", sess.SessionID)
	}

	// 1. prompt + 流式 chunk + permission(once)
	res, err := client.Prompt(ctx, sess.SessionID, "run-with-perm")
	if err != nil {
		t.Fatalf("Prompt once failed: %v", err)
	}
	if res.StopReason != "end_turn:allow_once" {
		t.Fatalf("unexpected stopReason for once: %s", res.StopReason)
	}
	mu.Lock()
	if permSeen.ToolCall.Title != "Write file" {
		t.Fatalf("unexpected perm toolCall: %+v", permSeen)
	}
	var gotThought, gotMsg, gotTool, gotPlan bool
	for _, ev := range events {
		switch ev.Type {
		case UpdateAgentThoughtChunk:
			gotThought = true
		case UpdateAgentMessageChunk:
			gotMsg = true
		case UpdateToolCall:
			gotTool = true
		case UpdatePlan:
			gotPlan = true
		}
	}
	mu.Unlock()
	if !gotThought || !gotMsg || !gotTool || !gotPlan {
		t.Fatalf("missing expected update event types: thought=%v msg=%v tool=%v plan=%v", gotThought, gotMsg, gotTool, gotPlan)
	}

	// 2. permission(session)
	mu.Lock()
	permMode = DecisionSession
	mu.Unlock()
	res, err = client.Prompt(ctx, sess.SessionID, "run-with-perm")
	if err != nil {
		t.Fatalf("Prompt session failed: %v", err)
	}
	if res.StopReason != "end_turn:allow_always" {
		t.Fatalf("unexpected stopReason for session: %s", res.StopReason)
	}

	// 3. permission(deny)
	mu.Lock()
	permMode = DecisionDeny
	mu.Unlock()
	res, err = client.Prompt(ctx, sess.SessionID, "run-with-perm")
	if err != nil {
		t.Fatalf("Prompt deny failed: %v", err)
	}
	if res.StopReason != "end_turn:reject_once" {
		t.Fatalf("unexpected stopReason for deny: %s", res.StopReason)
	}

	// 4. cancel 途中终止
	cancelErrCh := make(chan PromptResult, 1)
	go func() {
		r, err := client.Prompt(ctx, sess.SessionID, "slow-turn")
		if err != nil {
			t.Errorf("slow Prompt failed: %v", err)
		}
		cancelErrCh <- r
	}()
	time.Sleep(40 * time.Millisecond)
	if err := client.Cancel(sess.SessionID); err != nil {
		t.Fatalf("Cancel failed: %v", err)
	}
	cancelRes := <-cancelErrCh
	if cancelRes.StopReason != "cancelled" {
		t.Fatalf("expected cancelled stopReason, got %s", cancelRes.StopReason)
	}

	// 5. loadSession 续聊
	if err := client.LoadSession(ctx, sess.SessionID, "/tmp/repo"); err != nil {
		t.Fatalf("LoadSession failed: %v", err)
	}
	res, err = client.Prompt(ctx, sess.SessionID, "continue")
	if err != nil {
		t.Fatalf("Prompt after load failed: %v", err)
	}
	if res.StopReason != "continued:sess-1" {
		t.Fatalf("expected continued:sess-1, got %s", res.StopReason)
	}
}

// TestHelperACPServer 是测试用的子进程假 ACP stdio server。
func TestHelperACPServer(t *testing.T) {
	if os.Getenv("GO_WANT_ACP_HELPER") != "1" {
		return
	}
	var (
		writeMu   sync.Mutex
		loaded    = map[string]bool{}
		cancelled = make(chan string, 4)
		permWait  = map[string]chan string{}
		permMu    sync.Mutex
	)
	writeMsg := func(v any) {
		data, _ := json.Marshal(v)
		writeMu.Lock()
		_, _ = fmt.Fprintf(os.Stdout, "%s\n", data)
		writeMu.Unlock()
	}

	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 4096), 1024*1024)
	for scanner.Scan() {
		var env jsonRPCEnvelope
		if err := json.Unmarshal(scanner.Bytes(), &env); err != nil {
			continue
		}
		// 响应客户端对 session/request_permission 的答复
		if env.Method == "" && len(env.ID) > 0 {
			var resp struct {
				Outcome struct {
					Outcome  string `json:"outcome"`
					OptionID string `json:"optionId"`
				} `json:"outcome"`
			}
			_ = json.Unmarshal(env.Result, &resp)
			key := normalizeID(env.ID)
			permMu.Lock()
			ch := permWait[key]
			delete(permWait, key)
			permMu.Unlock()
			if ch != nil {
				ch <- resp.Outcome.OptionID
			}
			continue
		}

		switch env.Method {
		case MethodInitialize:
			writeMsg(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": ProtocolVersion,
					"agentInfo":       map[string]any{"name": "fake-acp"},
				},
			})
		case MethodSessionNew:
			writeMsg(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{"sessionId": "sess-1"},
			})
		case MethodSessionLoad:
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			loaded[p.SessionID] = true
			writeMsg(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{},
			})
		case MethodSessionCancel:
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			cancelled <- p.SessionID
		case MethodSessionPrompt:
			var p struct {
				SessionID string `json:"sessionId"`
				Prompt    []struct {
					Text string `json:"text"`
				} `json:"prompt"`
			}
			_ = json.Unmarshal(env.Params, &p)
			promptText := ""
			if len(p.Prompt) > 0 {
				promptText = p.Prompt[0].Text
			}
			go func(reqID json.RawMessage, sessionID, text string) {
				if text == "slow-turn" {
					select {
					case <-cancelled:
						writeMsg(map[string]any{
							"jsonrpc": "2.0",
							"id":      reqID,
							"result":  map[string]any{"stopReason": "cancelled"},
						})
					case <-time.After(3 * time.Second):
						writeMsg(map[string]any{
							"jsonrpc": "2.0",
							"id":      reqID,
							"result":  map[string]any{"stopReason": "timeout"},
						})
					}
					return
				}
				if text == "continue" && loaded[sessionID] {
					writeMsg(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "continued:" + sessionID},
					})
					return
				}

				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"method":  MethodSessionUpdate,
					"params": map[string]any{
						"sessionId": sessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_thought_chunk",
							"content":       map[string]any{"type": "text", "text": "thinking..."},
						},
					},
				})
				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"method":  MethodSessionUpdate,
					"params": map[string]any{
						"sessionId": sessionID,
						"update": map[string]any{
							"sessionUpdate": "plan",
							"content":       map[string]any{"type": "text", "text": "step 1"},
						},
					},
				})
				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"method":  MethodSessionUpdate,
					"params": map[string]any{
						"sessionId":  sessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-1",
							"title":         "Write file",
							"kind":          "edit",
							"status":        "pending",
						},
					},
				})

				permID := "perm-1"
				ch := make(chan string, 1)
				permMu.Lock()
				permWait[permID] = ch
				permMu.Unlock()
				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"id":      permID,
					"method":  MethodRequestPerm,
					"params": map[string]any{
						"sessionId": sessionID,
						"toolCall": map[string]any{
							"toolCallId": "tc-1",
							"title":      "Write file",
							"kind":       "edit",
						},
						"options": []map[string]any{
							{"optionId": "allow_once", "name": "允许一次", "kind": "allow_once"},
							{"optionId": "allow_always", "name": "本会话始终允许", "kind": "allow_always"},
							{"optionId": "reject_once", "name": "拒绝", "kind": "reject_once"},
						},
					},
				})
				selected := <-ch

				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"method":  MethodSessionUpdate,
					"params": map[string]any{
						"sessionId": sessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_message_chunk",
							"content":       map[string]any{"type": "text", "text": "done:" + selected},
						},
					},
				})
				writeMsg(map[string]any{
					"jsonrpc": "2.0",
					"id":      reqID,
					"result":  map[string]any{"stopReason": "end_turn:" + selected},
				})
			}(env.ID, p.SessionID, promptText)
		}
	}
	os.Exit(0)
}

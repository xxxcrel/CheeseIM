package acp

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
)

const (
	// ProtocolVersion 为当前客户端协商的标准 ACP 协议版本。
	ProtocolVersion = 1

	MethodInitialize       = "initialize"
	MethodSessionNew       = "session/new"
	MethodSessionLoad      = "session/load"
	MethodSessionPrompt    = "session/prompt"
	MethodSessionCancel    = "session/cancel"
	MethodSessionUpdate    = "session/update"
	MethodRequestPerm      = "session/request_permission"
	maxStderrBufferBytes   = 64 * 1024
)

// UpdateHandler 接收来自 ACP 进程的流式 session/update 通知。
type UpdateHandler func(event SessionUpdateEvent)

// PermissionHandler 处理服务端发起的 session/request_permission 审批请求。
// 返回值为 once/session/deny；若返回错误或 context 取消，客户端会回复取消结果。
type PermissionHandler func(ctx context.Context, req PermissionRequest) (PermissionDecision, error)

// ClientOptions 配置 ACP stdio 子进程客户端。
type ClientOptions struct {
	Command           string
	Args              []string
	Cwd               string
	Env               []string
	OnUpdate          UpdateHandler
	OnPermission      PermissionHandler
	OnStderr          func(line string)
}

// Client 为纯标准 ACP JSON-RPC 2.0 stdio 客户端。
// 并发安全：请求写入与 pending 映射由锁保护，服务端审批回调在独立 goroutine 中执行。
type Client struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	stdout *bufio.Reader
	stderr *ringBuffer

	onUpdate     UpdateHandler
	onPermission PermissionHandler
	onStderr     func(line string)

	writeMu sync.Mutex
	nextID  atomic.Int64

	pendingMu sync.Mutex
	pending   map[string]chan jsonRPCEnvelope

	ctx       context.Context
	cancel    context.CancelFunc
	done      chan struct{}
	closeOnce sync.Once
	closeErr  error
	readErr   atomic.Value
}

// StartClient 启动 ACP 子进程并开启 stdio JSON-RPC 读取循环。
func StartClient(parentCtx context.Context, opts ClientOptions) (*Client, error) {
	if strings.TrimSpace(opts.Command) == "" {
		return nil, errors.New("acp command is required")
	}
	ctx, cancel := context.WithCancel(parentCtx)
	cmd := exec.CommandContext(ctx, opts.Command, opts.Args...)
	if opts.Cwd != "" {
		cmd.Dir = opts.Cwd
	}
	if len(opts.Env) > 0 {
		cmd.Env = opts.Env
	}

	stdin, err := cmd.StdinPipe()
	if err != nil {
		cancel()
		return nil, fmt.Errorf("open acp stdin: %w", err)
	}
	stdoutPipe, err := cmd.StdoutPipe()
	if err != nil {
		cancel()
		return nil, fmt.Errorf("open acp stdout: %w", err)
	}
	stderrPipe, err := cmd.StderrPipe()
	if err != nil {
		cancel()
		return nil, fmt.Errorf("open acp stderr: %w", err)
	}

	if err := cmd.Start(); err != nil {
		cancel()
		return nil, fmt.Errorf("start acp process %q: %w", opts.Command, err)
	}

	c := &Client{
		cmd:          cmd,
		stdin:        stdin,
		stdout:       bufio.NewReaderSize(stdoutPipe, 64*1024),
		stderr:       newRingBuffer(maxStderrBufferBytes),
		onUpdate:     opts.OnUpdate,
		onPermission: opts.OnPermission,
		onStderr:     opts.OnStderr,
		pending:      make(map[string]chan jsonRPCEnvelope),
		ctx:          ctx,
		cancel:       cancel,
		done:         make(chan struct{}),
	}

	go c.readStderr(stderrPipe)
	go c.readLoop()
	return c, nil
}

// SetHandlers 在会话复用或切换回调时更新通知与审批处理函数。
func (c *Client) SetHandlers(onUpdate UpdateHandler, onPermission PermissionHandler) {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	c.onUpdate = onUpdate
	c.onPermission = onPermission
}

// Initialize 与 ACP 服务端协商协议版本与客户端能力。
func (c *Client) Initialize(ctx context.Context, clientName, clientVersion string) (InitializeResult, error) {
	params := map[string]any{
		"protocolVersion": ProtocolVersion,
		"clientCapabilities": map[string]any{
			"fs": map[string]any{
				"readTextFile":  true,
				"writeTextFile": true,
			},
			"terminal": true,
		},
		"clientInfo": map[string]any{
			"name":    clientName,
			"version": clientVersion,
		},
	}
	var res InitializeResult
	if err := c.call(ctx, MethodInitialize, params, &res); err != nil {
		return InitializeResult{}, err
	}
	return res, nil
}

// NewSession 创建新的 ACP 会话并返回服务端分配的 sessionId。
func (c *Client) NewSession(ctx context.Context, cwd string) (SessionResult, error) {
	params := map[string]any{
		"cwd":        cwd,
		"mcpServers": []any{},
	}
	var res SessionResult
	if err := c.call(ctx, MethodSessionNew, params, &res); err != nil {
		return SessionResult{}, err
	}
	if strings.TrimSpace(res.SessionID) == "" {
		return SessionResult{}, errors.New("acp session/new returned empty sessionId")
	}
	return res, nil
}

// LoadSession 按已保存的 sessionId 续接多轮上下文。
func (c *Client) LoadSession(ctx context.Context, sessionID, cwd string) error {
	if strings.TrimSpace(sessionID) == "" {
		return errors.New("sessionId is required")
	}
	params := map[string]any{
		"sessionId":  sessionID,
		"cwd":        cwd,
		"mcpServers": []any{},
	}
	return c.call(ctx, MethodSessionLoad, params, nil)
}

// Prompt 向指定会话发送一轮用户文本，直到本轮结束或取消。
func (c *Client) Prompt(ctx context.Context, sessionID, text string) (PromptResult, error) {
	if strings.TrimSpace(sessionID) == "" {
		return PromptResult{}, errors.New("sessionId is required")
	}
	params := map[string]any{
		"sessionId": sessionID,
		"prompt": []map[string]any{
			{
				"type": "text",
				"text": text,
			},
		},
	}
	var res PromptResult
	if err := c.call(ctx, MethodSessionPrompt, params, &res); err != nil {
		return PromptResult{}, err
	}
	return res, nil
}

// Cancel 发送标准 session/cancel 通知以中止当前轮次。
func (c *Client) Cancel(sessionID string) error {
	if strings.TrimSpace(sessionID) == "" {
		return errors.New("sessionId is required")
	}
	return c.notify(MethodSessionCancel, map[string]any{
		"sessionId": sessionID,
	})
}

// Stderr 返回近期缓冲的子进程 stderr 内容。
func (c *Client) Stderr() string {
	return c.stderr.String()
}

// Close 关闭 stdin 并终止子进程，幂等。
func (c *Client) Close() error {
	c.closeOnce.Do(func() {
		c.cancel()
		_ = c.stdin.Close()
		c.closeErr = c.cmd.Wait()
		<-c.done
	})
	return c.closeErr
}

func (c *Client) call(ctx context.Context, method string, params any, out any) error {
	id := strconv.FormatInt(c.nextID.Add(1), 10)
	idRaw, _ := json.Marshal(c.nextID.Load())
	// Use exact id string matching the serialized numeric id.
	var parsedID int64
	parsedID, _ = strconv.ParseInt(id, 10, 64)
	idRaw, _ = json.Marshal(parsedID)

	paramsRaw, err := json.Marshal(params)
	if err != nil {
		return fmt.Errorf("marshal %s params: %w", method, err)
	}
	respCh := make(chan jsonRPCEnvelope, 1)
	key := normalizeID(idRaw)
	c.pendingMu.Lock()
	c.pending[key] = respCh
	c.pendingMu.Unlock()

	defer func() {
		c.pendingMu.Lock()
		delete(c.pending, key)
		c.pendingMu.Unlock()
	}()

	env := jsonRPCEnvelope{
		JSONRPC: "2.0",
		ID:      idRaw,
		Method:  method,
		Params:  paramsRaw,
	}
	if err := c.writeEnvelope(env); err != nil {
		return fmt.Errorf("send %s: %w", method, err)
	}

	select {
	case resp, ok := <-respCh:
		if !ok {
			if stored, hasErr := c.readErr.Load().(error); hasErr && stored != nil {
				return fmt.Errorf("acp closed while waiting for %s: %w", method, stored)
			}
			return fmt.Errorf("acp closed while waiting for %s", method)
		}
		if resp.Error != nil {
			return fmt.Errorf("acp %s error %d: %s", method, resp.Error.Code, resp.Error.Message)
		}
		if out != nil && len(resp.Result) > 0 && string(resp.Result) != "null" {
			if err := json.Unmarshal(resp.Result, out); err != nil {
				return fmt.Errorf("decode %s result: %w", method, err)
			}
		}
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-c.done:
		if stored, hasErr := c.readErr.Load().(error); hasErr && stored != nil {
			return fmt.Errorf("acp exited while waiting for %s: %w", method, stored)
		}
		return fmt.Errorf("acp exited while waiting for %s", method)
	}
}

func (c *Client) notify(method string, params any) error {
	paramsRaw, err := json.Marshal(params)
	if err != nil {
		return err
	}
	return c.writeEnvelope(jsonRPCEnvelope{
		JSONRPC: "2.0",
		Method:  method,
		Params:  paramsRaw,
	})
}

func (c *Client) writeEnvelope(env jsonRPCEnvelope) error {
	data, err := json.Marshal(env)
	if err != nil {
		return err
	}
	data = append(data, '\n')
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	_, err = c.stdin.Write(data)
	return err
}

func (c *Client) readLoop() {
	defer func() {
		c.pendingMu.Lock()
		for k, ch := range c.pending {
			close(ch)
			delete(c.pending, k)
		}
		c.pendingMu.Unlock()
		close(c.done)
	}()

	for {
		line, err := c.stdout.ReadBytes('\n')
		if len(bytes.TrimSpace(line)) > 0 {
			c.handleLine(bytes.TrimSpace(line))
		}
		if err != nil {
			if !errors.Is(err, io.EOF) {
				c.readErr.Store(err)
			}
			return
		}
	}
}

func (c *Client) handleLine(line []byte) {
	var env jsonRPCEnvelope
	if err := json.Unmarshal(line, &env); err != nil {
		return
	}

	// 服务端响应
	if env.Method == "" && len(env.ID) > 0 {
		key := normalizeID(env.ID)
		c.pendingMu.Lock()
		ch, ok := c.pending[key]
		c.pendingMu.Unlock()
		if ok {
			select {
			case ch <- env:
			default:
			}
		}
		return
	}

	switch env.Method {
	case MethodSessionUpdate:
		ev, ok := parseSessionUpdate(env.Params)
		if !ok {
			return
		}
		c.writeMu.Lock()
		cb := c.onUpdate
		c.writeMu.Unlock()
		if cb != nil {
			cb(ev)
		}
	case MethodRequestPerm:
		var req PermissionRequest
		if err := json.Unmarshal(env.Params, &req); err != nil {
			_ = c.replyPermissionCancelled(env.ID)
			return
		}
		go c.handlePermissionRequest(env.ID, req)
	default:
		// 未知服务端请求返回 MethodNotFound 防止对端永久挂起。
		if len(env.ID) > 0 {
			_ = c.writeEnvelope(jsonRPCEnvelope{
				JSONRPC: "2.0",
				ID:      env.ID,
				Error: &jsonRPCError{
					Code:    -32601,
					Message: "method not found: " + env.Method,
				},
			})
		}
	}
}

func (c *Client) handlePermissionRequest(id json.RawMessage, req PermissionRequest) {
	c.writeMu.Lock()
	handler := c.onPermission
	c.writeMu.Unlock()

	if handler == nil {
		_ = c.replyPermissionOption(id, selectPermissionOption(req.Options, DecisionDeny))
		return
	}
	decision, err := handler(c.ctx, req)
	if err != nil {
		_ = c.replyPermissionCancelled(id)
		return
	}
	optID := selectPermissionOption(req.Options, decision)
	if optID == "" {
		_ = c.replyPermissionCancelled(id)
		return
	}
	_ = c.replyPermissionOption(id, optID)
}

func (c *Client) replyPermissionOption(id json.RawMessage, optionID string) error {
	result, _ := json.Marshal(map[string]any{
		"outcome": map[string]any{
			"outcome":  "selected",
			"optionId": optionID,
		},
	})
	return c.writeEnvelope(jsonRPCEnvelope{
		JSONRPC: "2.0",
		ID:      id,
		Result:  result,
	})
}

func (c *Client) replyPermissionCancelled(id json.RawMessage) error {
	result, _ := json.Marshal(map[string]any{
		"outcome": map[string]any{
			"outcome": "cancelled",
		},
	})
	return c.writeEnvelope(jsonRPCEnvelope{
		JSONRPC: "2.0",
		ID:      id,
		Result:  result,
	})
}

func selectPermissionOption(options []PermissionOption, decision PermissionDecision) string {
	var wanted []string
	switch decision {
	case DecisionOnce:
		wanted = []string{"allow_once", "allow", "once"}
	case DecisionSession:
		wanted = []string{"allow_always", "allow_session", "session", "allow_once"}
	case DecisionDeny:
		wanted = []string{"reject_once", "reject_always", "reject", "deny"}
	default:
		wanted = []string{"reject_once", "deny"}
	}

	for _, w := range wanted {
		for _, opt := range options {
			if strings.EqualFold(opt.Kind, w) || strings.EqualFold(opt.OptionID, w) {
				return opt.OptionID
			}
		}
	}
	// 无精确匹配时按语义兜底。
	for _, opt := range options {
		lower := strings.ToLower(opt.OptionID + " " + opt.Kind + " " + opt.Name)
		switch decision {
		case DecisionOnce, DecisionSession:
			if strings.Contains(lower, "allow") {
				return opt.OptionID
			}
		case DecisionDeny:
			if strings.Contains(lower, "reject") || strings.Contains(lower, "deny") {
				return opt.OptionID
			}
		}
	}
	if decision == DecisionDeny {
		return ""
	}
	if len(options) > 0 {
		return options[0].OptionID
	}
	return ""
}

func parseSessionUpdate(raw json.RawMessage) (SessionUpdateEvent, bool) {
	if len(raw) == 0 {
		return SessionUpdateEvent{}, false
	}
	var payload struct {
		SessionID string `json:"sessionId"`
		Update    struct {
			SessionUpdate string          `json:"sessionUpdate"`
			Type          string          `json:"type"`
			ToolCallID    string          `json:"toolCallId"`
			Title         string          `json:"title"`
			Kind          string          `json:"kind"`
			Status        string          `json:"status"`
			Text          string          `json:"text"`
			Content       json.RawMessage `json:"content"`
		} `json:"update"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return SessionUpdateEvent{}, false
	}
	updateType := payload.Update.SessionUpdate
	if updateType == "" {
		updateType = payload.Update.Type
	}
	ev := SessionUpdateEvent{
		SessionID:  payload.SessionID,
		Type:       classifyUpdateType(updateType),
		Text:       payload.Update.Text,
		ToolCallID: payload.Update.ToolCallID,
		Title:      payload.Update.Title,
		Kind:       payload.Update.Kind,
		Status:     payload.Update.Status,
		Raw:        append(json.RawMessage(nil), raw...),
	}
	if ev.Text == "" && len(payload.Update.Content) > 0 {
		var content struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}
		if err := json.Unmarshal(payload.Update.Content, &content); err == nil && content.Text != "" {
			ev.Text = content.Text
		}
	}
	return ev, true
}

func classifyUpdateType(raw string) UpdateEventType {
	switch UpdateEventType(raw) {
	case UpdateAgentMessageChunk:
		return UpdateAgentMessageChunk
	case UpdateAgentThoughtChunk:
		return UpdateAgentThoughtChunk
	case UpdateToolCall:
		return UpdateToolCall
	case UpdateToolCallUpdate:
		return UpdateToolCallUpdate
	case UpdatePlan:
		return UpdatePlan
	default:
		return UpdateUnknown
	}
}

func normalizeID(raw json.RawMessage) string {
	trimmed := strings.TrimSpace(string(raw))
	var s string
	if err := json.Unmarshal(raw, &s); err == nil {
		return s
	}
	return trimmed
}

func (c *Client) readStderr(r io.Reader) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 4096), 64*1024)
	for scanner.Scan() {
		line := scanner.Text()
		c.stderr.Write([]byte(line + "\n"))
		if c.onStderr != nil {
			c.onStderr(line)
		}
	}
}

type ringBuffer struct {
	mu  sync.Mutex
	buf []byte
	max int
}

func newRingBuffer(max int) *ringBuffer {
	return &ringBuffer{max: max}
}

func (r *ringBuffer) Write(p []byte) (int, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.buf = append(r.buf, p...)
	if len(r.buf) > r.max {
		r.buf = r.buf[len(r.buf)-r.max:]
	}
	return len(p), nil
}

func (r *ringBuffer) String() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return string(r.buf)
}

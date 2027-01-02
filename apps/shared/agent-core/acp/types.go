package acp

import "encoding/json"

// EngineKind 标识受支持的标准 ACP 引擎类型。
type EngineKind string

const (
	EngineAgy       EngineKind = "agy"
	EngineOpenCode  EngineKind = "opencode"
	EngineClaudeACP EngineKind = "claude_acp"
	EngineCodexACP  EngineKind = "codex_acp"
)

// EngineInfo 描述本机 ACP 引擎的探测结果与启动参数。
type EngineInfo struct {
	Kind        EngineKind `json:"kind"`
	Name        string     `json:"name"`
	Command     string     `json:"command"`
	Args        []string   `json:"args"`
	Resolved    string     `json:"resolved,omitempty"`
	Available   bool       `json:"available"`
	InstallHint string     `json:"installHint,omitempty"`
	Description string     `json:"description,omitempty"`
}

// PermissionDecision 表示用户或策略对 session/request_permission 的裁决。
type PermissionDecision string

const (
	DecisionOnce    PermissionDecision = "once"
	DecisionSession PermissionDecision = "session"
	DecisionDeny    PermissionDecision = "deny"
)

// PermissionOption 表示 ACP 服务端给出的可选审批项。
type PermissionOption struct {
	OptionID string `json:"optionId"`
	Name     string `json:"name,omitempty"`
	Kind     string `json:"kind,omitempty"`
}

// PermissionToolCall 描述触发审批的工具调用摘要。
type PermissionToolCall struct {
	ToolCallID string          `json:"toolCallId,omitempty"`
	Title      string          `json:"title,omitempty"`
	Kind       string          `json:"kind,omitempty"`
	RawInput   json.RawMessage `json:"rawInput,omitempty"`
}

// PermissionRequest 表示服务端发起的 session/request_permission 请求参数。
type PermissionRequest struct {
	SessionID string             `json:"sessionId"`
	ToolCall  PermissionToolCall `json:"toolCall"`
	Options   []PermissionOption `json:"options"`
}

// UpdateEventType 表示 session/update 通知的语义类型。
type UpdateEventType string

const (
	UpdateAgentMessageChunk UpdateEventType = "agent_message_chunk"
	UpdateAgentThoughtChunk UpdateEventType = "agent_thought_chunk"
	UpdateToolCall          UpdateEventType = "tool_call"
	UpdateToolCallUpdate    UpdateEventType = "tool_call_update"
	UpdatePlan              UpdateEventType = "plan"
	UpdateUnknown           UpdateEventType = "unknown"
)

// SessionUpdateEvent 表示解析后的 session/update 流式事件。
type SessionUpdateEvent struct {
	SessionID  string          `json:"sessionId"`
	Type       UpdateEventType `json:"type"`
	Text       string          `json:"text,omitempty"`
	ToolCallID string          `json:"toolCallId,omitempty"`
	Title      string          `json:"title,omitempty"`
	Kind       string          `json:"kind,omitempty"`
	Status     string          `json:"status,omitempty"`
	Raw        json.RawMessage `json:"raw,omitempty"`
}

// InitializeResult 表示 initialize 方法返回结果。
type InitializeResult struct {
	ProtocolVersion   int             `json:"protocolVersion"`
	AgentInfo         json.RawMessage `json:"agentInfo,omitempty"`
	AgentCapabilities json.RawMessage `json:"agentCapabilities,omitempty"`
}

// SessionResult 表示 session/new 或 session/load 的结果。
type SessionResult struct {
	SessionID string `json:"sessionId"`
}

// PromptResult 表示 session/prompt 的返回结果。
type PromptResult struct {
	StopReason string `json:"stopReason,omitempty"`
}

// jsonRPCEnvelope 用于编解码 JSON-RPC 2.0 stdio 消息。
type jsonRPCEnvelope struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *jsonRPCError   `json:"error,omitempty"`
}

type jsonRPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

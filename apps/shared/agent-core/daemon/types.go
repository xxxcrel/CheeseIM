package daemon

import (
	"context"

	"github.com/cheeseim/agent-core/acp"
	"github.com/cheeseim/agent-core/store"
	"github.com/cheeseim/agent-core/worktree"
)

// WS 事件类型常量（与 CheeseDesk / CheeseCode 前端契约冻结）。
const (
	EventTurnStarted        = "turn_started"
	EventTextDelta          = "text_delta"
	EventThoughtDelta       = "thought_delta"
	EventToolStep           = "tool_step"
	EventPermissionRequest  = "permission_requested"
	EventPermissionResolved = "permission_resolved"
	EventTurnCompleted      = "turn_completed"
	EventWorktreeChanged    = "worktree_changed"
	EventRuntimeYielding    = "runtime_yielding"
)

// EventEnvelope 为 WebSocket `/v1/events` 推送的标准事件信封。
type EventEnvelope struct {
	Type           string `json:"type"`
	ConversationID string `json:"conversationId,omitempty"`
	TaskID         string `json:"taskId,omitempty"`
	Seq            int64  `json:"seq"`
	Payload        any    `json:"payload,omitempty"`
	TS             int64  `json:"ts"`
}

// IMBridge 封装按需向 CheeseIM 发送关键检查点消息的接口。
// 仅在启动/节流运行态(>=3s)/三态审批卡/终态卡时调用，避免刷爆历史表。
type IMBridge interface {
	SendRunningUpdate(ctx context.Context, conversationID, taskID, agentName, summary string) error
	SendPermissionCard(ctx context.Context, conversationID, taskID, nonce, toolTitle, toolKind string) error
	SendTurnCompleted(ctx context.Context, conversationID, taskID, agentName, markdown string, steps []string, diffSummary string) error
	Stop(ctx context.Context) error
}

// ACPSessionRunner 抽象可运行的标准 ACP 会话客户端，便于单测注入假实现。
type ACPSessionRunner interface {
	Initialize(ctx context.Context, clientName, clientVersion string) (acp.InitializeResult, error)
	NewSession(ctx context.Context, cwd string) (acp.SessionResult, error)
	LoadSession(ctx context.Context, sessionID, cwd string) error
	Prompt(ctx context.Context, sessionID, text string) (acp.PromptResult, error)
	Cancel(sessionID string) error
	Close() error
}

// ACPClientFactory 按配置与回调创建 ACP 会话客户端。
type ACPClientFactory func(ctx context.Context, profile store.AgentProfile, cwd string, onUpdate acp.UpdateHandler, onPermission acp.PermissionHandler) (ACPSessionRunner, error)

// HealthResponse 为 GET /v1/health 响应体。
type HealthResponse struct {
	OK           bool           `json:"ok"`
	HostKind     store.HostKind `json:"hostKind"`
	PID          int            `json:"pid"`
	Addr         string         `json:"addr"`
	ActiveAgents int            `json:"activeAgents"`
}

// StartTurnRequest 为 POST /v1/threads/{conversationId}/turns 请求体。
type StartTurnRequest struct {
	Prompt     string `json:"prompt"`
	QuotedText string `json:"quotedText,omitempty"`
	SenderID   string `json:"senderId,omitempty"`
	IsOwner    bool   `json:"isOwner"`
}

// StartTurnResponse 为启动轮次的返回值。
type StartTurnResponse struct {
	TaskID string `json:"taskId"`
}

// ResolvePermissionRequest 为 POST /v1/permissions/{nonce} 请求体。
type ResolvePermissionRequest struct {
	Decision    acp.PermissionDecision `json:"decision"`
	ActorUserID string                 `json:"actorUserId,omitempty"`
	IsOwner     bool                   `json:"isOwner"`
}

// DiffResponse 为 GET /v1/threads/{conversationId}/diff 响应体。
type DiffResponse struct {
	BaseRev string              `json:"baseRev"`
	Files   []worktree.DiffFile `json:"files"`
	Patch   string              `json:"patch"`
}

// CommitRequest 为 POST /v1/threads/{conversationId}/commit 请求体。
type CommitRequest struct {
	Message string `json:"message"`
}

// CleanupRequest 为 POST /v1/threads/{conversationId}/cleanup 请求体。
type CleanupRequest struct {
	Force bool `json:"force"`
}

// CreateThreadRequest 为 POST /v1/threads 请求体。
type CreateThreadRequest struct {
	ConversationID   string               `json:"conversationId"`
	Title            string               `json:"title"`
	RepoRoot         string               `json:"repoRoot"`
	ActiveAgentID    string               `json:"activeAgentId"`
	PermissionMode   store.PermissionMode `json:"permissionMode"`
	UseWorktree      bool                 `json:"useWorktree"`
	IsPersonalThread *bool                `json:"isPersonalThread,omitempty"`
	OwnerUserID      string               `json:"ownerUserId,omitempty"`
	Slug             string               `json:"slug,omitempty"`
}

// PatchThreadRequest 为 PATCH /v1/threads/{conversationId} 请求体。
type PatchThreadRequest struct {
	Title          *string               `json:"title,omitempty"`
	ActiveAgentID  *string               `json:"activeAgentId,omitempty"`
	PermissionMode *store.PermissionMode `json:"permissionMode,omitempty"`
	UseWorktree    *bool                 `json:"useWorktree,omitempty"`
	Archived       *bool                 `json:"archived,omitempty"`
}

// Config 配置 daemon.Server。
type Config struct {
	HostKind        store.HostKind
	DataDir         string
	WorktreesDir    string
	ListenAddr      string // 默认 127.0.0.1:0
	AuthToken       string // 为空时自动生成随机 token
	IMBridge        IMBridge
	ACPFactory      ACPClientFactory
	EngineDetector  func() []acp.EngineInfo
	OnYieldComplete func()
}

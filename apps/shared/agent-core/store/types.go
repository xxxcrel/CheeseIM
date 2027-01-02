package store

import "github.com/cheeseim/agent-core/acp"

// PermissionMode 表示 Thread 级工具审批档位。
type PermissionMode string

const (
	PermissionPlan PermissionMode = "plan"
	PermissionAsk  PermissionMode = "ask"
	PermissionAuto PermissionMode = "auto"
)

// Valid 校验权限档位是否为枚举值。
func (m PermissionMode) Valid() bool {
	return m == PermissionPlan || m == PermissionAsk || m == PermissionAuto
}

// HostKind 标识当前持有共享运行时的宿主进程类型。
type HostKind string

const (
	HostCheeseDesk   HostKind = "cheesedesk"
	HostCheeseAgentD HostKind = "cheeseagentd"
)

// AgentProfile 描述托管在本地的 Agent Bot 配置。
type AgentProfile struct {
	BotUserID      string         `json:"botUserId"`
	Name           string         `json:"name"`
	Engine         acp.EngineKind `json:"engine"`
	Command        string         `json:"command,omitempty"`
	Args           []string       `json:"args,omitempty"`
	DefaultMode    PermissionMode `json:"defaultMode"`
	OwnerUserID    string         `json:"ownerUserId,omitempty"`
	Enabled        bool           `json:"enabled"`
	CreatedAt      int64          `json:"createdAt"`
	UpdatedAt      int64          `json:"updatedAt"`
}

// AgentThread 描述个人或群聊 Agent 工作区会话状态。
type AgentThread struct {
	ConversationID   string         `json:"conversationId"`
	Title            string         `json:"title"`
	RepoRoot         string         `json:"repoRoot"`
	WorktreePath     string         `json:"worktreePath,omitempty"`
	BranchName       string         `json:"branchName,omitempty"`
	BaseRev          string         `json:"baseRev,omitempty"`
	ActiveAgentID    string         `json:"activeAgentId"`
	ACPSessionID     string         `json:"acpSessionId,omitempty"`
	PermissionMode   PermissionMode `json:"permissionMode"`
	UseWorktree      bool           `json:"useWorktree"`
	IsPersonalThread bool           `json:"isPersonalThread"`
	OwnerUserID      string         `json:"ownerUserId,omitempty"`
	Archived         bool           `json:"archived"`
	CreatedAt        int64          `json:"createdAt"`
	UpdatedAt        int64          `json:"updatedAt"`
}

// TurnLedger 记录每轮 Agent 执行与审批终态。
type TurnLedger struct {
	TaskID         string `json:"taskId"`
	ConversationID string `json:"conversationId"`
	AgentID        string `json:"agentId"`
	ACPSessionID   string `json:"acpSessionId,omitempty"`
	SenderID       string `json:"senderId,omitempty"`
	IsOwner        bool   `json:"isOwner"`
	Status         string `json:"status"`
	Prompt         string `json:"prompt"`
	ResponseText   string `json:"responseText,omitempty"`
	BaseRev        string `json:"baseRev,omitempty"`
	EndRev         string `json:"endRev,omitempty"`
	DiffSummary    string `json:"diffSummary,omitempty"`
	PendingNonce   string `json:"pendingNonce,omitempty"`
	ErrorMessage   string `json:"errorMessage,omitempty"`
	CreatedAt      int64  `json:"createdAt"`
	UpdatedAt      int64  `json:"updatedAt"`
	CompletedAt    int64  `json:"completedAt,omitempty"`
}

// RuntimeInfo 描述当前存活守护进程的注册元数据（runtime.json）。
type RuntimeInfo struct {
	PID         int      `json:"pid"`
	HostKind    HostKind `json:"hostKind"`
	Addr        string   `json:"addr"`
	AuthToken   string   `json:"authToken"`
	StartedAt   int64    `json:"startedAt"`
	HeartbeatAt int64    `json:"heartbeatAt"`
}

package core

import (
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	EventSessionState  = "session:state"
	EventChatBatch     = "chat:batch_update"
	EventChatTyping    = "chat:typing"
	EventRosterUpdated = "roster:updated"
	EventForceLogout   = "session:force_logout"
	EventAppError      = "app:error"
)

// Event 封装从 core 广播到 UI 壳（Wails 或 IPC 客户端）的统一事件信封。
type Event struct {
	Type string `json:"type"`
	Data any    `json:"data"`
}

// SessionStateEvent 推送会话连接状态变更。
type SessionStateEvent struct {
	State  string `json:"state"`
	UserID string `json:"userId"`
}

// ChatBatchEvent 在 24ms 窗口内合并高频聊天变更，降低跨进程与 UI 重绘压力。
type ChatBatchEvent struct {
	Conversations        []engine.ConversationRecord       `json:"conversations,omitempty"`
	RemovedConversations []string                          `json:"removedConversations,omitempty"`
	MessagesByConv       map[string][]engine.MessageRecord `json:"messagesByConv,omitempty"`
	DeliveryUpdates      []sdktypes.DeliveryUpdate         `json:"deliveryUpdates,omitempty"`
	ReadUpdates          []sdktypes.ReadUpdate             `json:"readUpdates,omitempty"`
	RevokeUpdates        []sdktypes.RevokeUpdate           `json:"revokeUpdates,omitempty"`
	SendRejections       []sdktypes.MessageSendRejectedUpdate `json:"sendRejections,omitempty"`
}

// TypingEvent 推送瞬时输入中状态或过期清理信号。
type TypingEvent struct {
	ConversationID string `json:"conversationId"`
	SenderID       string `json:"senderId,omitempty"`
	SenderLabel    string `json:"senderLabel,omitempty"`
	ExpiresAt      int64  `json:"expiresAt,omitempty"`
	Cleared        bool   `json:"cleared"`
}

// ForceLogoutEvent 推送服务端强制下线通知。
type ForceLogoutEvent struct {
	Reason     string `json:"reason"`
	SessionID  string `json:"sessionId"`
	DeviceID   string `json:"deviceId"`
	OccurredAt int64  `json:"occurredAt"`
}

// AppErrorEvent 推送后台同步或实时通道错误提示。
type AppErrorEvent struct {
	ConversationID string `json:"conversationId,omitempty"`
	Code           int    `json:"code,omitempty"`
	ErrorName      string `json:"errorName,omitempty"`
	RequestID      string `json:"requestId,omitempty"`
	HTTPStatus     int    `json:"httpStatus,omitempty"`
	Kind           string `json:"kind,omitempty"`
	Message        string `json:"message"`
}

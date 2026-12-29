package service

import (
	"github.com/cheeseim/cheesedesk/internal/core"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
	"github.com/wailsapp/wails/v3/pkg/application"
)

const (
	EventSessionState  = "session:state"
	EventChatBatch     = "chat:batch_update"
	EventChatTyping    = "chat:typing"
	EventRosterUpdated = "roster:updated"
	EventForceLogout   = "session:force_logout"
	EventAppError      = "app:error"
	EventNativeAction  = "desk:native_action"
)

// SessionStateEvent 推送会话连接状态变更。
type SessionStateEvent struct {
	State  string `json:"state"`
	UserID string `json:"userId"`
}

// ChatBatchEvent 在 24ms 窗口内合并高频聊天变更，减少跨 WebView IPC 次数。
type ChatBatchEvent struct {
	Conversations        []engine.ConversationRecord `json:"conversations,omitempty"`
	RemovedConversations []string                    `json:"removedConversations,omitempty"`
	MessagesByConv       map[string][]engine.MessageRecord `json:"messagesByConv,omitempty"`
	DeliveryUpdates      []sdktypes.DeliveryUpdate            `json:"deliveryUpdates,omitempty"`
	ReadUpdates          []sdktypes.ReadUpdate                `json:"readUpdates,omitempty"`
	RevokeUpdates        []sdktypes.RevokeUpdate              `json:"revokeUpdates,omitempty"`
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

// MarshalWailsError 将 Go Service 返回的 error 序列化为保留数字码与 requestId 的结构化 JSON。
func MarshalWailsError(err error) []byte {
	return core.MarshalBridgeError(err)
}

// NativeActionEvent 将原生 macOS 菜单栏、右键菜单与系统通知点击动作路由回前端。
type NativeActionEvent struct {
	Action  string `json:"action"`
	Payload string `json:"payload,omitempty"`
	Extra   string `json:"extra,omitempty"`
}

// RegisterEvents 向 Wails v3 注册强类型自定义事件以生成前端绑定。
func RegisterEvents() {
	application.RegisterEvent[SessionStateEvent](EventSessionState)
	application.RegisterEvent[ChatBatchEvent](EventChatBatch)
	application.RegisterEvent[TypingEvent](EventChatTyping)
	application.RegisterEvent[engine.RosterSnapshot](EventRosterUpdated)
	application.RegisterEvent[ForceLogoutEvent](EventForceLogout)
	application.RegisterEvent[AppErrorEvent](EventAppError)
	application.RegisterEvent[NativeActionEvent](EventNativeAction)
}

package engine

import (
	"errors"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// IMError 导出共享结构化业务错误类型，便于直接通过 engine 包做 errors.As 提取。
type IMError = sdktypes.IMError

var (
	// ErrNotLoggedIn 表示当前不存在有效登录会话。
	ErrNotLoggedIn = errors.New("engine: not logged in")
	// ErrOfflineLocalOnly 表示当前仅打开本地离线库，尚未建立网络认证会话。
	ErrOfflineLocalOnly = errors.New("engine: offline local-only session")
	// ErrStoreUnavailable 表示用户隔离持久化存储尚未就绪。
	ErrStoreUnavailable = errors.New("engine: local store unavailable")
	// ErrInvalidArgument 表示入参不满足协议约束。
	ErrInvalidArgument = errors.New("engine: invalid argument")
)

// ConnectionState 表示客户端显式连接与同步生命周期状态。
type ConnectionState string

const (
	ConnectionLoggedOut    ConnectionState = "logged_out"
	ConnectionConnecting   ConnectionState = "connecting"
	ConnectionSyncing      ConnectionState = "syncing"
	ConnectionConnected    ConnectionState = "connected"
	ConnectionDisconnected ConnectionState = "disconnected"
)

// RevokedPlaceholder 是撤回消息在本地展示层的统一占位文案。
const RevokedPlaceholder = "[message revoked]"

// MessageRecord 是客户端本地持久化的标准消息模型。
type MessageRecord struct {
	ID              string `json:"id"`
	ConversationID  string `json:"conversationId"`
	Sequence        int64  `json:"seq"`
	ClientMsgID     string `json:"clientMsgId"`
	ServerMsgID     string `json:"serverMsgId"`
	SenderID        string `json:"senderId"`
	SenderLabel     string `json:"senderLabel"`
	ContentType     int32  `json:"contentType"`
	Content         string `json:"content"`
	Self            bool   `json:"self"`
	SendTime        int64  `json:"sendTime"`
	CreateTime      int64  `json:"createTime"`
	Status          int32  `json:"status,omitempty"`
	DeliveryState   string `json:"deliveryState,omitempty"`
	ErrorCode       int    `json:"errorCode,omitempty"`
	ErrorReason     string `json:"errorReason,omitempty"`
	Revoked         bool   `json:"revoked,omitempty"`
	RevokedBy       string `json:"revokedBy,omitempty"`
	RevokedAt       int64  `json:"revokedAt,omitempty"`
	MutationVersion int64  `json:"mutationVersion,omitempty"`
}

// ConversationRecord 是客户端本地持久化的会话摘要与高水位快照。
type ConversationRecord struct {
	ConversationID     string               `json:"conversationId"`
	Title              string               `json:"title"`
	Subtitle           string               `json:"subtitle,omitempty"`
	Kind               int                  `json:"kind"`
	LastMessagePreview string               `json:"lastMessagePreview"`
	LastMessageTime    int64                `json:"lastMessageTime"`
	UnreadCount        int                  `json:"unreadCount"`
	ReadSeq            int64                `json:"readSeq"`
	SyncedMaxSeq       int64                `json:"syncedMaxSeq"`
	ServerMaxSeq       int64                `json:"serverMaxSeq"`
	CoveredRanges      []imsync.SeqInterval `json:"coveredRanges,omitempty"`
	PeerDeliveredSeq   int64                `json:"peerDeliveredSeq"`
	PeerReadSeq        int64                `json:"peerReadSeq"`
	Pinned             bool                 `json:"pinned"`
	NotNotify          bool                 `json:"notNotify"`
	ReceiveOpt         int                  `json:"receiveOpt"`
}

// PendingDeliveryAck 表示消息已落盘、待服务端确认的设备送达高水位。
type PendingDeliveryAck struct {
	OperationID    string `json:"operationId"`
	ConversationID string `json:"conversationId"`
	DeliveredSeq   int64  `json:"deliveredSeq"`
}

// RevokeTombstone 记录已到达的撤回变更，确保乱序消息到达后仍隐藏原内容。
type RevokeTombstone struct {
	ConversationID  string `json:"conversationId"`
	ServerMsgID     string `json:"serverMsgId"`
	MutationVersion int64  `json:"mutationVersion"`
	RevokedBy       string `json:"revokedBy"`
	RevokedAt       int64  `json:"revokedAt"`
}

// TypingIndicator 表示仅驻留内存的瞬时输入中状态，不得写入持久化存储。
type TypingIndicator struct {
	ConversationID string `json:"conversationId"`
	SenderID       string `json:"senderId"`
	SenderLabel    string `json:"senderLabel"`
	ExpiresAt      int64  `json:"expiresAt"`
}

// RosterSnapshot 汇总当前账号的好友、好友申请与群列表。
type RosterSnapshot struct {
	Friends          []sdktypes.Friend        `json:"friends"`
	IncomingRequests []sdktypes.FriendRequest `json:"incomingRequests"`
	OutgoingRequests []sdktypes.FriendRequest `json:"outgoingRequests"`
	Groups           []sdktypes.Group         `json:"groups"`
}

// SessionSnapshot 描述当前引擎会话状态。
type SessionSnapshot struct {
	State  ConnectionState `json:"state"`
	UserID string          `json:"userId"`
}

// EventKind 表示引擎向上层应用发布的状态变更类型。
type EventKind string

const (
	EventSessionStateChanged EventKind = "session_state_changed"
	EventBootstrapCompleted  EventKind = "bootstrap_completed"
	EventMessagesUpserted    EventKind = "messages_upserted"
	EventConversationUpdated EventKind = "conversation_updated"
	EventConversationRemoved EventKind = "conversation_removed"
	EventDeliveryUpdated     EventKind = "delivery_updated"
	EventReadUpdated         EventKind = "read_updated"
	EventRevokeUpdated       EventKind = "revoke_updated"
	EventMessageSendRejected EventKind = "message_send_rejected"
	EventTypingUpdated       EventKind = "typing_updated"
	EventRosterUpdated       EventKind = "roster_updated"
	EventForcedLogout        EventKind = "forced_logout"
	EventResyncRequired      EventKind = "resync_required"
	EventError               EventKind = "error"
)

// Event 是引擎向 UI 或宿主发布的统一类型化事件。
type Event struct {
	Kind           EventKind
	RequestID      string
	State          ConnectionState
	UserID         string
	ConversationID string
	Conversation   *ConversationRecord
	Messages       []MessageRecord
	Delivery       *sdktypes.DeliveryUpdate
	Read           *sdktypes.ReadUpdate
	Revoke         *sdktypes.RevokeUpdate
	SendRejected   *sdktypes.MessageSendRejectedUpdate
	Typing         *TypingIndicator
	TypingCleared  bool
	Roster         *RosterSnapshot
	ForceLogout    *sdktypes.ForceLogout
	Err            error
}

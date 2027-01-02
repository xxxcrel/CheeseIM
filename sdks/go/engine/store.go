package engine

import (
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// Store 定义按用户隔离的本地持久化契约。
// 实现方必须保证 SaveIncomingWithDeliveryAck 的事务原子性：
// 未成功落盘的消息不得触发设备送达 ACK。
type Store interface {
	Close() error

	ListConversations() ([]ConversationRecord, error)
	GetConversation(conversationID string) (ConversationRecord, bool, error)
	UpsertConversations(items []ConversationRecord) error
	DeleteConversation(conversationID string) error

	// ListMessages 按 seq 升序返回会话消息页；beforeSeq <= 0 表示返回最新 limit 条。
	ListMessages(conversationID string, beforeSeq int64, limit int) ([]MessageRecord, error)
	GetMaxMessageSeq(conversationID string) (int64, error)
	UpsertMessages(conversationID string, msgs []MessageRecord) ([]MessageRecord, error)

	// SaveIncomingWithDeliveryAck 在同一持久化原子单元内写入消息并登记待确认送达高水位。
	SaveIncomingWithDeliveryAck(msg MessageRecord, ack *PendingDeliveryAck) (MessageRecord, error)
	PendingDeliveryAcks() ([]PendingDeliveryAck, error)
	CompleteDeliveryAck(operationID string) error

	ApplySendAck(clientMsgID, serverMsgID string) (MessageRecord, bool, error)
	UpdatePeerDelivered(conversationID string, deliveredSeq int64) error
	UpdatePeerRead(conversationID string, readSeq int64) error
	ApplyRevoke(tombstone RevokeTombstone) (MessageRecord, bool, error)

	GetConversationCursor() (sdktypes.ConversationSyncCursor, error)
	SetConversationCursor(cursor sdktypes.ConversationSyncCursor) error
}

// CoverageStore 是 Store 的可选扩展，用于独立持久化每个会话的已覆盖 seq 区间。
type CoverageStore interface {
	GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error)
	SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error
}

// SendRejectionStore 是 Store 的可选扩展，用于将已受理但被服务端异步拒收的自发消息收敛为失败态。
type SendRejectionStore interface {
	ApplySendRejected(update sdktypes.MessageSendRejectedUpdate, currentUserID string) (MessageRecord, bool, error)
}

// MutationCursorStore 是 Store 的可选扩展，用于按会话持久化离线撤回 mutation 增量游标。
type MutationCursorStore interface {
	GetMutationCursor(conversationID string) (sdktypes.MessageMutationSyncCursor, error)
	SetMutationCursor(conversationID string, cursor sdktypes.MessageMutationSyncCursor) error
}

// OutboxState 表示持久出站队列消息的生命周期状态。
type OutboxState string

const (
	OutboxQueued         OutboxState = "queued"
	OutboxSending        OutboxState = "sending"
	OutboxBrokerAccepted OutboxState = "broker_accepted"
	OutboxPendingConfirm OutboxState = "pending_confirm"
	OutboxFailed         OutboxState = "failed"
)

// OutboxEntry 表示一条持久化待发送或待确认的出站消息记录。
type OutboxEntry struct {
	LocalID        string      `json:"localId"`
	IntentID       string      `json:"intentId"`
	ConversationID string      `json:"conversationId"`
	SenderID       string      `json:"senderId"`
	ClientMsgID    string      `json:"clientMsgId"`
	ServerMsgID    string      `json:"serverMsgId,omitempty"`
	ContentType    int32       `json:"contentType"`
	Content        string      `json:"content"`
	State          OutboxState `json:"state"`
	AttemptCount   int         `json:"attemptCount"`
	NextAttemptAt  int64       `json:"nextAttemptAt,omitempty"`
	LastErrorCode  int         `json:"lastErrorCode,omitempty"`
	LastErrorMsg   string      `json:"lastErrorMsg,omitempty"`
	CreatedAt      int64       `json:"createdAt"`
	UpdatedAt      int64       `json:"updatedAt"`
}

// OutboxStore 是 Store 的可选扩展，用于原子化本地消息入队与可靠发送核对。
type OutboxStore interface {
	EnqueueOutboxAtomic(msg MessageRecord, entry OutboxEntry, clearDraft bool) (MessageRecord, OutboxEntry, error)
	GetOutboxByIntent(intentID string) (OutboxEntry, bool, error)
	ListPendingOutbox(limit int) ([]OutboxEntry, error)
	UpdateOutboxState(localID string, state OutboxState, serverMsgID string, attemptDelta int, nextAttemptAt int64, errCode int, errMsg string) error
	ResolveOutboxCommitted(clientMsgID, serverMsgID string, seq int64) (MessageRecord, bool, error)
	DeleteOutbox(localID string) error
}

// StoreFactory 按 userID 打开独立的本地持久化命名空间。
type StoreFactory func(userID string) (Store, error)

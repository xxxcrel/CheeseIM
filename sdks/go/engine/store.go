package engine

import (
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// Store 定义按用户隔离的本地持久化契约。
// 实现方必须保证 SaveIncomingWithDeliveryAck 与 ApplyControlEventPage 的事务原子性：
// 未成功落盘的消息不得触发设备送达 ACK，未成功应用的控制事件不得推进 controlCursor。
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
	GetControlEventCursor() (int64, error)

	// ApplyControlEventPage 原子应用一页离线控制事件并推进游标，失败时不得部分推进游标。
	ApplyControlEventPage(
		nextCursor int64,
		reads []sdktypes.ReadUpdate,
		deliveries []sdktypes.DeliveryUpdate,
		revokes []sdktypes.RevokeUpdate,
	) error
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

// StoreFactory 按 userID 打开独立的本地持久化命名空间。
type StoreFactory func(userID string) (Store, error)

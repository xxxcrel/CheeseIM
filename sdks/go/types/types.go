package types

import "encoding/json"

type ConversationKind int

const (
	ConversationKindDirect ConversationKind = iota
	ConversationKindGroup
)

type Friend struct {
	UserID      string
	DisplayName string
	AvatarURL   string
}

type FriendRequestStatus int

const (
	FriendRequestRejected FriendRequestStatus = -1
	FriendRequestPending  FriendRequestStatus = 0
	FriendRequestAccepted FriendRequestStatus = 1
)

type FriendRequest struct {
	FromUserID     string
	ToUserID       string
	RequestMessage string
	Status         FriendRequestStatus
	HandleMessage  string
	HandlerUserID  string
	HandleTime     int64
	Extra          string
	CreateTime     int64
	UpdatedAt      int64
}

type Group struct {
	GroupID   string
	GroupName string
	AvatarURL string
}

type Conversation struct {
	OwnerUserID        string
	ConversationID     string
	ConversationType   int
	TargetID           string
	ReceiveOpt         int
	UnreadCount        int
	Pinned             bool
	AttachedInfo       string
	GroupAtType        int
	AutoCleanup        bool
	CleanupCycle       int64
	LatestCleanupTime  int64
	CreatedAt          int64
	UpdatedAt          int64
	Kind               ConversationKind
	Title              string
	Subtitle           string
	LastMessagePreview string
	LastMessageTime    int64
	Notification       bool
}

type Message struct {
	Sequence    int64
	ClientMsgID string
	ServerMsgID string
	SenderID    string
	SenderName  string
	ReceiverID  string
	GroupID     string
	ContentType int32
	ChatType    int32
	Content     []byte
	SendTime    int64
	CreateTime  int64
	Status      int32
	Platform    int32
	UniqueID    string
	Source      int32
	Attributes  map[string]string
}

// 消息内容控制类型常量，与服务端 ContentType 枚举编码一致。
const (
	ContentTypeSeqNudge            int32 = 7003
	ContentTypeMessageSendRejected int32 = 7004
)

// 消息状态常量，与服务端 MessageStatus 枚举编码一致。
const (
	MessageStatusCreated   int32 = 0
	MessageStatusAccepted  int32 = 1
	MessageStatusDelivered int32 = 2
	MessageStatusFiltered  int32 = 3
	MessageStatusFailed    int32 = 4
	MessageStatusRevoked   int32 = 5
)

// MessageDeliveryState describes client-observable delivery progress for an outgoing message.
type MessageDeliveryState string

const (
	MessageDeliverySending        MessageDeliveryState = "sending"
	MessageDeliveryBrokerAccepted MessageDeliveryState = "broker_accepted"
	MessageDeliveryCommitted      MessageDeliveryState = "committed"
	MessageDeliveryDelivered      MessageDeliveryState = "delivered"
	MessageDeliveryRead           MessageDeliveryState = "read"
	MessageDeliveryFailed         MessageDeliveryState = "failed"
)

type SendAck struct {
	ClientMsgID   string
	ServerMsgID   string
	AcceptedAt    int64
	AcceptedState int32
}

type DeliveryUpdate struct {
	ConversationID string
	RecipientID    string
	DeviceID       string
	DeliveredSeq   int64
	UpdatedAt      int64
}

type ReadUpdate struct {
	ConversationID string
	ReaderID       string
	ReadSeq        int64
	UpdatedAt      int64
}

type RevokeUpdate struct {
	ConversationID   string
	ServerMsgID      string
	OperatorUserID   string
	OperatorName     string
	TargetSenderID   string
	TargetSenderName string
	RevokedAt        int64
	MutationVersion  int64
}

type TypingAction int32

const (
	TypingActionStart TypingAction = 1
	TypingActionStop  TypingAction = 2
)

type TypingUpdate struct {
	ConversationID string
	SenderID       string
	Action         TypingAction
	ExpiresAt      int64
}

type ForceLogout struct {
	Reason     string
	SessionID  string
	DeviceID   string
	OccurredAt int64
}

// MessageSendRejectedUpdate 表示消息在 broker 受理后被服务端异步拒收的收敛载荷。
type MessageSendRejectedUpdate struct {
	ConversationID string `json:"conversationId"`
	ServerMsgID    string `json:"serverMsgId"`
	ClientMsgID    string `json:"clientMsgId"`
	SenderID       string `json:"senderId"`
	Code           int    `json:"code"`
	Permission     string `json:"permission,omitempty"`
	Reason         string `json:"reason,omitempty"`
	RejectedAt     int64  `json:"rejectedAt"`
}

type ControlEventType int

const (
	ControlEventReadAdvanced        ControlEventType = 1
	ControlEventMessageRevoked      ControlEventType = 2
	ControlEventTypingStarted       ControlEventType = 3
	ControlEventTypingStopped       ControlEventType = 4
	ControlEventDeliveryAdvanced    ControlEventType = 5
	// 编码 6（原 HISTORY_GAP_REPAIRED）已退役保留，严禁复用。
	ControlEventMessageSendRejected ControlEventType = 7
)

// ControlEvent is a reliable, cursor-addressed server control event.
type ControlEvent struct {
	EventID        string
	Cursor         int64
	ConversationID string
	Type           ControlEventType
	Payload        json.RawMessage
	CreatedAt      int64
	ExpiresAt      int64
	Read           *ReadUpdate
	Revoke         *RevokeUpdate
	Delivery       *DeliveryUpdate
	SendRejected   *MessageSendRejectedUpdate
}

type ControlEventSyncResult struct {
	Events     []ControlEvent
	NextCursor int64
	HasMore    bool
}

type ReadSnapshot struct {
	ConversationID   string `json:"conversationId"`
	ReadSeq          int64  `json:"readSeq"`
	MaxSeq           int64  `json:"maxSeq"`
	UnreadCount      int64  `json:"unreadCount"`
	PeerDeliveredSeq int64  `json:"peerDeliveredSeq"`
	PeerReadSeq      int64  `json:"peerReadSeq"`
}

// MessageMutationSyncCursor 表示逐会话离线撤回 mutation 增量同步游标。
type MessageMutationSyncCursor struct {
	AfterCreatedAt  int64  `json:"afterCreatedAt"`
	AfterMutationID string `json:"afterMutationId"`
}

// MessageMutation 表示服务端返回的持久化消息变更（撤回）记录。
type MessageMutation struct {
	MutationID       string `json:"mutationId"`
	ConversationID   string `json:"conversationId"`
	ServerMsgID      string `json:"serverMsgId"`
	OperatorUserID   string `json:"operatorUserId"`
	OperatorName     string `json:"operatorName"`
	TargetSenderID   string `json:"targetSenderId"`
	TargetSenderName string `json:"targetSenderName"`
	RevokedAt        int64  `json:"revokedAt"`
	MutationVersion  int64  `json:"mutationVersion"`
	Reason           string `json:"reason"`
}

// MessageMutationSyncResult 表示单页会话 mutation 增量同步响应。
type MessageMutationSyncResult struct {
	Mutations      []MessageMutation `json:"mutations"`
	NextCreatedAt  int64             `json:"nextCreatedAt"`
	NextMutationID string            `json:"nextMutationId"`
	HasMore        bool              `json:"hasMore"`
}

// PendingSendStatus 表示服务端对本地 broker_accepted 待确认消息的核对终态或中间态。
type PendingSendStatus string

const (
	PendingSendStatusCommitted PendingSendStatus = "COMMITTED"
	PendingSendStatusRejected  PendingSendStatus = "REJECTED"
	PendingSendStatusPending   PendingSendStatus = "PENDING"
)

// PendingSendStatusItem 表示单条 clientMsgId 的发送状态核对结果。
type PendingSendStatusItem struct {
	ClientMsgID string            `json:"clientMsgId"`
	Status      PendingSendStatus `json:"status"`
	ServerMsgID string            `json:"serverMsgId"`
	Seq         int64             `json:"seq"`
	ErrorCode   int               `json:"errorCode"`
	RejectedAt  int64             `json:"rejectedAt"`
}

// PendingSendStatusResponse 表示按会话批量核对 pending 发送状态的响应。
type PendingSendStatusResponse struct {
	ConversationID string                  `json:"conversationId"`
	Items          []PendingSendStatusItem `json:"items"`
}

type ReadSnapshotPage struct {
	Items      []ReadSnapshot `json:"items"`
	NextCursor string         `json:"nextCursor"`
	HasMore    bool           `json:"hasMore"`
}

type SeqRange struct {
	ConversationID string
	BeginSeq       int64
	EndSeq         int64
}

type PulledConversationMessages struct {
	ConversationID string
	EndSeq         int64
	Completed      bool
	Messages       []Message
}

type ConversationSyncCursor struct {
	VersionID string
	Version   int64
	IDHash    int64
}

type ConversationSyncResult struct {
	ConversationSyncCursor
	Full   bool
	Insert []Conversation
	Update []Conversation
	Delete []string
}

type BootstrapData struct {
	Friends            []Friend
	Groups             []Group
	Conversations      []Conversation
	MaxSeqs            map[string]int64
	ReadSnapshots      map[string]ReadSnapshot
	ConversationCursor ConversationSyncCursor
}

// ConversationSettingsUpdate 表示会话级置顶、免打扰/屏蔽与草稿更新参数。
type ConversationSettingsUpdate struct {
	ConversationID   string
	ConversationType int
	TargetID         string
	ReceiveOpt       *int
	Pinned           *bool
	DraftText        *string
}

// UserSettings 表示用户全局消息接收策略（0=正常接收，1=屏蔽，2=勿扰）。
type UserSettings struct {
	ReceiveOpt int `json:"receiveOpt"`
}

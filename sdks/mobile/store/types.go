package store

// AccountMeta 记录单账号 SQLite 数据库的归属与 schema 版本。
type AccountMeta struct {
	Env           string `json:"env"`
	AppID         string `json:"appId"`
	UserID        string `json:"userId"`
	InstallID     string `json:"installId"`
	SchemaVersion int    `json:"schemaVersion"`
}

// MatchesIdentity 校验四个归属维度是否完全一致。
func (m AccountMeta) MatchesIdentity(other AccountMeta) bool {
	return m.Env == other.Env &&
		m.AppID == other.AppID &&
		m.UserID == other.UserID &&
		m.InstallID == other.InstallID
}

// DraftRecord 表示按会话隔离的草稿记录。
type DraftRecord struct {
	ConversationID string `json:"conversationId"`
	Content        string `json:"content"`
	UpdatedAt      int64  `json:"updatedAt"`
}

// ConversationCursor 表示会话复合游标（pinned DESC, updated_at DESC, conversation_id ASC）。
type ConversationCursor struct {
	Pinned         bool   `json:"pinned"`
	UpdatedAt      int64  `json:"updatedAt"`
	ConversationID string `json:"conversationId"`
}

// ConversationPage 表示会话复合游标分页结果。
type ConversationPage struct {
	Items      []ConversationView `json:"items"`
	NextCursor string             `json:"nextCursor,omitempty"`
	HasMore    bool               `json:"hasMore"`
}

// ConversationView 包含会话摘要与移动端额外水位（read_seq）。
type ConversationView struct {
	ConversationID     string `json:"conversationId"`
	Title              string `json:"title"`
	Subtitle           string `json:"subtitle,omitempty"`
	Kind               int    `json:"kind"`
	LastMessagePreview string `json:"lastMessagePreview"`
	LastMessageTime    int64  `json:"lastMessageTime"`
	UnreadCount        int    `json:"unreadCount"`
	SyncedMaxSeq       int64  `json:"syncedMaxSeq"`
	ServerMaxSeq       int64  `json:"serverMaxSeq"`
	ReadSeq            int64  `json:"readSeq"`
	PeerDeliveredSeq   int64  `json:"peerDeliveredSeq"`
	PeerReadSeq        int64  `json:"peerReadSeq"`
	Pinned             bool   `json:"pinned"`
	NotNotify          bool   `json:"notNotify"`
	ReceiveOpt         int    `json:"receiveOpt"`
	UpdatedAt          int64  `json:"updatedAt"`
	Draft              string `json:"draft,omitempty"`
}

// MessageWindowMode 定义消息窗口查询模式。
type MessageWindowMode string

const (
	MessageWindowLatest MessageWindowMode = "latest"
	MessageWindowBefore MessageWindowMode = "before"
	MessageWindowAfter  MessageWindowMode = "after"
	MessageWindowAround MessageWindowMode = "around"
)

// MessageWindow 指定移动端消息窗口查询参数。
type MessageWindow struct {
	Mode   MessageWindowMode `json:"mode"`
	Seq    int64             `json:"seq,omitempty"`
	Limit  int               `json:"limit"`
	Target int64             `json:"target,omitempty"`
}

// MessageView 表示带有稳定 local_id 的移动端消息记录。
type MessageView struct {
	LocalID         string `json:"localId"`
	ID              string `json:"id"`
	ConversationID  string `json:"conversationId"`
	Sequence        int64  `json:"seq"`
	ClientMsgID     string `json:"clientMsgId"`
	ServerMsgID     string `json:"serverMsgId"`
	IntentID        string `json:"intentId,omitempty"`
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
	LocalOrder      int64  `json:"localOrder,omitempty"`
}

// MessagePage 表示消息窗口查询结果。
type MessagePage struct {
	Items      []MessageView `json:"items"`
	HasBefore  bool          `json:"hasBefore"`
	HasAfter   bool          `json:"hasAfter"`
	MinSeq     int64         `json:"minSeq"`
	MaxSeq     int64         `json:"maxSeq"`
}

// AttachmentRecord 表示账号隔离的附件与断点上传状态。
type AttachmentRecord struct {
	AttachmentID   string `json:"attachmentId"`
	LocalID        string `json:"localId"`
	ConversationID string `json:"conversationId"`
	RelativePath   string `json:"relativePath"`
	MimeType       string `json:"mimeType"`
	SizeBytes      int64  `json:"sizeBytes"`
	Width          int    `json:"width"`
	Height         int    `json:"height"`
	ChecksumSHA256 string `json:"checksumSha256"`
	UploadID       string `json:"uploadId,omitempty"`
	UploadState    string `json:"uploadState"`
	PartsJSON      string `json:"partsJson,omitempty"`
	MediaID        string `json:"mediaId,omitempty"`
	RefCount       int    `json:"refCount"`
	CreatedAt      int64  `json:"createdAt"`
	UpdatedAt      int64  `json:"updatedAt"`
}

// OutboxState 表示持久发送队列记录的状态。
type OutboxState string

const (
	OutboxQueued         OutboxState = "queued"
	OutboxSending        OutboxState = "sending"
	OutboxBrokerAccepted OutboxState = "broker_accepted"
	OutboxPendingConfirm OutboxState = "pending_confirm"
	OutboxCommitted      OutboxState = "committed"
	OutboxRejected       OutboxState = "rejected"
	OutboxFailed         OutboxState = "failed"
)

// OutboxEntry 描述一条持久化的待发消息记录。
type OutboxEntry struct {
	LocalID         string      `json:"localId"`
	ConversationID  string      `json:"conversationId"`
	IntentID        string      `json:"intentId"`
	ClientMsgID     string      `json:"clientMsgId"`
	ServerMsgID     string      `json:"serverMsgId,omitempty"`
	ContentType     int32       `json:"contentType"`
	Content         string      `json:"content"`
	PayloadJSON     string      `json:"payloadJson,omitempty"`
	State           OutboxState `json:"state"`
	AttemptCount    int         `json:"attemptCount"`
	MaxAttempts     int         `json:"maxAttempts"`
	NextAttemptAt   int64       `json:"nextAttemptAt"`
	LastErrorCode   int         `json:"lastErrorCode,omitempty"`
	LastErrorReason string      `json:"lastErrorReason,omitempty"`
	CreatedAt       int64       `json:"createdAt"`
	UpdatedAt       int64       `json:"updatedAt"`
}

// EnqueueTextRequest 表示原子入队一条文本消息的输入。
type EnqueueTextRequest struct {
	ConversationID string `json:"conversationId"`
	SenderID       string `json:"senderId"`
	SenderLabel    string `json:"senderLabel,omitempty"`
	IntentID       string `json:"intentId"`
	ClientMsgID    string `json:"clientMsgId"`
	Content        string `json:"content"`
	ContentType    int32  `json:"contentType,omitempty"`
	SendTime       int64  `json:"sendTime,omitempty"`
	MaxAttempts    int    `json:"maxAttempts,omitempty"`
}

// MaxClientMsgIDBytes 是 TCP 协议帧头对 client_msg_id / request_id 的硬上限。
const MaxClientMsgIDBytes = 16

// SendStatusBatchSize 是单次 send-status 查询允许的最大 ID 数。
const SendStatusBatchSize = 100

package domain

import "time"

type ConversationKind int

const (
	ConversationKindDirect ConversationKind = iota
	ConversationKindGroup
)

type ConversationRef struct {
	Kind ConversationKind
	ID   string
}

func NewConversationRefDirect(userID string) ConversationRef {
	return ConversationRef{
		Kind: ConversationKindDirect,
		ID:   userID,
	}
}

func NewConversationRefGroup(groupID string) ConversationRef {
	return ConversationRef{
		Kind: ConversationKindGroup,
		ID:   groupID,
	}
}

type MessageItem struct {
	ID              string
	ConversationID  string
	Sequence        int64
	ClientMsgID     string
	ServerMsgID     string
	SenderID        string
	SenderLabel     string
	ContentType     int32
	Content         string
	PreviewType     string
	Self            bool
	SendTime        int64
	CreateTime      int64
	Status          int32
	DeliveryState   string
	ErrorCode       int
	ErrorReason     string
	Revoked         bool
	RevokedBy       string
	RevokedAt       int64
	MutationVersion int64
}

type RevokeInfo struct {
	ServerMsgID     string
	OperatorUserID  string
	OperatorName    string
	RevokedAt       int64
	MutationVersion int64
}

type TypingIndicator struct {
	SenderID    string
	SenderLabel string
	ExpiresAt   int64
}

func NewMessageItem(senderID, content string) MessageItem {
	return MessageItem{
		SenderID: senderID,
		Content:  content,
	}
}

func (m MessageItem) WithSelf(userID string) MessageItem {
	m.Self = m.SenderID == userID
	return m
}

type NavKey string

const (
	NavKeyChats    NavKey = "chats"
	NavKeyContacts NavKey = "contacts"
	NavKeyFriends  NavKey = "friends"
	NavKeyGroups   NavKey = "groups"
	NavKeySettings NavKey = "settings"
	NavKeyLogs     NavKey = "logs"
)

type ConnectionStatus string

const (
	ConnectionStatusLoggedOut    ConnectionStatus = "logged_out"
	ConnectionStatusDisconnected ConnectionStatus = "disconnected"
	ConnectionStatusConnecting   ConnectionStatus = "connecting"
	ConnectionStatusSyncing      ConnectionStatus = "syncing"
	ConnectionStatusConnected    ConnectionStatus = "connected"
)

type ToastKind string

const (
	ToastKindInfo    ToastKind = "info"
	ToastKindSuccess ToastKind = "success"
	ToastKindWarning ToastKind = "warning"
	ToastKindError   ToastKind = "error"
)

// ErrorMeta 保存用于 UI 多语言重渲染的结构化错误元数据。
type ErrorMeta struct {
	Code           int
	ErrorName      string
	ErrorKey       string
	RequestID      string
	HTTPStatus     int
	Kind           string
	TrustedMessage string
}

type Toast struct {
	Kind    ToastKind
	Message string
	Error   *ErrorMeta
	At      time.Time
}

type FriendSummary struct {
	UserID      string
	DisplayName string
	AvatarSeed  string
}

type FriendRequestSummary struct {
	UserID         string
	RequestMessage string
	Status         int
	CreateTime     int64
}

type GroupSummary struct {
	GroupID   string
	GroupName string
	FaceURL   string
}

type ConversationSummary struct {
	ConversationID         string
	Title                  string
	Subtitle               string
	Kind                   ConversationKind
	LastMessagePreview     string
	LastMessagePreviewType string
	LastMessageSenderID    string
	LastMessageTime        int64
	UnreadCount            int
	Pinned                 bool
	NotNotify              bool
	ReceiveOpt             int
	PeerDeliveredSeq       int64
	PeerReadSeq            int64
	SyncedMaxSeq           int64
	ServerMaxSeq           int64
}

package types

type EventKind string

const (
	EventKindAck             EventKind = "ack"
	EventKindRealtime        EventKind = "realtime"
	EventKindReadUpdated     EventKind = "read_updated"
	EventKindRevokeUpdated   EventKind = "revoke_updated"
	EventKindTypingUpdated   EventKind = "typing_updated"
	EventKindRosterUpdated   EventKind = "roster_updated"
	EventKindForcedLogout    EventKind = "forced_logout"
	EventKindServerGoaway    EventKind = "server_goaway"
	EventKindDeliveryUpdated EventKind = "delivery_updated"
	EventKindDisconnected    EventKind = "disconnected"
	EventKindOverflow        EventKind = "overflow"
	EventKindError           EventKind = "error"
)

type Event struct {
	Kind           EventKind
	RequestID      string
	ConversationID string
	Message        *Message
	SendAck        *SendAck
	Delivery       *DeliveryUpdate
	Read           *ReadUpdate
	Revoke         *RevokeUpdate
	Typing         *TypingUpdate
	ForceLogout    *ForceLogout
	ServerGoaway   *ServerGoaway
	DroppedCount   int
	Err            error
}

// ServerGoaway 描述网关节点排空迁移通知，客户端应在不清空会话的前提下平滑重连。
type ServerGoaway struct {
	Reason              int32
	ReconnectDelayMinMs int32
	ReconnectDelayMaxMs int32
	DeadlineInMs        int64
	EndpointHints       []string
}

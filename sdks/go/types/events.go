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
	DroppedCount   int
	Err            error
}

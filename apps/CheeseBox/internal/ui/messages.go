package ui

import "github.com/cheeseim/cheeseim-go-sdk/engine"

type LoginSubmittedMsg struct{}

type ReconnectMsg struct{}

type OpenConversationMsg struct {
	ConversationID string
}

type SubmitInputMsg struct {
	Text string
}

type InputChangedMsg struct {
	Text string
}

type TogglePinMsg struct {
	ConversationID string
}

type ToggleMuteMsg struct {
	ConversationID string
}

type RevokeLastMsg struct{}

type LoadOlderMsg struct{}

type UpdateReceiveOptMsg struct {
	ReceiveOpt int
}

type LogoutRequestedMsg struct{}

type engineEventMsg struct {
	event engine.Event
}

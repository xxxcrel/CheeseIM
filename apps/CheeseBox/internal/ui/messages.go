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

type engineEventMsg struct {
	event engine.Event
}

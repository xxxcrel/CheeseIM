package service

import (
	"context"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// ChatService 暴露会话列表、消息分页、发送、已读、撤回与输入中控制能力给前端。
type ChatService struct {
	rt *DeskRuntime
}

// NewChatService 创建聊天 Wails Service。
func NewChatService(rt *DeskRuntime) *ChatService {
	return &ChatService{rt: rt}
}

func (s *ChatService) ListConversations() ([]engine.ConversationRecord, error) {
	return s.rt.Engine().Conversations()
}

func (s *ChatService) OpenConversation(conversationID string, limit int) ([]engine.MessageRecord, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	s.rt.Engine().SetActiveConversation(conversationID)
	return s.rt.Engine().OpenConversation(ctx, conversationID, limit)
}

func (s *ChatService) LoadOlderMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return s.rt.Engine().LoadOlderMessages(ctx, conversationID, beforeSeq, limit)
}

func (s *ChatService) SendText(conversationID, text string) (engine.MessageRecord, error) {
	return s.rt.Engine().SendText(conversationID, text)
}

func (s *ChatService) MarkRead(conversationID string, readSeq int64) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().MarkRead(ctx, conversationID, readSeq)
}

func (s *ChatService) RevokeMessage(conversationID, serverMsgID, reason string) error {
	return s.rt.Engine().RevokeMessage(conversationID, serverMsgID, reason)
}

func (s *ChatService) SendTyping(conversationID string, starting bool) error {
	action := sdktypes.TypingActionStop
	if starting {
		action = sdktypes.TypingActionStart
	}
	return s.rt.Engine().SendTyping(conversationID, action)
}

func (s *ChatService) SetActiveConversation(conversationID string) {
	s.rt.Engine().SetActiveConversation(conversationID)
}

func (s *ChatService) DeleteConversation(conversationID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().DeleteConversation(ctx, conversationID)
}

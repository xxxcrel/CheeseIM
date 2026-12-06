package service

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// ChatService 暴露会话列表、会话配置（置顶/免打扰/屏蔽）、消息分页、发送、已读、撤回与输入中控制能力给前端。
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
	s.rt.SetActiveConversationID(conversationID)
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
	s.rt.SetActiveConversationID(conversationID)
	s.rt.Engine().SetActiveConversation(conversationID)
}

func (s *ChatService) DeleteConversation(conversationID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().DeleteConversation(ctx, conversationID)
}

// SetConversationPinned 置顶或取消置顶指定会话。
func (s *ChatService) SetConversationPinned(conversationID string, pinned bool) error {
	convType, targetID, err := parseConversationIdentity(conversationID, s.rt.Engine().Session().UserID)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().UpdateConversationSettings(ctx, sdktypes.ConversationSettingsUpdate{
		ConversationID:   conversationID,
		ConversationType: convType,
		TargetID:         targetID,
		Pinned:           &pinned,
	})
}

// SetConversationReceiveOpt 设置会话消息接收策略（0=正常接收，1=屏蔽，2=免打扰）。
func (s *ChatService) SetConversationReceiveOpt(conversationID string, receiveOpt int) error {
	convType, targetID, err := parseConversationIdentity(conversationID, s.rt.Engine().Session().UserID)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().UpdateConversationSettings(ctx, sdktypes.ConversationSettingsUpdate{
		ConversationID:   conversationID,
		ConversationType: convType,
		TargetID:         targetID,
		ReceiveOpt:       &receiveOpt,
	})
}

func parseConversationIdentity(conversationID, currentUserID string) (int, string, error) {
	if strings.HasPrefix(conversationID, "g:") {
		gid := strings.TrimPrefix(conversationID, "g:")
		if gid == "" {
			return 0, "", fmt.Errorf("无效群会话 ID: %s", conversationID)
		}
		return 2, gid, nil
	}
	if strings.HasPrefix(conversationID, "s:") {
		parts := strings.Split(conversationID, ":")
		if len(parts) != 3 {
			return 0, "", fmt.Errorf("无效单聊会话 ID: %s", conversationID)
		}
		if parts[1] == currentUserID {
			return 1, parts[2], nil
		}
		if parts[2] == currentUserID {
			return 1, parts[1], nil
		}
		return 1, parts[2], nil
	}
	if strings.HasPrefix(conversationID, "n:") {
		return 3, strings.TrimPrefix(conversationID, "n:"), nil
	}
	return 0, "", fmt.Errorf("不支持的会话类型: %s", conversationID)
}

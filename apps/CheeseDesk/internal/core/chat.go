package core

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// ListConversations 返回当前排序后的会话列表。
func (r *Runtime) ListConversations() ([]engine.ConversationRecord, error) {
	return r.Engine().Conversations()
}

// OpenConversation 打开指定会话并拉取最近消息，同时标记当前活跃会话。
func (r *Runtime) OpenConversation(conversationID string, limit int) ([]engine.MessageRecord, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	r.SetActiveConversationID(conversationID)
	r.Engine().SetActiveConversation(conversationID)
	return r.Engine().OpenConversation(ctx, conversationID, limit)
}

// LoadOlderMessages 分页加载更早历史消息。
func (r *Runtime) LoadOlderMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return r.Engine().LoadOlderMessages(ctx, conversationID, beforeSeq, limit)
}

// SendText 发送文本消息。
func (r *Runtime) SendText(conversationID, text string) (engine.MessageRecord, error) {
	return r.Engine().SendText(conversationID, text)
}

// MarkRead 上报指定会话已读水位。
func (r *Runtime) MarkRead(conversationID string, readSeq int64) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().MarkRead(ctx, conversationID, readSeq)
}

// RevokeMessage 撤回指定消息。
func (r *Runtime) RevokeMessage(conversationID, serverMsgID, reason string) error {
	return r.Engine().RevokeMessage(conversationID, serverMsgID, reason)
}

// SendTyping 发送输入中/停止输入状态。
func (r *Runtime) SendTyping(conversationID string, starting bool) error {
	action := sdktypes.TypingActionStop
	if starting {
		action = sdktypes.TypingActionStart
	}
	return r.Engine().SendTyping(conversationID, action)
}

// SetActiveConversation 更新当前聚焦会话 ID。
func (r *Runtime) SetActiveConversation(conversationID string) {
	r.SetActiveConversationID(conversationID)
	r.Engine().SetActiveConversation(conversationID)
}

// DeleteConversation 从会话列表移除会话。
func (r *Runtime) DeleteConversation(conversationID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().DeleteConversation(ctx, conversationID)
}

// SetConversationPinned 置顶或取消置顶指定会话。
func (r *Runtime) SetConversationPinned(conversationID string, pinned bool) error {
	convType, targetID, err := parseConversationIdentity(conversationID, r.Engine().Session().UserID)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateConversationSettings(ctx, sdktypes.ConversationSettingsUpdate{
		ConversationID:   conversationID,
		ConversationType: convType,
		TargetID:         targetID,
		Pinned:           &pinned,
	})
}

// SetConversationReceiveOpt 设置会话消息接收策略（0=正常接收，1=屏蔽，2=免打扰）。
func (r *Runtime) SetConversationReceiveOpt(conversationID string, receiveOpt int) error {
	convType, targetID, err := parseConversationIdentity(conversationID, r.Engine().Session().UserID)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateConversationSettings(ctx, sdktypes.ConversationSettingsUpdate{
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
	return 0, "", fmt.Errorf("不支持的会话 ID 格式: %s", conversationID)
}

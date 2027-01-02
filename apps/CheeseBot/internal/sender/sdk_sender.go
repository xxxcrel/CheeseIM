package sender

import (
	"context"
	"fmt"
	"strings"

	"github.com/cheeseim/cheeseim-go-sdk/client"
)

// Sender 抽象群文本消息发送能力，便于离线单元测试替换实现。
type Sender interface {
	SendGroupText(ctx context.Context, clientMsgID, groupID, text string) error
	Close() error
}

// SDKSender 基于 sdks/go/client 实现群文本发送。
type SDKSender struct {
	im *client.Client
}

// NewSDKSender 创建 SDK 客户端并通过 Bot IM Token 完成登录建连。
func NewSDKSender(ctx context.Context, cfg client.Config, token string) (*SDKSender, error) {
	if strings.TrimSpace(token) == "" {
		return nil, fmt.Errorf("sender: bot token is required")
	}
	im := client.New(cfg)
	if _, err := im.LoginWithToken(ctx, token); err != nil {
		_ = im.Close()
		return nil, fmt.Errorf("sender: login with token failed: %w", err)
	}
	return &SDKSender{im: im}, nil
}

// SendGroupText 以确定的 clientMsgID 向目标群发送文本消息。
func (s *SDKSender) SendGroupText(_ context.Context, clientMsgID, groupID, text string) error {
	if s == nil || s.im == nil {
		return fmt.Errorf("sender: client not initialized")
	}
	gid := strings.TrimPrefix(strings.TrimSpace(groupID), "g:")
	if gid == "" {
		return fmt.Errorf("sender: group_id is required")
	}
	_, err := s.im.SendText(clientMsgID, "g:"+gid, text)
	return err
}

// SendConversationText 以确定的 clientMsgID 向任意规范会话（单聊 s:... 或群聊 g:...）发送文本消息。
func (s *SDKSender) SendConversationText(_ context.Context, clientMsgID, conversationID, text string) error {
	if s == nil || s.im == nil {
		return fmt.Errorf("sender: client not initialized")
	}
	cid := strings.TrimSpace(conversationID)
	if cid == "" {
		return fmt.Errorf("sender: conversation_id is required")
	}
	_, err := s.im.SendText(clientMsgID, cid, text)
	return err
}

// Client 返回底层 SDK 客户端实例，供 Agent Worker 订阅实时入站事件。
func (s *SDKSender) Client() *client.Client {
	if s == nil {
		return nil
	}
	return s.im
}

// Close 关闭底层长连接并清理会话状态。
func (s *SDKSender) Close() error {
	if s == nil || s.im == nil {
		return nil
	}
	return s.im.Close()
}

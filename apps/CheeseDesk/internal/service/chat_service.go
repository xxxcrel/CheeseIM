package service

import "github.com/cheeseim/cheeseim-go-sdk/engine"

// ChatService 暴露会话列表、会话配置（置顶/免打扰/屏蔽）、消息分页、发送、已读、撤回与输入中控制能力给 Wails 前端。
type ChatService struct {
	rt *DeskRuntime
}

// NewChatService 创建聊天 Wails Service。
func NewChatService(rt *DeskRuntime) *ChatService {
	return &ChatService{rt: rt}
}

func (s *ChatService) ListConversations() ([]engine.ConversationRecord, error) {
	return s.rt.Core().ListConversations()
}

func (s *ChatService) OpenConversation(conversationID string, limit int) ([]engine.MessageRecord, error) {
	return s.rt.Core().OpenConversation(conversationID, limit)
}

func (s *ChatService) LoadOlderMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	return s.rt.Core().LoadOlderMessages(conversationID, beforeSeq, limit)
}

func (s *ChatService) SendText(conversationID, text string) (engine.MessageRecord, error) {
	return s.rt.Core().SendText(conversationID, text)
}

func (s *ChatService) SendMediaBytes(
	conversationID string,
	fileName string,
	mimeType string,
	mediaType string,
	dataBase64 string,
	width int,
	height int,
) (engine.MessageRecord, error) {
	return s.rt.Core().SendMediaBytes(conversationID, fileName, mimeType, mediaType, dataBase64, width, height)
}

func (s *ChatService) SendMediaFile(conversationID, filePath, mediaType string) (engine.MessageRecord, error) {
	return s.rt.Core().SendMediaFile(conversationID, filePath, mediaType)
}

func (s *ChatService) GetMediaDownloadURL(mediaID, variant string) (string, error) {
	return s.rt.Core().GetMediaDownloadURL(mediaID, variant)
}

func (s *ChatService) BatchGetMediaDownloadURLs(mediaIDs []string, variant string) (map[string]string, error) {
	return s.rt.Core().BatchGetMediaDownloadURLs(mediaIDs, variant)
}

func (s *ChatService) MarkRead(conversationID string, readSeq int64) error {
	return s.rt.Core().MarkRead(conversationID, readSeq)
}

func (s *ChatService) RevokeMessage(conversationID, serverMsgID, reason string) error {
	return s.rt.Core().RevokeMessage(conversationID, serverMsgID, reason)
}

func (s *ChatService) SendTyping(conversationID string, starting bool) error {
	return s.rt.Core().SendTyping(conversationID, starting)
}

func (s *ChatService) SetActiveConversation(conversationID string) {
	s.rt.Core().SetActiveConversation(conversationID)
}

func (s *ChatService) DeleteConversation(conversationID string) error {
	return s.rt.Core().DeleteConversation(conversationID)
}

func (s *ChatService) SetConversationPinned(conversationID string, pinned bool) error {
	return s.rt.Core().SetConversationPinned(conversationID, pinned)
}

func (s *ChatService) SetConversationReceiveOpt(conversationID string, receiveOpt int) error {
	return s.rt.Core().SetConversationReceiveOpt(conversationID, receiveOpt)
}

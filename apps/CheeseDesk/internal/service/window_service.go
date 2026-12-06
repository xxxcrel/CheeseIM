package service

// WindowService 暴露 Wails v3 多窗口、原生右键菜单、原生确认框、剪贴板、Dock 角标与托盘省内存控制。
type WindowService struct {
	rt *DeskRuntime
}

// NewWindowService 创建窗口与原生 macOS 交互 Wails Service。
func NewWindowService(rt *DeskRuntime) *WindowService {
	return &WindowService{rt: rt}
}

func (s *WindowService) OpenPopoutConversation(conversationID, title string) {
	s.rt.OpenPopoutConversation(conversationID, title)
}

func (s *WindowService) SetReleaseWebViewOnClose(enabled bool) {
	s.rt.SetReleaseWebViewOnClose(enabled)
}

func (s *WindowService) GetReleaseWebViewOnClose() bool {
	return s.rt.ReleaseWebViewOnClose()
}

// SetDockBadge 更新 macOS Dock 图标未读数字角标（<=0 清除）。
func (s *WindowService) SetDockBadge(unreadCount int) {
	s.rt.SetDockBadge(unreadCount)
}

// ShowConversationContextMenu 弹出原生 macOS 会话右键菜单。
func (s *WindowService) ShowConversationContextMenu(x, y int, convID, title string, pinned, muted bool, unreadCount int) {
	s.rt.ShowConversationContextMenu(x, y, convID, title, pinned, muted, unreadCount)
}

// ShowMessageContextMenu 弹出原生 macOS 消息气泡右键菜单。
func (s *WindowService) ShowMessageContextMenu(x, y int, convID, serverMsgID, content string, canRevoke bool) {
	s.rt.ShowMessageContextMenu(x, y, convID, serverMsgID, content, canRevoke)
}

// ConfirmAction 弹出原生 macOS Alert/Sheet 二次确认框。
func (s *WindowService) ConfirmAction(title, message, confirmLabel, cancelLabel string, warning bool) bool {
	return s.rt.ConfirmAction(title, message, confirmLabel, cancelLabel, warning)
}

// CopyText 使用原生剪贴板复制文本。
func (s *WindowService) CopyText(text string) bool {
	return s.rt.CopyText(text)
}

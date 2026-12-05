package service

// WindowService 暴露 Wails v3 多窗口与关闭释放 WebView 省内存控制。
type WindowService struct {
	rt *DeskRuntime
}

// NewWindowService 创建窗口管理 Wails Service。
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

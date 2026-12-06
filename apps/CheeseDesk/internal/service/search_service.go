package service

import "github.com/cheeseim/cheesedesk/internal/store"

// SearchService 基于本地 SQLite FTS5 提供毫秒级离线聊天记录检索。
type SearchService struct {
	rt *DeskRuntime
}

// NewSearchService 创建搜索 Wails Service。
func NewSearchService(rt *DeskRuntime) *SearchService {
	return &SearchService{rt: rt}
}

func (s *SearchService) SearchMessages(query, conversationID string, limit int) ([]store.SearchHit, error) {
	return s.rt.Core().SearchMessages(query, conversationID, limit)
}

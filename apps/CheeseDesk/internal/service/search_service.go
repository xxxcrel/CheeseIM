package service

import (
	"github.com/cheeseim/cheesedesk/internal/store"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// SearchService 基于本地 SQLite FTS5 提供毫秒级离线聊天记录检索。
type SearchService struct {
	rt *DeskRuntime
}

// NewSearchService 创建搜索 Wails Service。
func NewSearchService(rt *DeskRuntime) *SearchService {
	return &SearchService{rt: rt}
}

func (s *SearchService) SearchMessages(query, conversationID string, limit int) ([]store.SearchHit, error) {
	st := s.rt.SQLiteStore()
	if st == nil {
		return nil, engine.ErrStoreUnavailable
	}
	return st.SearchMessages(query, conversationID, limit)
}

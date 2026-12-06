package core

import (
	"github.com/cheeseim/cheesedesk/internal/store"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// SearchMessages 基于本地 SQLite FTS5 提供毫秒级离线聊天记录检索。
func (r *Runtime) SearchMessages(query, conversationID string, limit int) ([]store.SearchHit, error) {
	st := r.SQLiteStore()
	if st == nil {
		return nil, engine.ErrStoreUnavailable
	}
	return st.SearchMessages(query, conversationID, limit)
}

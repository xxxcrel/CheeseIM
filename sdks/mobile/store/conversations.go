package store

import (
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
)

// ListConversations 返回全部会话摘要（按置顶、更新时间降序、会话 ID 升序）。
func (s *MobileSQLiteStore) ListConversations() ([]engine.ConversationRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(`
		SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
		       c.unread_count, c.synced_max_seq, c.server_max_seq,
		       MAX(c.read_seq, COALESCE(w.read_seq, 0)),
		       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
		       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
		       c.pinned, c.not_notify, c.receive_opt,
		       COALESCE(cov.ranges_json, '[]')
		FROM conversations c
		LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
		LEFT JOIN coverage_ranges cov ON cov.conversation_id = c.conversation_id
		ORDER BY c.pinned DESC, c.updated_at DESC, c.conversation_id ASC
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var result []engine.ConversationRecord
	for rows.Next() {
		var item engine.ConversationRecord
		var pinned, notNotify int
		var rangesJSON string
		if err := rows.Scan(
			&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
			&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
			&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.ReadSeq,
			&item.PeerDeliveredSeq, &item.PeerReadSeq,
			&pinned, &notNotify, &item.ReceiveOpt,
			&rangesJSON,
		); err != nil {
			return nil, err
		}
		item.Pinned = pinned != 0
		item.NotNotify = notNotify != 0
		item.CoveredRanges = decodeCoveredRanges(rangesJSON)
		result = append(result, item)
	}
	return result, rows.Err()
}

// GetConversation 查询单个会话记录。
func (s *MobileSQLiteStore) GetConversation(conversationID string) (engine.ConversationRecord, bool, error) {
	if conversationID == "" {
		return engine.ConversationRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return engine.ConversationRecord{}, false, err
	}
	var item engine.ConversationRecord
	var pinned, notNotify int
	var rangesJSON string
	err := s.db.QueryRow(`
		SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
		       c.unread_count, c.synced_max_seq, c.server_max_seq,
		       MAX(c.read_seq, COALESCE(w.read_seq, 0)),
		       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
		       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
		       c.pinned, c.not_notify, c.receive_opt,
		       COALESCE(cov.ranges_json, '[]')
		FROM conversations c
		LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
		LEFT JOIN coverage_ranges cov ON cov.conversation_id = c.conversation_id
		WHERE c.conversation_id = ?
	`, conversationID).Scan(
		&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
		&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
		&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.ReadSeq,
		&item.PeerDeliveredSeq, &item.PeerReadSeq,
		&pinned, &notNotify, &item.ReceiveOpt,
		&rangesJSON,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return engine.ConversationRecord{}, false, nil
	}
	if err != nil {
		return engine.ConversationRecord{}, false, err
	}
	item.Pinned = pinned != 0
	item.NotNotify = notNotify != 0
	item.CoveredRanges = decodeCoveredRanges(rangesJSON)
	return item, true, nil
}

// GetConversationView 返回包含 read_seq、updated_at 和草稿的移动端会话视图。
func (s *MobileSQLiteStore) GetConversationView(conversationID string) (ConversationView, bool, error) {
	if conversationID == "" {
		return ConversationView{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return ConversationView{}, false, err
	}
	return s.getConversationViewLocked(conversationID)
}

func (s *MobileSQLiteStore) getConversationViewLocked(conversationID string) (ConversationView, bool, error) {
	var item ConversationView
	var pinned, notNotify int
	err := s.db.QueryRow(`
		SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
		       c.unread_count, c.synced_max_seq, c.server_max_seq,
		       MAX(c.read_seq, COALESCE(w.read_seq, 0)),
		       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
		       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
		       c.pinned, c.not_notify, c.receive_opt, c.updated_at,
		       COALESCE(d.content, '')
		FROM conversations c
		LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
		LEFT JOIN drafts d ON d.conversation_id = c.conversation_id
		WHERE c.conversation_id = ?
	`, conversationID).Scan(
		&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
		&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
		&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.ReadSeq,
		&item.PeerDeliveredSeq, &item.PeerReadSeq,
		&pinned, &notNotify, &item.ReceiveOpt, &item.UpdatedAt,
		&item.Draft,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return ConversationView{}, false, nil
	}
	if err != nil {
		return ConversationView{}, false, err
	}
	item.Pinned = pinned != 0
	item.NotNotify = notNotify != 0
	return item, true, nil
}

// ListConversationsPage 按 pinned DESC, updated_at DESC, conversation_id ASC 做复合游标分页。
func (s *MobileSQLiteStore) ListConversationsPage(afterCursor string, limit int) (ConversationPage, error) {
	if limit <= 0 {
		limit = 50
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return ConversationPage{}, err
	}

	var rows *sql.Rows
	var err error
	fetchLimit := limit + 1
	if afterCursor == "" {
		rows, err = s.db.Query(`
			SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
			       c.unread_count, c.synced_max_seq, c.server_max_seq,
			       MAX(c.read_seq, COALESCE(w.read_seq, 0)),
			       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
			       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
			       c.pinned, c.not_notify, c.receive_opt, c.updated_at,
			       COALESCE(d.content, '')
			FROM conversations c
			LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
			LEFT JOIN drafts d ON d.conversation_id = c.conversation_id
			ORDER BY c.pinned DESC, c.updated_at DESC, c.conversation_id ASC
			LIMIT ?
		`, fetchLimit)
	} else {
		cur, decErr := decodeConversationCursor(afterCursor)
		if decErr != nil {
			return ConversationPage{}, decErr
		}
		curPinned := boolToInt(cur.Pinned)
		rows, err = s.db.Query(`
			SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
			       c.unread_count, c.synced_max_seq, c.server_max_seq,
			       MAX(c.read_seq, COALESCE(w.read_seq, 0)),
			       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
			       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
			       c.pinned, c.not_notify, c.receive_opt, c.updated_at,
			       COALESCE(d.content, '')
			FROM conversations c
			LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
			LEFT JOIN drafts d ON d.conversation_id = c.conversation_id
			WHERE (c.pinned < ?)
			   OR (c.pinned = ? AND c.updated_at < ?)
			   OR (c.pinned = ? AND c.updated_at = ? AND c.conversation_id > ?)
			ORDER BY c.pinned DESC, c.updated_at DESC, c.conversation_id ASC
			LIMIT ?
		`, curPinned, curPinned, cur.UpdatedAt, curPinned, cur.UpdatedAt, cur.ConversationID, fetchLimit)
	}
	if err != nil {
		return ConversationPage{}, err
	}
	defer rows.Close()

	items := make([]ConversationView, 0, limit)
	for rows.Next() {
		var item ConversationView
		var pinned, notNotify int
		if err := rows.Scan(
			&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
			&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
			&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.ReadSeq,
			&item.PeerDeliveredSeq, &item.PeerReadSeq,
			&pinned, &notNotify, &item.ReceiveOpt, &item.UpdatedAt,
			&item.Draft,
		); err != nil {
			return ConversationPage{}, err
		}
		item.Pinned = pinned != 0
		item.NotNotify = notNotify != 0
		items = append(items, item)
	}
	if err := rows.Err(); err != nil {
		return ConversationPage{}, err
	}

	page := ConversationPage{Items: items}
	if len(items) > limit {
		page.HasMore = true
		page.Items = items[:limit]
		last := page.Items[limit-1]
		page.NextCursor = encodeConversationCursor(ConversationCursor{
			Pinned:         last.Pinned,
			UpdatedAt:      last.UpdatedAt,
			ConversationID: last.ConversationID,
		})
	}
	return page, nil
}

// UpsertConversations 批量写入或合并会话记录，保护单调水位与已有覆盖区间。
func (s *MobileSQLiteStore) UpsertConversations(items []engine.ConversationRecord) error {
	if len(items) == 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	for _, item := range items {
		if item.ConversationID == "" {
			continue
		}
		updatedAt := item.LastMessageTime
		if updatedAt == 0 {
			updatedAt = time.Now().UnixMilli()
		}
		if _, err := tx.Exec(`
			INSERT INTO conversations (
				conversation_id, title, subtitle, kind, last_msg_preview, last_msg_time,
				unread_count, synced_max_seq, server_max_seq, read_seq,
				peer_delivered_seq, peer_read_seq,
				pinned, not_notify, receive_opt, updated_at
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(conversation_id) DO UPDATE SET
				title = excluded.title,
				subtitle = excluded.subtitle,
				kind = excluded.kind,
				last_msg_preview = CASE WHEN excluded.last_msg_preview != '' THEN excluded.last_msg_preview ELSE conversations.last_msg_preview END,
				last_msg_time = MAX(conversations.last_msg_time, excluded.last_msg_time),
				unread_count = excluded.unread_count,
				synced_max_seq = MAX(conversations.synced_max_seq, excluded.synced_max_seq),
				server_max_seq = MAX(conversations.server_max_seq, excluded.server_max_seq),
				read_seq = MAX(conversations.read_seq, excluded.read_seq),
				peer_delivered_seq = MAX(conversations.peer_delivered_seq, excluded.peer_delivered_seq),
				peer_read_seq = MAX(conversations.peer_read_seq, excluded.peer_read_seq),
				pinned = excluded.pinned,
				not_notify = excluded.not_notify,
				receive_opt = excluded.receive_opt,
				updated_at = MAX(conversations.updated_at, excluded.updated_at)
		`,
			item.ConversationID, item.Title, item.Subtitle, item.Kind,
			item.LastMessagePreview, item.LastMessageTime, item.UnreadCount,
			item.SyncedMaxSeq, item.ServerMaxSeq, item.ReadSeq,
			item.PeerDeliveredSeq, item.PeerReadSeq,
			boolToInt(item.Pinned), boolToInt(item.NotNotify), item.ReceiveOpt, updatedAt,
		); err != nil {
			return err
		}

		if err := advanceControlWatermarksTx(tx, item.ConversationID, item.ReadSeq, item.PeerDeliveredSeq, item.PeerReadSeq); err != nil {
			return err
		}
		if len(item.CoveredRanges) > 0 {
			existing, err := getCoveredRangesTx(tx, item.ConversationID)
			if err != nil {
				return err
			}
			merged := imsync.NormalizeIntervals(append(existing, item.CoveredRanges...))
			if err := saveCoveredRangesTx(tx, item.ConversationID, merged); err != nil {
				return err
			}
		}
	}
	return tx.Commit()
}

// DeleteConversation 收起本地会话，保留控制水位、墓碑和未完成 outbox 关联消息的追溯边界。
func (s *MobileSQLiteStore) DeleteConversation(conversationID string) error {
	if conversationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	if _, err := tx.Exec(`DELETE FROM conversations WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	// 删除无待发任务的普通消息；保留关联未终结 outbox 的本地行供后续核对（§6.2.7）。
	if _, err := tx.Exec(`
		DELETE FROM messages
		WHERE conversation_id = ?
		  AND local_id NOT IN (
			SELECT local_id FROM message_outbox
			WHERE state IN ('queued', 'sending', 'broker_accepted', 'pending_confirm')
		  )
	`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM coverage_ranges WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM pending_delivery_acks WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	return tx.Commit()
}

// MarkConversationRead 按已阅读边界推进本端 read_seq，保留边界之后新到达的未读数（R18）。
func (s *MobileSQLiteStore) MarkConversationRead(conversationID string, readSeq int64) (ConversationView, error) {
	if conversationID == "" || readSeq <= 0 {
		return ConversationView{}, fmt.Errorf("%w: conversationID and positive readSeq required", engine.ErrInvalidArgument)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return ConversationView{}, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return ConversationView{}, err
	}
	defer tx.Rollback()

	if err := advanceControlWatermarksTx(tx, conversationID, readSeq, 0, 0); err != nil {
		return ConversationView{}, err
	}
	// 仅统计 readSeq 之后尚未阅读的他人正式消息作为剩余未读。
	var remaining int
	if err := tx.QueryRow(`
		SELECT COUNT(1) FROM messages
		WHERE conversation_id = ? AND seq > ? AND self = 0 AND revoked = 0
	`, conversationID, readSeq).Scan(&remaining); err != nil {
		return ConversationView{}, err
	}
	if _, err := tx.Exec(`
		UPDATE conversations
		SET read_seq = MAX(read_seq, ?),
		    unread_count = ?
		WHERE conversation_id = ?
	`, readSeq, remaining, conversationID); err != nil {
		return ConversationView{}, err
	}
	if err := tx.Commit(); err != nil {
		return ConversationView{}, err
	}
	view, _, err := s.getConversationViewLocked(conversationID)
	return view, err
}

// GetDraft 读取会话草稿。
func (s *MobileSQLiteStore) GetDraft(conversationID string) (DraftRecord, bool, error) {
	if conversationID == "" {
		return DraftRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return DraftRecord{}, false, err
	}
	var d DraftRecord
	err := s.db.QueryRow(`
		SELECT conversation_id, content, updated_at FROM drafts WHERE conversation_id = ?
	`, conversationID).Scan(&d.ConversationID, &d.Content, &d.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return DraftRecord{}, false, nil
	}
	if err != nil {
		return DraftRecord{}, false, err
	}
	return d, true, nil
}

// SetDraft 写入或清空会话草稿。
func (s *MobileSQLiteStore) SetDraft(conversationID, content string) error {
	if conversationID == "" {
		return fmt.Errorf("%w: conversationID required", engine.ErrInvalidArgument)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	if content == "" {
		_, err := s.db.Exec(`DELETE FROM drafts WHERE conversation_id = ?`, conversationID)
		return err
	}
	_, err := s.db.Exec(`
		INSERT INTO drafts(conversation_id, content, updated_at)
		VALUES (?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			content = excluded.content,
			updated_at = excluded.updated_at
	`, conversationID, content, time.Now().UnixMilli())
	return err
}

// ClearDraft 删除指定会话的草稿。
func (s *MobileSQLiteStore) ClearDraft(conversationID string) error {
	return s.SetDraft(conversationID, "")
}

func advanceControlWatermarksTx(tx *sql.Tx, conversationID string, readSeq, peerDeliveredSeq, peerReadSeq int64) error {
	_, err := tx.Exec(`
		INSERT INTO control_watermarks(conversation_id, read_seq, peer_delivered_seq, peer_read_seq)
		VALUES (?, ?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			read_seq = MAX(control_watermarks.read_seq, excluded.read_seq),
			peer_delivered_seq = MAX(control_watermarks.peer_delivered_seq, excluded.peer_delivered_seq),
			peer_read_seq = MAX(control_watermarks.peer_read_seq, excluded.peer_read_seq)
	`, conversationID, readSeq, peerDeliveredSeq, peerReadSeq)
	return err
}

func encodeConversationCursor(c ConversationCursor) string {
	raw, _ := json.Marshal(c)
	return base64.RawURLEncoding.EncodeToString(raw)
}

func decodeConversationCursor(token string) (ConversationCursor, error) {
	raw, err := base64.RawURLEncoding.DecodeString(token)
	if err != nil {
		return ConversationCursor{}, fmt.Errorf("%w: %v", ErrInvalidCursor, err)
	}
	var cur ConversationCursor
	if err := json.Unmarshal(raw, &cur); err != nil || cur.ConversationID == "" {
		return ConversationCursor{}, ErrInvalidCursor
	}
	return cur, nil
}

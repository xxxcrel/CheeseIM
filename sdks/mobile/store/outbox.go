package store

import (
	"database/sql"
	"errors"
	"fmt"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// EnqueueOutboxAtomic 实现 engine.OutboxStore：同事务写入消息、Outbox 记录、更新会话预览并可选清空草稿。
// 若 intent_id 已存在且载荷或目标会话不同，返回 ErrPayloadConflict；同载荷幂等返回已有记录。
func (s *MobileSQLiteStore) EnqueueOutboxAtomic(msg engine.MessageRecord, entry engine.OutboxEntry, clearDraft bool) (engine.MessageRecord, engine.OutboxEntry, error) {
	if entry.ConversationID == "" {
		entry.ConversationID = msg.ConversationID
	}
	if entry.SenderID == "" {
		entry.SenderID = msg.SenderID
	}
	if entry.ClientMsgID == "" {
		entry.ClientMsgID = msg.ClientMsgID
	}
	if entry.IntentID == "" {
		entry.IntentID = entry.ClientMsgID
	}
	if entry.Content == "" {
		entry.Content = msg.Content
	}
	if entry.ContentType == 0 {
		entry.ContentType = msg.ContentType
	}
	if entry.ContentType == 0 {
		entry.ContentType = 101
	}
	if entry.ConversationID == "" || entry.SenderID == "" {
		return engine.MessageRecord{}, engine.OutboxEntry{}, fmt.Errorf("%w: conversationID and senderID required", engine.ErrInvalidArgument)
	}
	if len(entry.ClientMsgID) > MaxClientMsgIDBytes {
		return engine.MessageRecord{}, engine.OutboxEntry{}, fmt.Errorf("%w: len=%d max=%d", ErrClientMsgIDTooLong, len(entry.ClientMsgID), MaxClientMsgIDBytes)
	}
	now := entry.CreatedAt
	if now <= 0 {
		now = msg.SendTime
	}
	if now <= 0 {
		now = time.Now().UnixMilli()
	}
	if entry.State == "" {
		entry.State = engine.OutboxQueued
	}
	if entry.NextAttemptAt <= 0 {
		entry.NextAttemptAt = now
	}
	entry.CreatedAt = now
	entry.UpdatedAt = now

	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}

	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}
	defer tx.Rollback()

	if existingMsg, found, err := scanSingleMessageTx(tx, `SELECT `+messageSelectColumns+` FROM messages WHERE intent_id = ? LIMIT 1`, entry.IntentID); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	} else if found {
		if existingMsg.ConversationID != entry.ConversationID || existingMsg.Content != entry.Content {
			return engine.MessageRecord{}, engine.OutboxEntry{}, fmt.Errorf("%w: intentId=%s", ErrPayloadConflict, entry.IntentID)
		}
		existingEntry, _, err := getEngineOutboxByLocalIDTx(tx, existingMsg.LocalID)
		if err != nil {
			return engine.MessageRecord{}, engine.OutboxEntry{}, err
		}
		return existingMsg.toEngineRecord(), existingEntry, nil
	}

	if existingClient, found, err := scanSingleMessageTx(tx, `
		SELECT `+messageSelectColumns+` FROM messages
		WHERE conversation_id = ? AND sender_id = ? AND client_msg_id = ? LIMIT 1
	`, entry.ConversationID, entry.SenderID, entry.ClientMsgID); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	} else if found {
		if existingClient.Content != entry.Content || (existingClient.IntentID != "" && existingClient.IntentID != entry.IntentID) {
			return engine.MessageRecord{}, engine.OutboxEntry{}, fmt.Errorf("%w: clientMsgId=%s", ErrPayloadConflict, entry.ClientMsgID)
		}
		existingEntry, _, err := getEngineOutboxByLocalIDTx(tx, existingClient.LocalID)
		if err != nil {
			return engine.MessageRecord{}, engine.OutboxEntry{}, err
		}
		return existingClient.toEngineRecord(), existingEntry, nil
	}

	localID := entry.LocalID
	if localID == "" {
		localID = generateLocalID()
	}
	entry.LocalID = localID
	s.nextSeq++

	msgID := msg.ID
	if msgID == "" {
		msgID = entry.ClientMsgID
	}
	deliveryState := msg.DeliveryState
	if deliveryState == "" {
		deliveryState = string(entry.State)
	}
	if _, err := tx.Exec(`
		INSERT INTO messages (
			local_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, intent_id,
			sender_id, sender_label, content_type, content, self, send_time, create_time,
			status, delivery_state, error_code, error_reason,
			revoked, revoked_by, revoked_at, mutation_version, local_order
		) VALUES (?, ?, ?, 0, ?, '', ?, ?, ?, ?, ?, 1, ?, ?, 0, ?, 0, '', 0, '', 0, 0, ?)
	`,
		localID, msgID, entry.ConversationID, entry.ClientMsgID, entry.IntentID,
		entry.SenderID, msg.SenderLabel, entry.ContentType, entry.Content,
		now, now, deliveryState, s.nextSeq,
	); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}

	if _, err := tx.Exec(`
		INSERT INTO message_outbox (
			local_id, conversation_id, intent_id, sender_id, client_msg_id, server_msg_id,
			content_type, content, payload_json, state, attempt_count, max_attempts,
			next_attempt_at, last_error_code, last_error_reason, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, '', ?, ?, '', ?, ?, 5, ?, ?, ?, ?, ?)
	`,
		entry.LocalID, entry.ConversationID, entry.IntentID, entry.SenderID, entry.ClientMsgID,
		entry.ContentType, entry.Content, string(entry.State), entry.AttemptCount,
		entry.NextAttemptAt, entry.LastErrorCode, entry.LastErrorMsg, entry.CreatedAt, entry.UpdatedAt,
	); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}

	if _, err := tx.Exec(`
		INSERT INTO conversations(conversation_id, last_msg_preview, last_msg_time, updated_at)
		VALUES (?, ?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			last_msg_preview = excluded.last_msg_preview,
			last_msg_time = MAX(conversations.last_msg_time, excluded.last_msg_time),
			updated_at = MAX(conversations.updated_at, excluded.updated_at)
	`, entry.ConversationID, entry.Content, now, now); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}

	if clearDraft {
		if _, err := tx.Exec(`DELETE FROM drafts WHERE conversation_id = ?`, entry.ConversationID); err != nil {
			return engine.MessageRecord{}, engine.OutboxEntry{}, err
		}
	}

	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, engine.OutboxEntry{}, err
	}
	msg.ID = msgID
	msg.ConversationID = entry.ConversationID
	msg.ClientMsgID = entry.ClientMsgID
	msg.SenderID = entry.SenderID
	msg.ContentType = entry.ContentType
	msg.Content = entry.Content
	msg.Self = true
	msg.SendTime = now
	msg.CreateTime = now
	msg.DeliveryState = deliveryState
	return msg, entry, nil
}

// GetOutboxByIntent 实现 engine.OutboxStore：按 intent_id 查询待发记录。
func (s *MobileSQLiteStore) GetOutboxByIntent(intentID string) (engine.OutboxEntry, bool, error) {
	if intentID == "" {
		return engine.OutboxEntry{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return engine.OutboxEntry{}, false, err
	}
	var e engine.OutboxEntry
	var state string
	err := s.db.QueryRow(`SELECT `+engineOutboxSelectColumns+` FROM message_outbox WHERE intent_id = ? LIMIT 1`, intentID).Scan(
		&e.LocalID, &e.IntentID, &e.ConversationID, &e.SenderID, &e.ClientMsgID, &e.ServerMsgID,
		&e.ContentType, &e.Content, &state, &e.AttemptCount, &e.NextAttemptAt,
		&e.LastErrorCode, &e.LastErrorMsg, &e.CreatedAt, &e.UpdatedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return engine.OutboxEntry{}, false, nil
	}
	if err != nil {
		return engine.OutboxEntry{}, false, err
	}
	e.State = engine.OutboxState(state)
	return e, true, nil
}

// ListPendingOutbox 实现 engine.OutboxStore：通过 (state, next_attempt_at) 索引扫描全部未终结待发记录（R03）。
func (s *MobileSQLiteStore) ListPendingOutbox(limit int) ([]engine.OutboxEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	query := `
		SELECT ` + engineOutboxSelectColumns + `
		FROM message_outbox
		WHERE state IN ('queued', 'sending', 'broker_accepted', 'pending_confirm')
		ORDER BY next_attempt_at ASC, created_at ASC
	`
	var rows *sql.Rows
	var err error
	if limit > 0 {
		rows, err = s.db.Query(query+` LIMIT ?`, limit)
	} else {
		rows, err = s.db.Query(query)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []engine.OutboxEntry
	for rows.Next() {
		var e engine.OutboxEntry
		var state string
		if err := rows.Scan(
			&e.LocalID, &e.IntentID, &e.ConversationID, &e.SenderID, &e.ClientMsgID, &e.ServerMsgID,
			&e.ContentType, &e.Content, &state, &e.AttemptCount, &e.NextAttemptAt,
			&e.LastErrorCode, &e.LastErrorMsg, &e.CreatedAt, &e.UpdatedAt,
		); err != nil {
			return nil, err
		}
		e.State = engine.OutboxState(state)
		out = append(out, e)
	}
	return out, rows.Err()
}

// UpdateOutboxState 实现 engine.OutboxStore。
func (s *MobileSQLiteStore) UpdateOutboxState(localID string, state engine.OutboxState, serverMsgID string, attemptDelta int, nextAttemptAt int64, errCode int, errMsg string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	now := time.Now().UnixMilli()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	if _, err := tx.Exec(`
		UPDATE message_outbox
		SET state = ?,
		    server_msg_id = CASE WHEN ? != '' THEN ? ELSE server_msg_id END,
		    attempt_count = attempt_count + ?,
		    next_attempt_at = ?,
		    last_error_code = ?,
		    last_error_reason = ?,
		    updated_at = ?
		WHERE local_id = ?
	`, string(state), serverMsgID, serverMsgID, attemptDelta, nextAttemptAt, errCode, errMsg, now, localID); err != nil {
		return err
	}
	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = CASE WHEN ? != '' THEN ? ELSE server_msg_id END,
		    delivery_state = ?,
		    error_code = ?,
		    error_reason = ?
		WHERE local_id = ? AND seq = 0
	`, serverMsgID, serverMsgID, string(state), errCode, errMsg, localID); err != nil {
		return err
	}
	return tx.Commit()
}

// ResolveOutboxCommitted 实现 engine.OutboxStore：同事务回填 server_msg_id/seq 并移除对应 Outbox 行。
func (s *MobileSQLiteStore) ResolveOutboxCommitted(clientMsgID, serverMsgID string, seq int64) (engine.MessageRecord, bool, error) {
	if clientMsgID == "" && serverMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	defer tx.Rollback()

	var msg MessageView
	var found bool
	if clientMsgID != "" {
		msg, found, err = scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+` FROM messages
			WHERE self = 1 AND client_msg_id = ?
			ORDER BY local_order ASC LIMIT 1
		`, clientMsgID)
		if err != nil {
			return engine.MessageRecord{}, false, err
		}
	}
	if !found && serverMsgID != "" {
		msg, found, err = scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+` FROM messages
			WHERE self = 1 AND server_msg_id = ?
			LIMIT 1
		`, serverMsgID)
		if err != nil {
			return engine.MessageRecord{}, false, err
		}
	}
	if !found {
		return engine.MessageRecord{}, false, nil
	}

	if serverMsgID != "" {
		msg.ServerMsgID = serverMsgID
	}
	if seq > msg.Sequence {
		msg.Sequence = seq
	}
	msg.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
	msg.Status = sdktypes.MessageStatusAccepted
	msg.ErrorCode = 0
	msg.ErrorReason = ""

	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = ?, seq = ?, delivery_state = ?, status = ?, error_code = 0, error_reason = ''
		WHERE local_id = ?
	`, msg.ServerMsgID, msg.Sequence, msg.DeliveryState, msg.Status, msg.LocalID); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if _, err := tx.Exec(`DELETE FROM message_outbox WHERE local_id = ?`, msg.LocalID); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return msg.toEngineRecord(), true, nil
}

// DeleteOutbox 实现 engine.OutboxStore。
func (s *MobileSQLiteStore) DeleteOutbox(localID string) error {
	if localID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	_, err := s.db.Exec(`DELETE FROM message_outbox WHERE local_id = ?`, localID)
	return err
}

// EnqueueText 在同一事务内写入本地消息、Outbox 待发记录、更新会话预览并清空对应草稿。
// 返回 created=false 表示命中同一意图的幂等重复提交，直接返回原 local_id（R12）。
func (s *MobileSQLiteStore) EnqueueText(req EnqueueTextRequest) (MessageView, OutboxEntry, bool, error) {
	if req.ConversationID == "" || req.SenderID == "" {
		return MessageView{}, OutboxEntry{}, false, fmt.Errorf("%w: conversationID and senderID required", engine.ErrInvalidArgument)
	}
	if req.ClientMsgID == "" {
		generated, err := GenerateClientMsgID()
		if err != nil {
			return MessageView{}, OutboxEntry{}, false, err
		}
		req.ClientMsgID = generated
	}
	if len(req.ClientMsgID) > MaxClientMsgIDBytes {
		return MessageView{}, OutboxEntry{}, false, fmt.Errorf("%w: len=%d max=%d", ErrClientMsgIDTooLong, len(req.ClientMsgID), MaxClientMsgIDBytes)
	}
	if req.IntentID == "" {
		req.IntentID = req.ClientMsgID
	}
	if req.ContentType == 0 {
		req.ContentType = 101
	}
	now := req.SendTime
	if now <= 0 {
		now = time.Now().UnixMilli()
	}
	maxAttempts := req.MaxAttempts
	if maxAttempts <= 0 {
		maxAttempts = 5
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}

	tx, err := s.db.Begin()
	if err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}
	defer tx.Rollback()

	existingByIntent, found, err := scanSingleMessageTx(tx, `
		SELECT `+messageSelectColumns+` FROM messages WHERE intent_id = ? LIMIT 1
	`, req.IntentID)
	if err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}
	if found {
		if existingByIntent.ConversationID != req.ConversationID || existingByIntent.Content != req.Content {
			return MessageView{}, OutboxEntry{}, false, fmt.Errorf("%w: intentId=%s", ErrPayloadConflict, req.IntentID)
		}
		entry, _, err := getOutboxEntryTx(tx, existingByIntent.LocalID)
		if err != nil {
			return MessageView{}, OutboxEntry{}, false, err
		}
		return existingByIntent, entry, false, nil
	}

	existingByClient, found, err := scanSingleMessageTx(tx, `
		SELECT `+messageSelectColumns+` FROM messages
		WHERE conversation_id = ? AND sender_id = ? AND client_msg_id = ? LIMIT 1
	`, req.ConversationID, req.SenderID, req.ClientMsgID)
	if err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}
	if found {
		if existingByClient.Content != req.Content || (existingByClient.IntentID != "" && existingByClient.IntentID != req.IntentID) {
			return MessageView{}, OutboxEntry{}, false, fmt.Errorf("%w: clientMsgId=%s", ErrPayloadConflict, req.ClientMsgID)
		}
		entry, _, err := getOutboxEntryTx(tx, existingByClient.LocalID)
		if err != nil {
			return MessageView{}, OutboxEntry{}, false, err
		}
		return existingByClient, entry, false, nil
	}

	localID := generateLocalID()
	s.nextSeq++
	msg := MessageView{
		LocalID:        localID,
		ID:             req.ClientMsgID,
		ConversationID: req.ConversationID,
		ClientMsgID:    req.ClientMsgID,
		IntentID:       req.IntentID,
		SenderID:       req.SenderID,
		SenderLabel:    req.SenderLabel,
		ContentType:    req.ContentType,
		Content:        req.Content,
		Self:           true,
		SendTime:       now,
		CreateTime:     now,
		DeliveryState:  string(OutboxQueued),
		LocalOrder:     s.nextSeq,
	}
	if _, err := tx.Exec(`
		INSERT INTO messages (
			local_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, intent_id,
			sender_id, sender_label, content_type, content, self, send_time, create_time,
			status, delivery_state, error_code, error_reason,
			revoked, revoked_by, revoked_at, mutation_version, local_order
		) VALUES (?, ?, ?, 0, ?, '', ?, ?, ?, ?, ?, 1, ?, ?, 0, ?, 0, '', 0, '', 0, 0, ?)
	`,
		msg.LocalID, msg.ID, msg.ConversationID, msg.ClientMsgID, msg.IntentID,
		msg.SenderID, msg.SenderLabel, msg.ContentType, msg.Content,
		msg.SendTime, msg.CreateTime, msg.DeliveryState, msg.LocalOrder,
	); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}

	entry := OutboxEntry{
		LocalID:        localID,
		ConversationID: req.ConversationID,
		IntentID:       req.IntentID,
		ClientMsgID:    req.ClientMsgID,
		ContentType:    req.ContentType,
		Content:        req.Content,
		State:          OutboxQueued,
		MaxAttempts:    maxAttempts,
		NextAttemptAt:  now,
		CreatedAt:      now,
		UpdatedAt:      now,
	}
	if _, err := tx.Exec(`
		INSERT INTO message_outbox (
			local_id, conversation_id, intent_id, sender_id, client_msg_id, server_msg_id,
			content_type, content, payload_json, state, attempt_count, max_attempts,
			next_attempt_at, last_error_code, last_error_reason, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, '', ?, ?, '', ?, 0, ?, ?, 0, '', ?, ?)
	`,
		entry.LocalID, entry.ConversationID, entry.IntentID, req.SenderID, entry.ClientMsgID,
		entry.ContentType, entry.Content, string(entry.State), entry.MaxAttempts,
		entry.NextAttemptAt, entry.CreatedAt, entry.UpdatedAt,
	); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}

	if _, err := tx.Exec(`
		INSERT INTO conversations(conversation_id, last_msg_preview, last_msg_time, updated_at)
		VALUES (?, ?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			last_msg_preview = excluded.last_msg_preview,
			last_msg_time = MAX(conversations.last_msg_time, excluded.last_msg_time),
			updated_at = MAX(conversations.updated_at, excluded.updated_at)
	`, req.ConversationID, req.Content, now, now); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}

	if _, err := tx.Exec(`DELETE FROM drafts WHERE conversation_id = ?`, req.ConversationID); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}

	if err := tx.Commit(); err != nil {
		return MessageView{}, OutboxEntry{}, false, err
	}
	return msg, entry, true, nil
}

// GetOutboxEntry 按 local_id 查询单条移动端 Outbox 记录。
func (s *MobileSQLiteStore) GetOutboxEntry(localID string) (OutboxEntry, bool, error) {
	if localID == "" {
		return OutboxEntry{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return OutboxEntry{}, false, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return OutboxEntry{}, false, err
	}
	defer tx.Rollback()
	return getOutboxEntryTx(tx, localID)
}

// ListDueOutbox 查询已到下次尝试时间的待发记录。
func (s *MobileSQLiteStore) ListDueOutbox(nowMs int64, limit int) ([]OutboxEntry, error) {
	if limit <= 0 {
		limit = 50
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(`
		SELECT `+outboxSelectColumns+`
		FROM message_outbox
		WHERE state IN ('queued', 'sending', 'broker_accepted', 'pending_confirm')
		  AND next_attempt_at <= ?
		ORDER BY next_attempt_at ASC, created_at ASC
		LIMIT ?
	`, nowMs, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return scanOutboxRows(rows)
}

// BatchSendStatusIDs 将指定会话内所有待核对 client_msg_id 按每批最多 100 条切分（R12）。
func (s *MobileSQLiteStore) BatchSendStatusIDs(conversationID string) ([][]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(`
		SELECT client_msg_id FROM message_outbox
		WHERE conversation_id = ?
		  AND state IN ('queued', 'sending', 'broker_accepted', 'pending_confirm')
		ORDER BY created_at ASC, client_msg_id ASC
	`, conversationID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		if id != "" {
			ids = append(ids, id)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(ids) == 0 {
		return nil, nil
	}
	batches := make([][]string, 0, (len(ids)+SendStatusBatchSize-1)/SendStatusBatchSize)
	for i := 0; i < len(ids); i += SendStatusBatchSize {
		end := i + SendStatusBatchSize
		if end > len(ids) {
			end = len(ids)
		}
		batches = append(batches, ids[i:end])
	}
	return batches, nil
}

// MarkOutboxSending 在实际发包前持久登记发送尝试次数。
func (s *MobileSQLiteStore) MarkOutboxSending(localID string, nextAttemptAt int64) error {
	return s.UpdateOutboxState(localID, engine.OutboxSending, "", 1, nextAttemptAt, 0, "")
}

// MarkOutboxBrokerAccepted 记录网关受理回执，保留 Outbox 等待历史提交核对。
func (s *MobileSQLiteStore) MarkOutboxBrokerAccepted(localID, serverMsgID string, nextAttemptAt int64) error {
	return s.UpdateOutboxState(localID, engine.OutboxBrokerAccepted, serverMsgID, 0, nextAttemptAt, 0, "")
}

// MarkOutboxPendingConfirm 在超时/断线/重启后将未确认记录转入待核对态。
func (s *MobileSQLiteStore) MarkOutboxPendingConfirm(localID string, errCode int, errReason string, nextAttemptAt int64) error {
	return s.UpdateOutboxState(localID, engine.OutboxPendingConfirm, "", 0, nextAttemptAt, errCode, errReason)
}

// MarkOutboxCommitted 在同一事务内回填 server_msg_id/seq 并清理对应 Outbox 行。
func (s *MobileSQLiteStore) MarkOutboxCommitted(localID, serverMsgID string, seq int64) error {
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

	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = CASE WHEN ? != '' THEN ? ELSE server_msg_id END,
		    seq = CASE WHEN ? > seq THEN ? ELSE seq END,
		    delivery_state = ?,
		    status = ?,
		    error_code = 0,
		    error_reason = ''
		WHERE local_id = ?
	`, serverMsgID, serverMsgID, seq, seq, string(sdktypes.MessageDeliveryCommitted), sdktypes.MessageStatusAccepted, localID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM message_outbox WHERE local_id = ?`, localID); err != nil {
		return err
	}
	return tx.Commit()
}

// MarkOutboxRejected 终结尚未提交的记录为失败态，已提交记录拒绝覆盖（R04）。
func (s *MobileSQLiteStore) MarkOutboxRejected(localID string, errCode int, errReason string) error {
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

	msg, found, err := scanSingleMessageTx(tx, `SELECT `+messageSelectColumns+` FROM messages WHERE local_id = ?`, localID)
	if err != nil {
		return err
	}
	if !found || isCommittedMessage(msg) {
		return nil
	}
	if _, err := tx.Exec(`
		UPDATE messages
		SET delivery_state = ?, status = ?, error_code = ?, error_reason = ?
		WHERE local_id = ?
	`, string(sdktypes.MessageDeliveryFailed), sdktypes.MessageStatusFailed, errCode, errReason, localID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM message_outbox WHERE local_id = ?`, localID); err != nil {
		return err
	}
	return tx.Commit()
}

const engineOutboxSelectColumns = `
	local_id, intent_id, conversation_id, sender_id, client_msg_id, server_msg_id,
	content_type, content, state, attempt_count, next_attempt_at,
	last_error_code, last_error_reason, created_at, updated_at
`

const outboxSelectColumns = `
	local_id, conversation_id, intent_id, client_msg_id, server_msg_id,
	content_type, content, payload_json, state, attempt_count, max_attempts,
	next_attempt_at, last_error_code, last_error_reason, created_at, updated_at
`

func getEngineOutboxByLocalIDTx(tx *sql.Tx, localID string) (engine.OutboxEntry, bool, error) {
	var e engine.OutboxEntry
	var state string
	err := tx.QueryRow(`SELECT `+engineOutboxSelectColumns+` FROM message_outbox WHERE local_id = ?`, localID).Scan(
		&e.LocalID, &e.IntentID, &e.ConversationID, &e.SenderID, &e.ClientMsgID, &e.ServerMsgID,
		&e.ContentType, &e.Content, &state, &e.AttemptCount, &e.NextAttemptAt,
		&e.LastErrorCode, &e.LastErrorMsg, &e.CreatedAt, &e.UpdatedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return engine.OutboxEntry{}, false, nil
	}
	if err != nil {
		return engine.OutboxEntry{}, false, err
	}
	e.State = engine.OutboxState(state)
	return e, true, nil
}

func getOutboxEntryTx(tx *sql.Tx, localID string) (OutboxEntry, bool, error) {
	var e OutboxEntry
	var state string
	err := tx.QueryRow(`SELECT `+outboxSelectColumns+` FROM message_outbox WHERE local_id = ?`, localID).Scan(
		&e.LocalID, &e.ConversationID, &e.IntentID, &e.ClientMsgID, &e.ServerMsgID,
		&e.ContentType, &e.Content, &e.PayloadJSON, &state, &e.AttemptCount, &e.MaxAttempts,
		&e.NextAttemptAt, &e.LastErrorCode, &e.LastErrorReason, &e.CreatedAt, &e.UpdatedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return OutboxEntry{}, false, nil
	}
	if err != nil {
		return OutboxEntry{}, false, err
	}
	e.State = OutboxState(state)
	return e, true, nil
}

func scanOutboxRows(rows *sql.Rows) ([]OutboxEntry, error) {
	var out []OutboxEntry
	for rows.Next() {
		var e OutboxEntry
		var state string
		if err := rows.Scan(
			&e.LocalID, &e.ConversationID, &e.IntentID, &e.ClientMsgID, &e.ServerMsgID,
			&e.ContentType, &e.Content, &e.PayloadJSON, &state, &e.AttemptCount, &e.MaxAttempts,
			&e.NextAttemptAt, &e.LastErrorCode, &e.LastErrorReason, &e.CreatedAt, &e.UpdatedAt,
		); err != nil {
			return nil, err
		}
		e.State = OutboxState(state)
		out = append(out, e)
	}
	return out, rows.Err()
}

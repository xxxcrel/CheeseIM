package store

import (
	"database/sql"
	"errors"
	"sort"
	"strings"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// ListMessages 按 seq 升序返回会话消息页；beforeSeq <= 0 返回最新 limit 条。
func (s *MobileSQLiteStore) ListMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	window := MessageWindow{
		Mode:  MessageWindowLatest,
		Limit: limit,
	}
	if beforeSeq > 0 {
		window.Mode = MessageWindowBefore
		window.Seq = beforeSeq
	}
	page, err := s.ListMessagesWindow(conversationID, window)
	if err != nil {
		return nil, err
	}
	out := make([]engine.MessageRecord, len(page.Items))
	for i, v := range page.Items {
		out[i] = v.toEngineRecord()
	}
	return out, nil
}

// ListMessagesWindow 支持 latest / before / after / around 四种窗口查询模式。
// 无 seq 的本地待发消息独立排序并仅出现在 latest 视图末尾，不得作为历史翻页边界。
func (s *MobileSQLiteStore) ListMessagesWindow(conversationID string, window MessageWindow) (MessagePage, error) {
	if conversationID == "" {
		return MessagePage{}, nil
	}
	limit := window.Limit
	if limit <= 0 {
		limit = 50
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return MessagePage{}, err
	}

	mode := window.Mode
	if mode == "" {
		mode = MessageWindowLatest
	}

	var page MessagePage
	switch mode {
	case MessageWindowLatest:
		sequenced, hasBefore, err := s.querySequencedDescTx(conversationID, 0, limit)
		if err != nil {
			return MessagePage{}, err
		}
		reverseMessageViews(sequenced)
		unseq, err := s.queryUnsequencedTx(conversationID)
		if err != nil {
			return MessagePage{}, err
		}
		page.Items = append(sequenced, unseq...)
		page.HasBefore = hasBefore
		page.HasAfter = false
	case MessageWindowBefore:
		if window.Seq <= 0 {
			mode = MessageWindowLatest
			sequenced, hasBefore, err := s.querySequencedDescTx(conversationID, 0, limit)
			if err != nil {
				return MessagePage{}, err
			}
			reverseMessageViews(sequenced)
			unseq, err := s.queryUnsequencedTx(conversationID)
			if err != nil {
				return MessagePage{}, err
			}
			page.Items = append(sequenced, unseq...)
			page.HasBefore = hasBefore
			page.HasAfter = false
			break
		}
		sequenced, hasBefore, err := s.querySequencedDescTx(conversationID, window.Seq, limit)
		if err != nil {
			return MessagePage{}, err
		}
		reverseMessageViews(sequenced)
		page.Items = sequenced
		page.HasBefore = hasBefore
		if len(sequenced) > 0 {
			hasAfter, err := s.hasSequencedAfterTx(conversationID, sequenced[len(sequenced)-1].Sequence)
			if err != nil {
				return MessagePage{}, err
			}
			page.HasAfter = hasAfter
		}
	case MessageWindowAfter:
		sequenced, hasAfter, err := s.querySequencedAscTx(conversationID, window.Seq, limit)
		if err != nil {
			return MessagePage{}, err
		}
		page.Items = sequenced
		page.HasAfter = hasAfter
		if len(sequenced) > 0 {
			hasBefore, err := s.hasSequencedBeforeTx(conversationID, sequenced[0].Sequence)
			if err != nil {
				return MessagePage{}, err
			}
			page.HasBefore = hasBefore
		}
	case MessageWindowAround:
		target := window.Target
		if target <= 0 {
			target = window.Seq
		}
		half := limit / 2
		if half <= 0 {
			half = 1
		}
		before, hasBefore, err := s.querySequencedDescTx(conversationID, target, half)
		if err != nil {
			return MessagePage{}, err
		}
		reverseMessageViews(before)
		after, hasAfter, err := s.querySequencedAscTx(conversationID, target, limit-len(before))
		if err != nil {
			return MessagePage{}, err
		}
		page.Items = append(before, after...)
		page.HasBefore = hasBefore
		page.HasAfter = hasAfter
	}

	for _, item := range page.Items {
		if item.Sequence <= 0 {
			continue
		}
		if page.MinSeq == 0 || item.Sequence < page.MinSeq {
			page.MinSeq = item.Sequence
		}
		if item.Sequence > page.MaxSeq {
			page.MaxSeq = item.Sequence
		}
	}
	return page, nil
}

// GetMaxMessageSeq 返回会话内本地已落盘的最大正式 seq。
func (s *MobileSQLiteStore) GetMaxMessageSeq(conversationID string) (int64, error) {
	if conversationID == "" {
		return 0, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return 0, err
	}
	var maxSeq int64
	if err := s.db.QueryRow(`SELECT COALESCE(MAX(seq), 0) FROM messages WHERE conversation_id = ?`, conversationID).Scan(&maxSeq); err != nil {
		return 0, err
	}
	return maxSeq, nil
}

// UpsertMessages 批量合并消息，保持既有 local_id 稳定并应用墓碑保护。
func (s *MobileSQLiteStore) UpsertMessages(conversationID string, msgs []engine.MessageRecord) ([]engine.MessageRecord, error) {
	if len(msgs) == 0 {
		return nil, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	out := make([]engine.MessageRecord, 0, len(msgs))
	for _, msg := range msgs {
		if msg.ConversationID == "" {
			msg.ConversationID = conversationID
		}
		saved, err := s.upsertMessageTx(tx, msg)
		if err != nil {
			return nil, err
		}
		out = append(out, saved.toEngineRecord())
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return out, nil
}

// ApplySendAck 仅匹配 self=1 且 client_msg_id 相同的消息，合并已先到达的同 server_msg_id 回显。
func (s *MobileSQLiteStore) ApplySendAck(clientMsgID, serverMsgID string) (engine.MessageRecord, bool, error) {
	if clientMsgID == "" {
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

	row, found, err := scanSingleMessageTx(tx, `
		SELECT `+messageSelectColumns+`
		FROM messages
		WHERE self = 1 AND client_msg_id = ?
		ORDER BY local_order ASC
		LIMIT 1
	`, clientMsgID)
	if err != nil || !found {
		return engine.MessageRecord{}, false, err
	}

	// 若同 server_msg_id 的正式回显已先行落盘，合并其 seq 并删除重复行以维持唯一约束与稳定 local_id。
	if serverMsgID != "" {
		dup, dupFound, err := scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+`
			FROM messages
			WHERE conversation_id = ? AND server_msg_id = ? AND local_id != ?
			LIMIT 1
		`, row.ConversationID, serverMsgID, row.LocalID)
		if err != nil {
			return engine.MessageRecord{}, false, err
		}
		if dupFound {
			if dup.Sequence > row.Sequence {
				row.Sequence = dup.Sequence
			}
			if dup.CreateTime > 0 {
				row.CreateTime = dup.CreateTime
			}
			if dup.Revoked && dup.MutationVersion >= row.MutationVersion {
				row.Revoked = true
				row.Content = engine.RevokedPlaceholder
				row.RevokedBy = dup.RevokedBy
				row.RevokedAt = dup.RevokedAt
				row.MutationVersion = dup.MutationVersion
			}
			if _, err := tx.Exec(`DELETE FROM messages WHERE local_id = ?`, dup.LocalID); err != nil {
				return engine.MessageRecord{}, false, err
			}
		}
	}

	row.ServerMsgID = serverMsgID
	if row.DeliveryState == "" ||
		row.DeliveryState == string(sdktypes.MessageDeliverySending) ||
		row.DeliveryState == string(OutboxQueued) {
		row.DeliveryState = string(sdktypes.MessageDeliveryBrokerAccepted)
		row.Status = sdktypes.MessageStatusAccepted
	}
	if row.Sequence > 0 && row.DeliveryState == string(sdktypes.MessageDeliveryBrokerAccepted) {
		row.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
		row.Status = sdktypes.MessageStatusAccepted
	}
	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = ?, seq = ?, create_time = ?, delivery_state = ?, status = ?,
		    revoked = ?, content = ?, revoked_by = ?, revoked_at = ?, mutation_version = ?
		WHERE local_id = ?
	`, row.ServerMsgID, row.Sequence, row.CreateTime, row.DeliveryState, row.Status,
		boolToInt(row.Revoked), row.Content, row.RevokedBy, row.RevokedAt, row.MutationVersion,
		row.LocalID,
	); err != nil {
		return engine.MessageRecord{}, false, err
	}

	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return row.toEngineRecord(), true, nil
}

// ApplySendRejected 收敛尚未提交的自发消息为失败态；严禁覆盖已提交的消息（R04）。
func (s *MobileSQLiteStore) ApplySendRejected(update sdktypes.MessageSendRejectedUpdate, currentUserID string) (engine.MessageRecord, bool, error) {
	if update.ConversationID == "" {
		return engine.MessageRecord{}, false, nil
	}
	if update.ClientMsgID == "" && update.ServerMsgID == "" {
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

	var row MessageView
	var found bool
	if update.ServerMsgID != "" {
		row, found, err = scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+`
			FROM messages
			WHERE conversation_id = ? AND self = 1 AND server_msg_id = ?
			LIMIT 1
		`, update.ConversationID, update.ServerMsgID)
		if err != nil {
			return engine.MessageRecord{}, false, err
		}
	}
	clientID := update.ClientMsgID
	if !found && clientID != "" {
		row, found, err = scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+`
			FROM messages
			WHERE conversation_id = ? AND self = 1 AND client_msg_id = ?
			LIMIT 1
		`, update.ConversationID, clientID)
		if err != nil {
			return engine.MessageRecord{}, false, err
		}
	}
	if !found {
		return engine.MessageRecord{}, false, nil
	}
	if currentUserID != "" && row.SenderID != "" && row.SenderID != currentUserID {
		return engine.MessageRecord{}, false, nil
	}
	// 迟到拒收不得覆盖已提交、已送达或已读的权威结果（R04）。
	if isCommittedMessage(row) {
		return row.toEngineRecord(), false, nil
	}

	row.DeliveryState = string(sdktypes.MessageDeliveryFailed)
	row.Status = sdktypes.MessageStatusFailed
	row.ErrorCode = update.Code
	row.ErrorReason = update.Reason
	if update.ServerMsgID != "" && row.ServerMsgID == "" {
		row.ServerMsgID = update.ServerMsgID
	}

	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = ?, delivery_state = ?, status = ?, error_code = ?, error_reason = ?
		WHERE local_id = ?
	`, row.ServerMsgID, row.DeliveryState, row.Status, row.ErrorCode, row.ErrorReason, row.LocalID); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if _, err := tx.Exec(`
		UPDATE message_outbox
		SET state = ?, last_error_code = ?, last_error_reason = ?, updated_at = ?
		WHERE local_id = ? AND state != ?
	`, string(engine.OutboxFailed), update.Code, update.Reason, update.RejectedAt, row.LocalID, "committed"); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return row.toEngineRecord(), true, nil
}

// UpdatePeerDelivered 推进对端送达水位并更新规范单聊自发消息状态（已读优先于已送达）。
func (s *MobileSQLiteStore) UpdatePeerDelivered(conversationID string, deliveredSeq int64) error {
	if conversationID == "" || deliveredSeq <= 0 {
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

	if err := advanceControlWatermarksTx(tx, conversationID, 0, deliveredSeq, 0); err != nil {
		return err
	}
	if _, err := tx.Exec(`
		UPDATE conversations SET peer_delivered_seq = MAX(peer_delivered_seq, ?) WHERE conversation_id = ?
	`, deliveredSeq, conversationID); err != nil {
		return err
	}
	if strings.HasPrefix(conversationID, "s:") {
		if _, err := tx.Exec(`
			UPDATE messages
			SET delivery_state = ?
			WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ?
			  AND delivery_state != ?
		`, string(sdktypes.MessageDeliveryDelivered), conversationID, deliveredSeq, string(sdktypes.MessageDeliveryRead)); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// UpdatePeerRead 推进对端已读水位并更新规范单聊自发消息为已读态。
func (s *MobileSQLiteStore) UpdatePeerRead(conversationID string, readSeq int64) error {
	if conversationID == "" || readSeq <= 0 {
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

	if err := advanceControlWatermarksTx(tx, conversationID, 0, readSeq, readSeq); err != nil {
		return err
	}
	if _, err := tx.Exec(`
		UPDATE conversations
		SET peer_read_seq = MAX(peer_read_seq, ?),
		    peer_delivered_seq = MAX(peer_delivered_seq, ?)
		WHERE conversation_id = ?
	`, readSeq, readSeq, conversationID); err != nil {
		return err
	}
	if strings.HasPrefix(conversationID, "s:") {
		if _, err := tx.Exec(`
			UPDATE messages
			SET delivery_state = ?
			WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ?
		`, string(sdktypes.MessageDeliveryRead), conversationID, readSeq); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// upsertMessageTx 在同一事务内按 server_msg_id / (sender_id, client_msg_id) / seq 匹配合并，保持原 local_id。
func (s *MobileSQLiteStore) upsertMessageTx(tx *sql.Tx, msg engine.MessageRecord) (MessageView, error) {
	// 检查是否已有撤回墓碑，防止乱序到达的原消息复活正文（R06）。
	if msg.ServerMsgID != "" {
		var tVersion int64
		var tBy string
		var tAt int64
		err := tx.QueryRow(`
			SELECT mutation_version, revoked_by, revoked_at
			FROM tombstones WHERE conversation_id = ? AND server_msg_id = ?
		`, msg.ConversationID, msg.ServerMsgID).Scan(&tVersion, &tBy, &tAt)
		if err == nil && tVersion >= msg.MutationVersion {
			msg.Revoked = true
			msg.Content = engine.RevokedPlaceholder
			msg.RevokedBy = tBy
			msg.RevokedAt = tAt
			msg.MutationVersion = tVersion
		}
	}

	existing, found, err := findExistingMessageTx(tx, msg)
	if err != nil {
		return MessageView{}, err
	}

	if found {
		merged := mergeMessageView(existing, msg)
		// 合并后若触发了已有 seq 或 server_msg_id 的其它重复行，移除多余行保留最早的 local_id。
		if merged.Sequence > 0 {
			if _, err := tx.Exec(`
				DELETE FROM messages
				WHERE conversation_id = ? AND seq = ? AND local_id != ?
			`, merged.ConversationID, merged.Sequence, merged.LocalID); err != nil {
				return MessageView{}, err
			}
		}
		if merged.ServerMsgID != "" {
			if _, err := tx.Exec(`
				DELETE FROM messages
				WHERE conversation_id = ? AND server_msg_id = ? AND local_id != ?
			`, merged.ConversationID, merged.ServerMsgID, merged.LocalID); err != nil {
				return MessageView{}, err
			}
		}
		if _, err := tx.Exec(`
			UPDATE messages
			SET msg_id = ?, seq = ?, client_msg_id = ?, server_msg_id = ?, sender_id = ?, sender_label = ?,
			    content_type = ?, content = ?, self = ?, send_time = ?, create_time = ?,
			    status = ?, delivery_state = ?, error_code = ?, error_reason = ?,
			    revoked = ?, revoked_by = ?, revoked_at = ?, mutation_version = ?
			WHERE local_id = ?
		`,
			merged.ID, merged.Sequence, merged.ClientMsgID, merged.ServerMsgID,
			merged.SenderID, merged.SenderLabel, merged.ContentType, merged.Content,
			boolToInt(merged.Self), merged.SendTime, merged.CreateTime,
			merged.Status, merged.DeliveryState, merged.ErrorCode, merged.ErrorReason,
			boolToInt(merged.Revoked), merged.RevokedBy, merged.RevokedAt, merged.MutationVersion,
			merged.LocalID,
		); err != nil {
			return MessageView{}, err
		}
		return merged, nil
	}

	localID := generateLocalID()
	s.nextSeq++
	msgID := msg.ID
	if msgID == "" {
		if msg.ServerMsgID != "" {
			msgID = msg.ServerMsgID
		} else if msg.ClientMsgID != "" {
			msgID = msg.ClientMsgID
		} else {
			msgID = localID
		}
	}
	view := MessageView{
		LocalID:         localID,
		ID:              msgID,
		ConversationID:  msg.ConversationID,
		Sequence:        msg.Sequence,
		ClientMsgID:     msg.ClientMsgID,
		ServerMsgID:     msg.ServerMsgID,
		SenderID:        msg.SenderID,
		SenderLabel:     msg.SenderLabel,
		ContentType:     msg.ContentType,
		Content:         msg.Content,
		Self:            msg.Self,
		SendTime:        msg.SendTime,
		CreateTime:      msg.CreateTime,
		Status:          msg.Status,
		DeliveryState:   msg.DeliveryState,
		ErrorCode:       msg.ErrorCode,
		ErrorReason:     msg.ErrorReason,
		Revoked:         msg.Revoked,
		RevokedBy:       msg.RevokedBy,
		RevokedAt:       msg.RevokedAt,
		MutationVersion: msg.MutationVersion,
		LocalOrder:      s.nextSeq,
	}
	if _, err := tx.Exec(`
		INSERT INTO messages (
			local_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, intent_id,
			sender_id, sender_label, content_type, content, self, send_time, create_time,
			status, delivery_state, error_code, error_reason,
			revoked, revoked_by, revoked_at, mutation_version, local_order
		) VALUES (?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`,
		view.LocalID, view.ID, view.ConversationID, view.Sequence, view.ClientMsgID, view.ServerMsgID,
		view.SenderID, view.SenderLabel, view.ContentType, view.Content, boolToInt(view.Self),
		view.SendTime, view.CreateTime, view.Status, view.DeliveryState, view.ErrorCode, view.ErrorReason,
		boolToInt(view.Revoked), view.RevokedBy, view.RevokedAt, view.MutationVersion, view.LocalOrder,
	); err != nil {
		return MessageView{}, err
	}
	return view, nil
}

func findExistingMessageTx(tx *sql.Tx, msg engine.MessageRecord) (MessageView, bool, error) {
	if msg.ServerMsgID != "" {
		if row, ok, err := scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+` FROM messages
			WHERE conversation_id = ? AND server_msg_id = ? LIMIT 1
		`, msg.ConversationID, msg.ServerMsgID); err != nil || ok {
			return row, ok, err
		}
	}
	if msg.ClientMsgID != "" {
		if row, ok, err := scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+` FROM messages
			WHERE conversation_id = ? AND sender_id = ? AND client_msg_id = ? LIMIT 1
		`, msg.ConversationID, msg.SenderID, msg.ClientMsgID); err != nil || ok {
			return row, ok, err
		}
	}
	if msg.Sequence > 0 {
		if row, ok, err := scanSingleMessageTx(tx, `
			SELECT `+messageSelectColumns+` FROM messages
			WHERE conversation_id = ? AND seq = ? LIMIT 1
		`, msg.ConversationID, msg.Sequence); err != nil || ok {
			return row, ok, err
		}
	}
	return MessageView{}, false, nil
}

func mergeMessageView(existing MessageView, incoming engine.MessageRecord) MessageView {
	out := existing
	if incoming.Sequence > out.Sequence {
		out.Sequence = incoming.Sequence
	}
	if incoming.ServerMsgID != "" {
		out.ServerMsgID = incoming.ServerMsgID
	}
	if incoming.ClientMsgID != "" && out.ClientMsgID == "" {
		out.ClientMsgID = incoming.ClientMsgID
	}
	if incoming.ID != "" {
		out.ID = incoming.ID
	} else if out.ServerMsgID != "" {
		out.ID = out.ServerMsgID
	}
	if incoming.SenderID != "" && out.SenderID == "" {
		out.SenderID = incoming.SenderID
	}
	if incoming.SenderLabel != "" {
		out.SenderLabel = incoming.SenderLabel
	}
	if incoming.ContentType != 0 {
		out.ContentType = incoming.ContentType
	}
	if incoming.SendTime > 0 && out.SendTime == 0 {
		out.SendTime = incoming.SendTime
	}
	if incoming.CreateTime > 0 {
		out.CreateTime = incoming.CreateTime
	}
	if incoming.Revoked || out.Revoked {
		if incoming.Revoked && incoming.MutationVersion >= out.MutationVersion {
			out.Revoked = true
			out.Content = engine.RevokedPlaceholder
			out.RevokedBy = incoming.RevokedBy
			out.RevokedAt = incoming.RevokedAt
			out.MutationVersion = incoming.MutationVersion
		}
	} else if incoming.Content != "" {
		out.Content = incoming.Content
	}
	if incoming.Self {
		out.Self = true
	}
	// 已提交权威态不得被较低优先级状态回退。
	if !isCommittedMessage(out) {
		if incoming.DeliveryState != "" {
			out.DeliveryState = incoming.DeliveryState
		}
		if incoming.Status != 0 {
			out.Status = incoming.Status
		}
		out.ErrorCode = incoming.ErrorCode
		out.ErrorReason = incoming.ErrorReason
	} else if incoming.DeliveryState == string(sdktypes.MessageDeliveryRead) ||
		(incoming.DeliveryState == string(sdktypes.MessageDeliveryDelivered) && out.DeliveryState != string(sdktypes.MessageDeliveryRead)) {
		out.DeliveryState = incoming.DeliveryState
	}
	if out.Sequence > 0 && (out.DeliveryState == "" ||
		out.DeliveryState == string(sdktypes.MessageDeliverySending) ||
		out.DeliveryState == string(sdktypes.MessageDeliveryBrokerAccepted) ||
		out.DeliveryState == string(engine.OutboxQueued)) {
		out.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
		out.Status = sdktypes.MessageStatusAccepted
	}
	return out
}

func isCommittedMessage(m MessageView) bool {
	if m.Sequence > 0 {
		return true
	}
	switch m.DeliveryState {
	case string(sdktypes.MessageDeliveryCommitted),
		string(sdktypes.MessageDeliveryDelivered),
		string(sdktypes.MessageDeliveryRead):
		return true
	default:
		return false
	}
}

const messageSelectColumns = `
	local_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, intent_id,
	sender_id, sender_label, content_type, content, self, send_time, create_time,
	status, delivery_state, error_code, error_reason,
	revoked, revoked_by, revoked_at, mutation_version, local_order
`

func scanMessageRow(scanner interface{ Scan(dest ...any) error }) (MessageView, error) {
	var m MessageView
	var selfInt, revokedInt int
	err := scanner.Scan(
		&m.LocalID, &m.ID, &m.ConversationID, &m.Sequence, &m.ClientMsgID, &m.ServerMsgID, &m.IntentID,
		&m.SenderID, &m.SenderLabel, &m.ContentType, &m.Content, &selfInt, &m.SendTime, &m.CreateTime,
		&m.Status, &m.DeliveryState, &m.ErrorCode, &m.ErrorReason,
		&revokedInt, &m.RevokedBy, &m.RevokedAt, &m.MutationVersion, &m.LocalOrder,
	)
	if err != nil {
		return MessageView{}, err
	}
	m.Self = selfInt != 0
	m.Revoked = revokedInt != 0
	return m, nil
}

func scanSingleMessageTx(tx *sql.Tx, query string, args ...any) (MessageView, bool, error) {
	m, err := scanMessageRow(tx.QueryRow(query, args...))
	if errors.Is(err, sql.ErrNoRows) {
		return MessageView{}, false, nil
	}
	if err != nil {
		return MessageView{}, false, err
	}
	return m, true, nil
}

func (s *MobileSQLiteStore) querySequencedDescTx(conversationID string, beforeSeq int64, limit int) ([]MessageView, bool, error) {
	var rows *sql.Rows
	var err error
	fetch := limit + 1
	if beforeSeq > 0 {
		rows, err = s.db.Query(`
			SELECT `+messageSelectColumns+` FROM messages
			WHERE conversation_id = ? AND seq > 0 AND seq < ?
			ORDER BY seq DESC LIMIT ?
		`, conversationID, beforeSeq, fetch)
	} else {
		rows, err = s.db.Query(`
			SELECT `+messageSelectColumns+` FROM messages
			WHERE conversation_id = ? AND seq > 0
			ORDER BY seq DESC LIMIT ?
		`, conversationID, fetch)
	}
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()
	items := make([]MessageView, 0, fetch)
	for rows.Next() {
		m, err := scanMessageRow(rows)
		if err != nil {
			return nil, false, err
		}
		items = append(items, m)
	}
	if err := rows.Err(); err != nil {
		return nil, false, err
	}
	hasMore := len(items) > limit
	if hasMore {
		items = items[:limit]
	}
	return items, hasMore, nil
}

func (s *MobileSQLiteStore) querySequencedAscTx(conversationID string, afterSeq int64, limit int) ([]MessageView, bool, error) {
	fetch := limit + 1
	rows, err := s.db.Query(`
		SELECT `+messageSelectColumns+` FROM messages
		WHERE conversation_id = ? AND seq > 0 AND seq >= ?
		ORDER BY seq ASC LIMIT ?
	`, conversationID, afterSeq, fetch)
	if err != nil {
		return nil, false, err
	}
	defer rows.Close()
	items := make([]MessageView, 0, fetch)
	for rows.Next() {
		m, err := scanMessageRow(rows)
		if err != nil {
			return nil, false, err
		}
		items = append(items, m)
	}
	if err := rows.Err(); err != nil {
		return nil, false, err
	}
	hasMore := len(items) > limit
	if hasMore {
		items = items[:limit]
	}
	return items, hasMore, nil
}

func (s *MobileSQLiteStore) queryUnsequencedTx(conversationID string) ([]MessageView, error) {
	rows, err := s.db.Query(`
		SELECT `+messageSelectColumns+` FROM messages
		WHERE conversation_id = ? AND seq = 0
		ORDER BY local_order ASC
	`, conversationID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var items []MessageView
	for rows.Next() {
		m, err := scanMessageRow(rows)
		if err != nil {
			return nil, err
		}
		items = append(items, m)
	}
	return items, rows.Err()
}

func (s *MobileSQLiteStore) hasSequencedBeforeTx(conversationID string, seq int64) (bool, error) {
	var exists int
	err := s.db.QueryRow(`SELECT EXISTS(SELECT 1 FROM messages WHERE conversation_id = ? AND seq > 0 AND seq < ?)`, conversationID, seq).Scan(&exists)
	return exists != 0, err
}

func (s *MobileSQLiteStore) hasSequencedAfterTx(conversationID string, seq int64) (bool, error) {
	var exists int
	err := s.db.QueryRow(`SELECT EXISTS(SELECT 1 FROM messages WHERE conversation_id = ? AND seq > ?)`, conversationID, seq).Scan(&exists)
	return exists != 0, err
}

func (m MessageView) toEngineRecord() engine.MessageRecord {
	return engine.MessageRecord{
		ID:              m.ID,
		ConversationID:  m.ConversationID,
		Sequence:        m.Sequence,
		ClientMsgID:     m.ClientMsgID,
		ServerMsgID:     m.ServerMsgID,
		SenderID:        m.SenderID,
		SenderLabel:     m.SenderLabel,
		ContentType:     m.ContentType,
		Content:         m.Content,
		Self:            m.Self,
		SendTime:        m.SendTime,
		CreateTime:      m.CreateTime,
		Status:          m.Status,
		DeliveryState:   m.DeliveryState,
		ErrorCode:       m.ErrorCode,
		ErrorReason:     m.ErrorReason,
		Revoked:         m.Revoked,
		RevokedBy:       m.RevokedBy,
		RevokedAt:       m.RevokedAt,
		MutationVersion: m.MutationVersion,
	}
}

func reverseMessageViews(items []MessageView) {
	for i, j := 0, len(items)-1; i < j; i, j = i+1, j-1 {
		items[i], items[j] = items[j], items[i]
	}
	sort.SliceStable(items, func(i, j int) bool {
		return items[i].Sequence < items[j].Sequence
	})
}

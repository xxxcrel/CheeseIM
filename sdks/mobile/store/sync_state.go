package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// SaveIncomingWithDeliveryAck 在同一事务内写入入站消息并登记待确认设备送达高水位（R05）。
func (s *MobileSQLiteStore) SaveIncomingWithDeliveryAck(msg engine.MessageRecord, ack *engine.PendingDeliveryAck) (engine.MessageRecord, error) {
	return s.SaveIncomingWithDeliveryAckForDevice(msg, ack, "")
}

// SaveIncomingWithDeliveryAckForDevice 同 SaveIncomingWithDeliveryAck，额外记录签发 deviceId 防止换设备重放（R16）。
func (s *MobileSQLiteStore) SaveIncomingWithDeliveryAckForDevice(msg engine.MessageRecord, ack *engine.PendingDeliveryAck, deviceID string) (engine.MessageRecord, error) {
	if ack != nil && *ack == (engine.PendingDeliveryAck{}) {
		ack = nil
	}
	if ack != nil {
		if ack.OperationID == "" || ack.ConversationID == "" || ack.DeliveredSeq <= 0 {
			return engine.MessageRecord{}, fmt.Errorf("%w: invalid pending delivery ack", engine.ErrInvalidArgument)
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return engine.MessageRecord{}, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, err
	}
	defer tx.Rollback()

	saved, err := s.upsertMessageTx(tx, msg)
	if err != nil {
		return engine.MessageRecord{}, err
	}
	if ack != nil {
		if _, err := tx.Exec(`
			INSERT INTO pending_delivery_acks(operation_id, conversation_id, device_id, delivered_seq, created_at)
			VALUES (?, ?, ?, ?, ?)
			ON CONFLICT(operation_id) DO UPDATE SET
				delivered_seq = MAX(pending_delivery_acks.delivered_seq, excluded.delivered_seq)
		`, ack.OperationID, ack.ConversationID, deviceID, ack.DeliveredSeq, time.Now().UnixMilli()); err != nil {
			return engine.MessageRecord{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, err
	}
	return saved.toEngineRecord(), nil
}

// PendingDeliveryAcks 返回全部待服务端确认的设备送达水位。
func (s *MobileSQLiteStore) PendingDeliveryAcks() ([]engine.PendingDeliveryAck, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(`
		SELECT operation_id, conversation_id, delivered_seq
		FROM pending_delivery_acks
		ORDER BY conversation_id ASC, delivered_seq ASC
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []engine.PendingDeliveryAck
	for rows.Next() {
		var a engine.PendingDeliveryAck
		if err := rows.Scan(&a.OperationID, &a.ConversationID, &a.DeliveredSeq); err != nil {
			return nil, err
		}
		out = append(out, a)
	}
	return out, rows.Err()
}

// CompleteDeliveryAck 仅在服务端确认后移除对应待确认送达回执。
func (s *MobileSQLiteStore) CompleteDeliveryAck(operationID string) error {
	if operationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	_, err := s.db.Exec(`DELETE FROM pending_delivery_acks WHERE operation_id = ?`, operationID)
	return err
}

// CompleteDeliveryAckForDevice 校验 deviceId 一致后才完成待确认送达回执（R16）。
func (s *MobileSQLiteStore) CompleteDeliveryAckForDevice(operationID, deviceID string) (bool, error) {
	if operationID == "" {
		return false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return false, err
	}
	res, err := s.db.Exec(`
		DELETE FROM pending_delivery_acks
		WHERE operation_id = ? AND (device_id = '' OR device_id = ?)
	`, operationID, deviceID)
	if err != nil {
		return false, err
	}
	affected, err := res.RowsAffected()
	return affected > 0, err
}

// ApplyRevoke 单调写入撤回墓碑并隐藏对应消息正文；即使原消息尚未到达也保留墓碑（R06）。
func (s *MobileSQLiteStore) ApplyRevoke(tombstone engine.RevokeTombstone) (engine.MessageRecord, bool, error) {
	if tombstone.ConversationID == "" || tombstone.ServerMsgID == "" {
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

	var existingVersion int64
	err = tx.QueryRow(`
		SELECT mutation_version FROM tombstones
		WHERE conversation_id = ? AND server_msg_id = ?
	`, tombstone.ConversationID, tombstone.ServerMsgID).Scan(&existingVersion)
	if err == nil && existingVersion > tombstone.MutationVersion {
		return engine.MessageRecord{}, false, nil
	}

	if _, err := tx.Exec(`
		INSERT INTO tombstones(conversation_id, server_msg_id, mutation_version, revoked_by, revoked_at)
		VALUES (?, ?, ?, ?, ?)
		ON CONFLICT(conversation_id, server_msg_id) DO UPDATE SET
			mutation_version = excluded.mutation_version,
			revoked_by = excluded.revoked_by,
			revoked_at = excluded.revoked_at
		WHERE excluded.mutation_version >= tombstones.mutation_version
	`, tombstone.ConversationID, tombstone.ServerMsgID, tombstone.MutationVersion, tombstone.RevokedBy, tombstone.RevokedAt); err != nil {
		return engine.MessageRecord{}, false, err
	}

	msg, found, err := scanSingleMessageTx(tx, `
		SELECT `+messageSelectColumns+` FROM messages
		WHERE conversation_id = ? AND server_msg_id = ? LIMIT 1
	`, tombstone.ConversationID, tombstone.ServerMsgID)
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	if !found {
		if err := tx.Commit(); err != nil {
			return engine.MessageRecord{}, false, err
		}
		return engine.MessageRecord{}, false, nil
	}

	if tombstone.MutationVersion >= msg.MutationVersion {
		msg.Revoked = true
		msg.Content = engine.RevokedPlaceholder
		msg.RevokedBy = tombstone.RevokedBy
		msg.RevokedAt = tombstone.RevokedAt
		msg.MutationVersion = tombstone.MutationVersion
		if _, err := tx.Exec(`
			UPDATE messages
			SET revoked = 1, content = ?, revoked_by = ?, revoked_at = ?, mutation_version = ?
			WHERE local_id = ?
		`, msg.Content, msg.RevokedBy, msg.RevokedAt, msg.MutationVersion, msg.LocalID); err != nil {
			return engine.MessageRecord{}, false, err
		}
		// 若撤回的是当前会话最新消息，同步修正会话预览。
		var maxSeq int64
		if err := tx.QueryRow(`SELECT COALESCE(MAX(seq), 0) FROM messages WHERE conversation_id = ?`, tombstone.ConversationID).Scan(&maxSeq); err != nil {
			return engine.MessageRecord{}, false, err
		}
		if msg.Sequence > 0 && msg.Sequence == maxSeq {
			if _, err := tx.Exec(`
				UPDATE conversations SET last_msg_preview = ? WHERE conversation_id = ?
			`, engine.RevokedPlaceholder, tombstone.ConversationID); err != nil {
				return engine.MessageRecord{}, false, err
			}
		}
	}

	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return msg.toEngineRecord(), true, nil
}

// GetCoveredRanges 读取会话已覆盖的连续 seq 区间。
func (s *MobileSQLiteStore) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	if conversationID == "" {
		return nil, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return nil, err
	}
	return getCoveredRangesTx(s.db, conversationID)
}

// SaveCoveredRanges 持久化会话已覆盖的连续 seq 区间。
func (s *MobileSQLiteStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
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
	if err := saveCoveredRangesTx(tx, conversationID, ranges); err != nil {
		return err
	}
	return tx.Commit()
}

// GetConversationCursor 读取会话列表增量同步游标。
func (s *MobileSQLiteStore) GetConversationCursor() (sdktypes.ConversationSyncCursor, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return sdktypes.ConversationSyncCursor{}, err
	}
	var raw string
	err := s.db.QueryRow(`SELECT conversation_cursor FROM sync_state WHERE id = 1`).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) || raw == "" || raw == "{}" {
		return sdktypes.ConversationSyncCursor{}, nil
	}
	if err != nil {
		return sdktypes.ConversationSyncCursor{}, err
	}
	var cur sdktypes.ConversationSyncCursor
	if err := json.Unmarshal([]byte(raw), &cur); err != nil {
		return sdktypes.ConversationSyncCursor{}, err
	}
	return cur, nil
}

// SetConversationCursor 保存会话列表增量同步游标。
func (s *MobileSQLiteStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	raw, err := json.Marshal(cursor)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(`
		INSERT INTO sync_state(id, conversation_cursor, updated_at)
		VALUES (1, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			conversation_cursor = excluded.conversation_cursor,
			updated_at = excluded.updated_at
	`, string(raw), time.Now().UnixMilli())
	return err
}

// GetMutationCursor 读取会话离线撤回增量游标。
func (s *MobileSQLiteStore) GetMutationCursor(conversationID string) (sdktypes.MessageMutationSyncCursor, error) {
	if conversationID == "" {
		return sdktypes.MessageMutationSyncCursor{}, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return sdktypes.MessageMutationSyncCursor{}, err
	}
	var cur sdktypes.MessageMutationSyncCursor
	err := s.db.QueryRow(`
		SELECT after_created_at, after_mutation_id
		FROM mutation_cursors WHERE conversation_id = ?
	`, conversationID).Scan(&cur.AfterCreatedAt, &cur.AfterMutationID)
	if errors.Is(err, sql.ErrNoRows) {
		return sdktypes.MessageMutationSyncCursor{}, nil
	}
	if err != nil {
		return sdktypes.MessageMutationSyncCursor{}, err
	}
	return cur, nil
}

// SetMutationCursor 持久化会话离线撤回增量游标并向上传递写入错误（R18）。
func (s *MobileSQLiteStore) SetMutationCursor(conversationID string, cursor sdktypes.MessageMutationSyncCursor) error {
	if conversationID == "" {
		return fmt.Errorf("%w: conversationID required", engine.ErrInvalidArgument)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	_, err := s.db.Exec(`
		INSERT INTO mutation_cursors(conversation_id, after_created_at, after_mutation_id, updated_at)
		VALUES (?, ?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			after_created_at = excluded.after_created_at,
			after_mutation_id = excluded.after_mutation_id,
			updated_at = excluded.updated_at
	`, conversationID, cursor.AfterCreatedAt, cursor.AfterMutationID, time.Now().UnixMilli())
	return err
}

// UpsertAttachment 保存或更新账号隔离附件与断点上传状态。
func (s *MobileSQLiteStore) UpsertAttachment(att AttachmentRecord) error {
	if att.AttachmentID == "" {
		return fmt.Errorf("%w: attachmentID required", engine.ErrInvalidArgument)
	}
	now := time.Now().UnixMilli()
	if att.CreatedAt == 0 {
		att.CreatedAt = now
	}
	att.UpdatedAt = now
	if att.PartsJSON == "" {
		att.PartsJSON = "[]"
	}
	if att.UploadState == "" {
		att.UploadState = "staged"
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return err
	}
	_, err := s.db.Exec(`
		INSERT INTO attachments (
			attachment_id, local_id, conversation_id, relative_path, mime_type,
			size_bytes, width, height, checksum_sha256, upload_id, upload_state,
			parts_json, media_id, ref_count, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(attachment_id) DO UPDATE SET
			upload_id = excluded.upload_id,
			upload_state = excluded.upload_state,
			parts_json = excluded.parts_json,
			media_id = excluded.media_id,
			ref_count = excluded.ref_count,
			updated_at = excluded.updated_at
	`,
		att.AttachmentID, att.LocalID, att.ConversationID, att.RelativePath, att.MimeType,
		att.SizeBytes, att.Width, att.Height, att.ChecksumSHA256, att.UploadID, att.UploadState,
		att.PartsJSON, att.MediaID, att.RefCount, att.CreatedAt, att.UpdatedAt,
	)
	return err
}

// GetAttachment 查询附件记录。
func (s *MobileSQLiteStore) GetAttachment(attachmentID string) (AttachmentRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := s.requireOpenLocked(); err != nil {
		return AttachmentRecord{}, false, err
	}
	var att AttachmentRecord
	err := s.db.QueryRow(`
		SELECT attachment_id, local_id, conversation_id, relative_path, mime_type,
		       size_bytes, width, height, checksum_sha256, upload_id, upload_state,
		       parts_json, media_id, ref_count, created_at, updated_at
		FROM attachments WHERE attachment_id = ?
	`, attachmentID).Scan(
		&att.AttachmentID, &att.LocalID, &att.ConversationID, &att.RelativePath, &att.MimeType,
		&att.SizeBytes, &att.Width, &att.Height, &att.ChecksumSHA256, &att.UploadID, &att.UploadState,
		&att.PartsJSON, &att.MediaID, &att.RefCount, &att.CreatedAt, &att.UpdatedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return AttachmentRecord{}, false, nil
	}
	if err != nil {
		return AttachmentRecord{}, false, err
	}
	return att, true, nil
}

type queryRower interface {
	QueryRow(query string, args ...any) *sql.Row
}

func getCoveredRangesTx(q queryRower, conversationID string) ([]imsync.SeqInterval, error) {
	var raw string
	err := q.QueryRow(`SELECT ranges_json FROM coverage_ranges WHERE conversation_id = ?`, conversationID).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return decodeCoveredRanges(raw), nil
}

func saveCoveredRangesTx(tx *sql.Tx, conversationID string, ranges []imsync.SeqInterval) error {
	norm := imsync.NormalizeIntervals(ranges)
	raw, err := json.Marshal(norm)
	if err != nil {
		return err
	}
	_, err = tx.Exec(`
		INSERT INTO coverage_ranges(conversation_id, ranges_json, updated_at)
		VALUES (?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET
			ranges_json = excluded.ranges_json,
			updated_at = excluded.updated_at
	`, conversationID, string(raw), time.Now().UnixMilli())
	return err
}

func decodeCoveredRanges(raw string) []imsync.SeqInterval {
	if raw == "" || raw == "[]" {
		return nil
	}
	var out []imsync.SeqInterval
	if err := json.Unmarshal([]byte(raw), &out); err != nil {
		return nil
	}
	return imsync.NormalizeIntervals(out)
}

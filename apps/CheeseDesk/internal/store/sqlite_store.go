package store

import (
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
	_ "modernc.org/sqlite"
)

const currentSQLiteSchemaVersion = 2

const sqliteSchema = `
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA busy_timeout=5000;

CREATE TABLE IF NOT EXISTS conversations (
	conversation_id    TEXT PRIMARY KEY,
	title              TEXT NOT NULL DEFAULT '',
	subtitle           TEXT NOT NULL DEFAULT '',
	kind               INTEGER NOT NULL DEFAULT 0,
	last_msg_preview   TEXT NOT NULL DEFAULT '',
	last_msg_time      INTEGER NOT NULL DEFAULT 0,
	unread_count       INTEGER NOT NULL DEFAULT 0,
	synced_max_seq     INTEGER NOT NULL DEFAULT 0,
	server_max_seq     INTEGER NOT NULL DEFAULT 0,
	peer_delivered_seq INTEGER NOT NULL DEFAULT 0,
	peer_read_seq      INTEGER NOT NULL DEFAULT 0,
	pinned             INTEGER NOT NULL DEFAULT 0,
	not_notify         INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS messages (
	rowid_id         INTEGER PRIMARY KEY AUTOINCREMENT,
	msg_id           TEXT NOT NULL DEFAULT '',
	conversation_id  TEXT NOT NULL,
	seq              INTEGER NOT NULL DEFAULT 0,
	client_msg_id    TEXT NOT NULL DEFAULT '',
	server_msg_id    TEXT NOT NULL DEFAULT '',
	sender_id        TEXT NOT NULL DEFAULT '',
	sender_label     TEXT NOT NULL DEFAULT '',
	content_type     INTEGER NOT NULL DEFAULT 101,
	content          TEXT NOT NULL DEFAULT '',
	self             INTEGER NOT NULL DEFAULT 0,
	send_time        INTEGER NOT NULL DEFAULT 0,
	create_time      INTEGER NOT NULL DEFAULT 0,
	status          INTEGER NOT NULL DEFAULT 0,
	delivery_state   TEXT NOT NULL DEFAULT '',
	error_code       INTEGER NOT NULL DEFAULT 0,
	error_reason     TEXT NOT NULL DEFAULT '',
	revoked          INTEGER NOT NULL DEFAULT 0,
	revoked_by       TEXT NOT NULL DEFAULT '',
	revoked_at       INTEGER NOT NULL DEFAULT 0,
	mutation_version INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_messages_conv_seq ON messages(conversation_id, seq DESC, send_time DESC);
CREATE INDEX IF NOT EXISTS idx_messages_server ON messages(conversation_id, server_msg_id);
CREATE INDEX IF NOT EXISTS idx_messages_client ON messages(conversation_id, client_msg_id);
CREATE INDEX IF NOT EXISTS idx_messages_sender_client ON messages(conversation_id, sender_id, client_msg_id);

CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
	content,
	conversation_id UNINDEXED,
	seq UNINDEXED,
	tokenize='trigram'
);

CREATE TABLE IF NOT EXISTS pending_delivery_acks (
	operation_id    TEXT PRIMARY KEY,
	conversation_id TEXT NOT NULL,
	delivered_seq   INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS revoke_tombstones (
	conversation_id  TEXT NOT NULL,
	server_msg_id    TEXT NOT NULL,
	mutation_version INTEGER NOT NULL,
	revoked_by       TEXT NOT NULL DEFAULT '',
	revoked_at       INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (conversation_id, server_msg_id)
);

CREATE TABLE IF NOT EXISTS control_watermarks (
	conversation_id    TEXT PRIMARY KEY,
	peer_delivered_seq INTEGER NOT NULL DEFAULT 0,
	peer_read_seq      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS conversation_coverage (
	conversation_id TEXT PRIMARY KEY,
	ranges_json     TEXT NOT NULL DEFAULT '[]'
);

CREATE TABLE IF NOT EXISTS sync_state (
	id                  INTEGER PRIMARY KEY CHECK (id = 1),
	conversation_cursor TEXT NOT NULL DEFAULT '{}',
	control_cursor      INTEGER NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO sync_state(id, conversation_cursor, control_cursor) VALUES (1, '{}', 0);
`

var (
	_ engine.Store              = (*SQLiteStore)(nil)
	_ engine.CoverageStore      = (*SQLiteStore)(nil)
	_ engine.SendRejectionStore = (*SQLiteStore)(nil)
)

// SearchHit 描述本地全文搜索命中结果。
type SearchHit struct {
	ConversationID string `json:"conversationId"`
	Sequence       int64  `json:"seq"`
	ServerMsgID    string `json:"serverMsgId"`
	SenderID       string `json:"senderId"`
	SenderLabel    string `json:"senderLabel"`
	Content        string `json:"content"`
	SendTime       int64  `json:"sendTime"`
}

// SQLiteStore 实现 engine.Store 与 engine.CoverageStore 契约，按 userID 隔离数据库文件，提供 WAL 原子事务与 FTS5 检索。
type SQLiteStore struct {
	mu   sync.Mutex
	db   *sql.DB
	path string
}

// OpenForUser 打开指定账号的独立 SQLite 数据库文件。
func OpenForUser(baseDir, userID string) (*SQLiteStore, error) {
	if userID == "" {
		return nil, fmt.Errorf("%w: userID required", engine.ErrInvalidArgument)
	}
	encoded := base64.RawURLEncoding.EncodeToString([]byte(userID))
	dir := filepath.Join(baseDir, "users", encoded)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return nil, fmt.Errorf("create user store dir: %w", err)
	}
	return Open(filepath.Join(dir, "im.db"))
}

// Open 打开指定路径的 SQLite 存储并执行 schema 初始化。
func Open(dbPath string) (*SQLiteStore, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0755); err != nil {
		return nil, fmt.Errorf("create db dir: %w", err)
	}
	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(sqliteSchema); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("init sqlite schema: %w", err)
	}
	if err := migrateSQLiteMessagesColumns(db); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("migrate sqlite schema: %w", err)
	}
	if _, err := db.Exec(fmt.Sprintf(`PRAGMA user_version = %d`, currentSQLiteSchemaVersion)); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("set sqlite schema version: %w", err)
	}
	return &SQLiteStore{db: db, path: dbPath}, nil
}

func (s *SQLiteStore) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.db == nil {
		return nil
	}
	err := s.db.Close()
	s.db = nil
	return err
}

func (s *SQLiteStore) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	if conversationID == "" {
		return nil, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getCoveredRangesTx(s.db, conversationID)
}

func (s *SQLiteStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if conversationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := s.saveCoveredRangesTx(tx, conversationID, ranges); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *SQLiteStore) ListConversations() ([]engine.ConversationRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`
		SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
		       c.unread_count, c.synced_max_seq, c.server_max_seq,
		       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
		       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
		       c.pinned, c.not_notify, COALESCE(cov.ranges_json, '[]')
		FROM conversations c
		LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
		LEFT JOIN conversation_coverage cov ON cov.conversation_id = c.conversation_id
		ORDER BY c.pinned DESC, c.last_msg_time DESC, c.conversation_id ASC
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
			&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.PeerDeliveredSeq, &item.PeerReadSeq,
			&pinned, &notNotify, &rangesJSON,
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

func (s *SQLiteStore) GetConversation(conversationID string) (engine.ConversationRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getConversationTx(s.db, conversationID)
}

func (s *SQLiteStore) UpsertConversations(items []engine.ConversationRecord) error {
	if len(items) == 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	for _, item := range items {
		if item.ConversationID == "" {
			continue
		}
		var prevDelivered, prevRead int64
		if existing, ok, err := s.getConversationTx(tx, item.ConversationID); err == nil && ok {
			prevDelivered = existing.PeerDeliveredSeq
			prevRead = existing.PeerReadSeq
			if item.SyncedMaxSeq < existing.SyncedMaxSeq {
				item.SyncedMaxSeq = existing.SyncedMaxSeq
			}
			if item.ServerMaxSeq < existing.ServerMaxSeq {
				item.ServerMaxSeq = existing.ServerMaxSeq
			}
			if item.PeerDeliveredSeq < existing.PeerDeliveredSeq {
				item.PeerDeliveredSeq = existing.PeerDeliveredSeq
			}
			if item.PeerReadSeq < existing.PeerReadSeq {
				item.PeerReadSeq = existing.PeerReadSeq
			}
			if item.LastMessagePreview == "" {
				item.LastMessagePreview = existing.LastMessagePreview
			}
			if item.LastMessageTime == 0 {
				item.LastMessageTime = existing.LastMessageTime
			}
		}
		if wmDelivered, wmRead, err := s.getControlWatermarkTx(tx, item.ConversationID); err == nil {
			if wmDelivered > prevDelivered {
				prevDelivered = wmDelivered
			}
			if wmRead > prevRead {
				prevRead = wmRead
			}
			if wmDelivered > item.PeerDeliveredSeq {
				item.PeerDeliveredSeq = wmDelivered
			}
			if wmRead > item.PeerReadSeq {
				item.PeerReadSeq = wmRead
			}
		}
		if _, err := tx.Exec(`
			INSERT INTO conversations (
				conversation_id, title, subtitle, kind, last_msg_preview, last_msg_time,
				unread_count, synced_max_seq, server_max_seq, peer_delivered_seq, peer_read_seq,
				pinned, not_notify
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(conversation_id) DO UPDATE SET
				title=excluded.title,
				subtitle=excluded.subtitle,
				kind=excluded.kind,
				last_msg_preview=excluded.last_msg_preview,
				last_msg_time=excluded.last_msg_time,
				unread_count=excluded.unread_count,
				synced_max_seq=excluded.synced_max_seq,
				server_max_seq=excluded.server_max_seq,
				peer_delivered_seq=excluded.peer_delivered_seq,
				peer_read_seq=excluded.peer_read_seq,
				pinned=excluded.pinned,
				not_notify=excluded.not_notify
		`,
			item.ConversationID, item.Title, item.Subtitle, item.Kind,
			item.LastMessagePreview, item.LastMessageTime, item.UnreadCount,
			item.SyncedMaxSeq, item.ServerMaxSeq, item.PeerDeliveredSeq, item.PeerReadSeq,
			boolToInt(item.Pinned), boolToInt(item.NotNotify),
		); err != nil {
			return err
		}
		if item.PeerDeliveredSeq > prevDelivered || item.PeerDeliveredSeq > 0 {
			if err := s.updatePeerDeliveredTx(tx, item.ConversationID, item.PeerDeliveredSeq); err != nil {
				return err
			}
		}
		if item.PeerReadSeq > prevRead || item.PeerReadSeq > 0 {
			if err := s.updatePeerReadTx(tx, item.ConversationID, item.PeerReadSeq); err != nil {
				return err
			}
		}
		if len(item.CoveredRanges) > 0 {
			if err := s.saveCoveredRangesTx(tx, item.ConversationID, item.CoveredRanges); err != nil {
				return err
			}
		}
	}
	return tx.Commit()
}

func (s *SQLiteStore) DeleteConversation(conversationID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	if _, err := tx.Exec(`DELETE FROM messages_fts WHERE rowid IN (SELECT rowid_id FROM messages WHERE conversation_id = ?)`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM messages WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM pending_delivery_acks WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM conversation_coverage WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM conversations WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
	// control_watermarks 与 revoke_tombstones 独立保留，确保全量会话重建后控制态不丢失。
	return tx.Commit()
}

func (s *SQLiteStore) ListMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if limit <= 0 {
		limit = 50
	}
	var (
		rows *sql.Rows
		err  error
	)
	if beforeSeq > 0 {
		rows, err = s.db.Query(`
			SELECT msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
			       revoked, revoked_by, revoked_at, mutation_version
			FROM messages
			WHERE conversation_id = ? AND seq > 0 AND seq < ?
			ORDER BY seq DESC, send_time DESC, rowid_id DESC
			LIMIT ?
		`, conversationID, beforeSeq, limit)
	} else {
		rows, err = s.db.Query(`
			SELECT msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
			       revoked, revoked_by, revoked_at, mutation_version
			FROM messages
			WHERE conversation_id = ?
			ORDER BY CASE WHEN seq > 0 THEN 0 ELSE 1 END DESC, seq DESC, send_time DESC, rowid_id DESC
			LIMIT ?
		`, conversationID, limit)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var desc []engine.MessageRecord
	for rows.Next() {
		item, err := scanMessageRow(rows)
		if err != nil {
			return nil, err
		}
		desc = append(desc, item)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	// 反转为按 seq / sendTime 升序返回给上层渲染；瞬时未分配 seq 的自发消息按 sendTime 保持时间序不跳到底部。
	for i, j := 0, len(desc)-1; i < j; i, j = i+1, j-1 {
		desc[i], desc[j] = desc[j], desc[i]
	}
	sort.SliceStable(desc, func(i, j int) bool {
		a, b := desc[i], desc[j]
		if a.Sequence > 0 && b.Sequence > 0 && a.Sequence != b.Sequence {
			return a.Sequence < b.Sequence
		}
		if a.SendTime != b.SendTime {
			return a.SendTime < b.SendTime
		}
		return a.ID < b.ID
	})
	return desc, nil
}

func (s *SQLiteStore) GetMaxMessageSeq(conversationID string) (int64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var maxSeq sql.NullInt64
	if err := s.db.QueryRow(`SELECT MAX(seq) FROM messages WHERE conversation_id = ?`, conversationID).Scan(&maxSeq); err != nil {
		return 0, err
	}
	if !maxSeq.Valid {
		return 0, nil
	}
	return maxSeq.Int64, nil
}

func (s *SQLiteStore) UpsertMessages(conversationID string, msgs []engine.MessageRecord) ([]engine.MessageRecord, error) {
	if len(msgs) == 0 {
		return nil, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	saved := make([]engine.MessageRecord, 0, len(msgs))
	for _, msg := range msgs {
		if msg.ConversationID == "" {
			msg.ConversationID = conversationID
		}
		res, err := s.upsertMessageTx(tx, msg)
		if err != nil {
			return nil, err
		}
		saved = append(saved, res)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return saved, nil
}

// SaveIncomingWithDeliveryAck 在同一个 SQLite 事务内写入消息并登记待确认送达高水位。
func (s *SQLiteStore) SaveIncomingWithDeliveryAck(msg engine.MessageRecord, ack *engine.PendingDeliveryAck) (engine.MessageRecord, error) {
	if ack != nil && *ack == (engine.PendingDeliveryAck{}) {
		ack = nil
	}
	if ack != nil && (ack.OperationID == "" || ack.ConversationID == "" || ack.DeliveredSeq <= 0) {
		return engine.MessageRecord{}, fmt.Errorf("%w: invalid pending delivery ack", engine.ErrInvalidArgument)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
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
		if err := s.stageDeliveryAckTx(tx, *ack); err != nil {
			return engine.MessageRecord{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, err
	}
	return saved, nil
}

func (s *SQLiteStore) PendingDeliveryAcks() ([]engine.PendingDeliveryAck, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`SELECT operation_id, conversation_id, delivered_seq FROM pending_delivery_acks ORDER BY conversation_id ASC, delivered_seq ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var result []engine.PendingDeliveryAck
	for rows.Next() {
		var item engine.PendingDeliveryAck
		if err := rows.Scan(&item.OperationID, &item.ConversationID, &item.DeliveredSeq); err != nil {
			return nil, err
		}
		result = append(result, item)
	}
	return result, rows.Err()
}

func (s *SQLiteStore) CompleteDeliveryAck(operationID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, err := s.db.Exec(`DELETE FROM pending_delivery_acks WHERE operation_id = ?`, operationID)
	return err
}

func (s *SQLiteStore) ApplySendAck(clientMsgID, serverMsgID string) (engine.MessageRecord, bool, error) {
	if clientMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	defer tx.Rollback()

	var rowID int64
	var msg engine.MessageRecord
	var selfInt, revokedInt int
	err = tx.QueryRow(`
		SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
		       revoked, revoked_by, revoked_at, mutation_version
		FROM messages
		WHERE self = 1 AND client_msg_id = ?
		LIMIT 1
	`, clientMsgID).Scan(
		&rowID, &msg.ID, &msg.ConversationID, &msg.Sequence, &msg.ClientMsgID, &msg.ServerMsgID,
		&msg.SenderID, &msg.SenderLabel, &msg.ContentType, &msg.Content, &selfInt,
		&msg.SendTime, &msg.CreateTime, &msg.Status, &msg.DeliveryState, &msg.ErrorCode, &msg.ErrorReason,
		&revokedInt, &msg.RevokedBy, &msg.RevokedAt, &msg.MutationVersion,
	)
	if err == sql.ErrNoRows {
		return engine.MessageRecord{}, false, nil
	}
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	msg.Self = selfInt != 0
	msg.Revoked = revokedInt != 0
	msg.ServerMsgID = serverMsgID
	if msg.ID == "" && serverMsgID != "" {
		msg.ID = serverMsgID
	}
	if msg.DeliveryState == "" || msg.DeliveryState == string(sdktypes.MessageDeliverySending) {
		msg.DeliveryState = string(sdktypes.MessageDeliveryBrokerAccepted)
		msg.Status = sdktypes.MessageStatusAccepted
	}

	// 若服务端回显的同 serverMsgID 已先插入另一条记录，合并其 seq/createTime 后删除重复行。
	if serverMsgID != "" {
		var dupRowID, dupSeq, dupCreate int64
		dupErr := tx.QueryRow(`
			SELECT rowid_id, seq, create_time FROM messages
			WHERE conversation_id = ? AND server_msg_id = ? AND rowid_id != ?
			LIMIT 1
		`, msg.ConversationID, serverMsgID, rowID).Scan(&dupRowID, &dupSeq, &dupCreate)
		if dupErr == nil {
			if dupSeq > msg.Sequence {
				msg.Sequence = dupSeq
			}
			if dupCreate > 0 {
				msg.CreateTime = dupCreate
			}
			_, _ = tx.Exec(`DELETE FROM messages_fts WHERE rowid = ?`, dupRowID)
			_, _ = tx.Exec(`DELETE FROM messages WHERE rowid_id = ?`, dupRowID)
		}
	}

	if err := s.applyDecorationsTx(tx, &msg); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if _, err := tx.Exec(`
		UPDATE messages
		SET msg_id = ?, server_msg_id = ?, seq = ?, create_time = ?, status = ?, delivery_state = ?,
		    error_code = ?, error_reason = ?, revoked = ?, revoked_by = ?, revoked_at = ?, mutation_version = ?, content = ?
		WHERE rowid_id = ?
	`,
		msg.ID, msg.ServerMsgID, msg.Sequence, msg.CreateTime, msg.Status, msg.DeliveryState,
		msg.ErrorCode, msg.ErrorReason, boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion, msg.Content,
		rowID,
	); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := s.syncFTSTx(tx, rowID, msg); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return msg, true, nil
}

func (s *SQLiteStore) UpdatePeerDelivered(conversationID string, deliveredSeq int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := s.updatePeerDeliveredTx(tx, conversationID, deliveredSeq); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *SQLiteStore) UpdatePeerRead(conversationID string, readSeq int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := s.updatePeerReadTx(tx, conversationID, readSeq); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *SQLiteStore) ApplyRevoke(tombstone engine.RevokeTombstone) (engine.MessageRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	defer tx.Rollback()
	msg, updated, err := s.applyRevokeTx(tx, tombstone)
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return msg, updated, nil
}

// ApplySendRejected 将尚未提交落盘的己方发送消息幂等收敛为失败态，永不降级已定序/已提交消息。
func (s *SQLiteStore) ApplySendRejected(update sdktypes.MessageSendRejectedUpdate, currentUserID string) (engine.MessageRecord, bool, error) {
	if update.SenderID != "" && currentUserID != "" && update.SenderID != currentUserID {
		return engine.MessageRecord{}, false, nil
	}
	if update.ServerMsgID == "" && update.ClientMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	defer tx.Rollback()

	rowID, msg, found, err := s.findRejectedSelfMessageTx(tx, update, currentUserID)
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	if !found {
		return engine.MessageRecord{}, false, nil
	}
	if msg.Sequence > 0 || deliveryPriority(msg.DeliveryState) >= deliveryPriority(string(sdktypes.MessageDeliveryCommitted)) {
		return msg, false, nil
	}
	reason := update.Reason
	if reason == "" {
		reason = update.Permission
	}
	next := msg
	if next.ServerMsgID == "" && update.ServerMsgID != "" {
		next.ServerMsgID = update.ServerMsgID
	}
	next.DeliveryState = string(sdktypes.MessageDeliveryFailed)
	next.Status = sdktypes.MessageStatusFailed
	if update.Code != 0 {
		next.ErrorCode = update.Code
	}
	if reason != "" {
		next.ErrorReason = reason
	}
	if next.ServerMsgID == msg.ServerMsgID &&
		next.DeliveryState == msg.DeliveryState &&
		next.Status == msg.Status &&
		next.ErrorCode == msg.ErrorCode &&
		next.ErrorReason == msg.ErrorReason {
		return msg, false, nil
	}
	if _, err := tx.Exec(`
		UPDATE messages
		SET server_msg_id = ?, status = ?, delivery_state = ?, error_code = ?, error_reason = ?
		WHERE rowid_id = ?
	`, next.ServerMsgID, next.Status, next.DeliveryState, next.ErrorCode, next.ErrorReason, rowID); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return next, true, nil
}

func (s *SQLiteStore) GetConversationCursor() (sdktypes.ConversationSyncCursor, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var raw string
	if err := s.db.QueryRow(`SELECT conversation_cursor FROM sync_state WHERE id = 1`).Scan(&raw); err != nil {
		return sdktypes.ConversationSyncCursor{}, err
	}
	var cursor sdktypes.ConversationSyncCursor
	if raw != "" {
		_ = json.Unmarshal([]byte(raw), &cursor)
	}
	return cursor, nil
}

func (s *SQLiteStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	encoded, err := json.Marshal(cursor)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(`UPDATE sync_state SET conversation_cursor = ? WHERE id = 1`, string(encoded))
	return err
}

func (s *SQLiteStore) GetControlEventCursor() (int64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var cursor int64
	if err := s.db.QueryRow(`SELECT control_cursor FROM sync_state WHERE id = 1`).Scan(&cursor); err != nil {
		return 0, err
	}
	return cursor, nil
}

// ApplyControlEventPage 在单个 SQLite 事务内幂等应用控制事件页并推进 control_cursor。
func (s *SQLiteStore) ApplyControlEventPage(
	nextCursor int64,
	reads []sdktypes.ReadUpdate,
	deliveries []sdktypes.DeliveryUpdate,
	revokes []sdktypes.RevokeUpdate,
) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	for _, r := range reads {
		if err := s.updatePeerReadTx(tx, r.ConversationID, r.ReadSeq); err != nil {
			return err
		}
	}
	for _, d := range deliveries {
		if err := s.updatePeerDeliveredTx(tx, d.ConversationID, d.DeliveredSeq); err != nil {
			return err
		}
	}
	for _, rv := range revokes {
		revokedBy := rv.OperatorName
		if revokedBy == "" {
			revokedBy = rv.OperatorUserID
		}
		if _, _, err := s.applyRevokeTx(tx, engine.RevokeTombstone{
			ConversationID:  rv.ConversationID,
			ServerMsgID:     rv.ServerMsgID,
			MutationVersion: rv.MutationVersion,
			RevokedBy:       revokedBy,
			RevokedAt:       rv.RevokedAt,
		}); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(`UPDATE sync_state SET control_cursor = MAX(control_cursor, ?) WHERE id = 1`, nextCursor); err != nil {
		return err
	}
	return tx.Commit()
}

// SearchMessages 使用 FTS5（长词 trigram）及短词 LIKE 回退执行本地聊天记录搜索，自动排除已撤回消息。
func (s *SQLiteStore) SearchMessages(query, conversationID string, limit int) ([]SearchHit, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return nil, nil
	}
	if limit <= 0 || limit > 100 {
		limit = 30
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	var (
		rows *sql.Rows
		err  error
	)
	if len([]rune(q)) >= 3 {
		escaped := `"` + strings.ReplaceAll(q, `"`, `""`) + `"`
		if conversationID != "" {
			rows, err = s.db.Query(`
				SELECT m.conversation_id, m.seq, m.server_msg_id, m.sender_id, m.sender_label, m.content, m.send_time
				FROM messages_fts f
				JOIN messages m ON m.rowid_id = f.rowid
				WHERE f.content MATCH ? AND m.conversation_id = ? AND m.revoked = 0
				ORDER BY m.send_time DESC
				LIMIT ?
			`, escaped, conversationID, limit)
		} else {
			rows, err = s.db.Query(`
				SELECT m.conversation_id, m.seq, m.server_msg_id, m.sender_id, m.sender_label, m.content, m.send_time
				FROM messages_fts f
				JOIN messages m ON m.rowid_id = f.rowid
				WHERE f.content MATCH ? AND m.revoked = 0
				ORDER BY m.send_time DESC
				LIMIT ?
			`, escaped, limit)
		}
	} else {
		likePattern := "%" + q + "%"
		if conversationID != "" {
			rows, err = s.db.Query(`
				SELECT conversation_id, seq, server_msg_id, sender_id, sender_label, content, send_time
				FROM messages
				WHERE conversation_id = ? AND revoked = 0 AND content LIKE ?
				ORDER BY send_time DESC
				LIMIT ?
			`, conversationID, likePattern, limit)
		} else {
			rows, err = s.db.Query(`
				SELECT conversation_id, seq, server_msg_id, sender_id, sender_label, content, send_time
				FROM messages
				WHERE revoked = 0 AND content LIKE ?
				ORDER BY send_time DESC
				LIMIT ?
			`, likePattern, limit)
		}
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var hits []SearchHit
	for rows.Next() {
		var h SearchHit
		if err := rows.Scan(&h.ConversationID, &h.Sequence, &h.ServerMsgID, &h.SenderID, &h.SenderLabel, &h.Content, &h.SendTime); err != nil {
			return nil, err
		}
		hits = append(hits, h)
	}
	return hits, rows.Err()
}

type queryRower interface {
	QueryRow(query string, args ...any) *sql.Row
}

func (s *SQLiteStore) getConversationTx(q queryRower, conversationID string) (engine.ConversationRecord, bool, error) {
	var item engine.ConversationRecord
	var pinned, notNotify int
	var rangesJSON string
	err := q.QueryRow(`
		SELECT c.conversation_id, c.title, c.subtitle, c.kind, c.last_msg_preview, c.last_msg_time,
		       c.unread_count, c.synced_max_seq, c.server_max_seq,
		       MAX(c.peer_delivered_seq, COALESCE(w.peer_delivered_seq, 0)),
		       MAX(c.peer_read_seq, COALESCE(w.peer_read_seq, 0)),
		       c.pinned, c.not_notify, COALESCE(cov.ranges_json, '[]')
		FROM conversations c
		LEFT JOIN control_watermarks w ON w.conversation_id = c.conversation_id
		LEFT JOIN conversation_coverage cov ON cov.conversation_id = c.conversation_id
		WHERE c.conversation_id = ?
	`, conversationID).Scan(
		&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
		&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
		&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.PeerDeliveredSeq, &item.PeerReadSeq,
		&pinned, &notNotify, &rangesJSON,
	)
	if err == sql.ErrNoRows {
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

func (s *SQLiteStore) getControlWatermarkTx(q queryRower, conversationID string) (int64, int64, error) {
	var deliveredSeq, readSeq int64
	err := q.QueryRow(`
		SELECT peer_delivered_seq, peer_read_seq
		FROM control_watermarks
		WHERE conversation_id = ?
	`, conversationID).Scan(&deliveredSeq, &readSeq)
	if err == sql.ErrNoRows {
		return 0, 0, nil
	}
	return deliveredSeq, readSeq, err
}

func (s *SQLiteStore) getCoveredRangesTx(q queryRower, conversationID string) ([]imsync.SeqInterval, error) {
	var raw string
	err := q.QueryRow(`SELECT ranges_json FROM conversation_coverage WHERE conversation_id = ?`, conversationID).Scan(&raw)
	if err == sql.ErrNoRows {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return decodeCoveredRanges(raw), nil
}

func (s *SQLiteStore) saveCoveredRangesTx(tx *sql.Tx, conversationID string, ranges []imsync.SeqInterval) error {
	norm := imsync.NormalizeIntervals(ranges)
	encoded, err := json.Marshal(norm)
	if err != nil {
		return err
	}
	_, err = tx.Exec(`
		INSERT INTO conversation_coverage(conversation_id, ranges_json) VALUES (?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET ranges_json = excluded.ranges_json
	`, conversationID, string(encoded))
	return err
}

func decodeCoveredRanges(raw string) []imsync.SeqInterval {
	if raw == "" || raw == "[]" || raw == "null" {
		return nil
	}
	var parsed []imsync.SeqInterval
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		return nil
	}
	return imsync.NormalizeIntervals(parsed)
}

func (s *SQLiteStore) upsertMessageTx(tx *sql.Tx, msg engine.MessageRecord) (engine.MessageRecord, error) {
	rowID, existing, found, err := s.findExistingMessageTx(tx, msg)
	if err != nil {
		return engine.MessageRecord{}, err
	}
	if found {
		msg = mergeRecord(existing, msg)
	}
	if err := s.applyDecorationsTx(tx, &msg); err != nil {
		return engine.MessageRecord{}, err
	}
	if found {
		if _, err := tx.Exec(`
			UPDATE messages
			SET msg_id=?, seq=?, client_msg_id=?, server_msg_id=?, sender_id=?, sender_label=?,
			    content_type=?, content=?, self=?, send_time=?, create_time=?, status=?, delivery_state=?,
			    error_code=?, error_reason=?, revoked=?, revoked_by=?, revoked_at=?, mutation_version=?
			WHERE rowid_id=?
		`,
			msg.ID, msg.Sequence, msg.ClientMsgID, msg.ServerMsgID, msg.SenderID, msg.SenderLabel,
			msg.ContentType, msg.Content, boolToInt(msg.Self), msg.SendTime, msg.CreateTime, msg.Status, msg.DeliveryState,
			msg.ErrorCode, msg.ErrorReason, boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion,
			rowID,
		); err != nil {
			return engine.MessageRecord{}, err
		}
		if err := s.syncFTSTx(tx, rowID, msg); err != nil {
			return engine.MessageRecord{}, err
		}
		return msg, nil
	}

	res, err := tx.Exec(`
		INSERT INTO messages (
			msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			content_type, content, self, send_time, create_time, status, delivery_state,
			error_code, error_reason, revoked, revoked_by, revoked_at, mutation_version
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`,
		msg.ID, msg.ConversationID, msg.Sequence, msg.ClientMsgID, msg.ServerMsgID, msg.SenderID, msg.SenderLabel,
		msg.ContentType, msg.Content, boolToInt(msg.Self), msg.SendTime, msg.CreateTime, msg.Status, msg.DeliveryState,
		msg.ErrorCode, msg.ErrorReason, boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion,
	)
	if err != nil {
		return engine.MessageRecord{}, err
	}
	insertedID, err := res.LastInsertId()
	if err != nil {
		return engine.MessageRecord{}, err
	}
	if err := s.syncFTSTx(tx, insertedID, msg); err != nil {
		return engine.MessageRecord{}, err
	}
	return msg, nil
}

func (s *SQLiteStore) findExistingMessageTx(tx *sql.Tx, msg engine.MessageRecord) (int64, engine.MessageRecord, bool, error) {
	scanOne := func(query string, args ...any) (int64, engine.MessageRecord, bool, error) {
		var rowID int64
		var item engine.MessageRecord
		var selfInt, revokedInt int
		err := tx.QueryRow(query, args...).Scan(
			&rowID, &item.ID, &item.ConversationID, &item.Sequence, &item.ClientMsgID, &item.ServerMsgID,
			&item.SenderID, &item.SenderLabel, &item.ContentType, &item.Content, &selfInt,
			&item.SendTime, &item.CreateTime, &item.Status, &item.DeliveryState, &item.ErrorCode, &item.ErrorReason,
			&revokedInt, &item.RevokedBy, &item.RevokedAt, &item.MutationVersion,
		)
		if err == sql.ErrNoRows {
			return 0, engine.MessageRecord{}, false, nil
		}
		if err != nil {
			return 0, engine.MessageRecord{}, false, err
		}
		item.Self = selfInt != 0
		item.Revoked = revokedInt != 0
		return rowID, item, true, nil
	}

	if msg.ServerMsgID != "" {
		rowID, item, found, err := scanOne(`
			SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
			       revoked, revoked_by, revoked_at, mutation_version
			FROM messages WHERE conversation_id = ? AND server_msg_id = ? LIMIT 1
		`, msg.ConversationID, msg.ServerMsgID)
		if err != nil || found {
			return rowID, item, found, err
		}
	}

	if msg.ClientMsgID != "" {
		if msg.SenderID != "" {
			rowID, item, found, err := scanOne(`
				SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
				       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
				       revoked, revoked_by, revoked_at, mutation_version
				FROM messages
				WHERE conversation_id = ? AND client_msg_id = ?
				  AND (sender_id = ? OR (sender_id = '' AND self = ?))
				  AND (? = '' OR server_msg_id = '' OR server_msg_id = ?)
				LIMIT 1
			`, msg.ConversationID, msg.ClientMsgID, msg.SenderID, boolToInt(msg.Self), msg.ServerMsgID, msg.ServerMsgID)
			if err != nil || found {
				return rowID, item, found, err
			}
		} else {
			rowID, item, found, err := scanOne(`
				SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
				       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
				       revoked, revoked_by, revoked_at, mutation_version
				FROM messages
				WHERE conversation_id = ? AND client_msg_id = ?
				  AND self = ?
				  AND (? = '' OR server_msg_id = '' OR server_msg_id = ?)
				LIMIT 1
			`, msg.ConversationID, msg.ClientMsgID, boolToInt(msg.Self), msg.ServerMsgID, msg.ServerMsgID)
			if err != nil || found {
				return rowID, item, found, err
			}
		}
	}

	if msg.Sequence > 0 {
		return scanOne(`
			SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
			       revoked, revoked_by, revoked_at, mutation_version
			FROM messages
			WHERE conversation_id = ? AND seq = ?
			  AND (? = '' OR server_msg_id = '' OR server_msg_id = ?)
			LIMIT 1
		`, msg.ConversationID, msg.Sequence, msg.ServerMsgID, msg.ServerMsgID)
	}

	return 0, engine.MessageRecord{}, false, nil
}

func (s *SQLiteStore) findRejectedSelfMessageTx(
	tx *sql.Tx,
	update sdktypes.MessageSendRejectedUpdate,
	currentUserID string,
) (int64, engine.MessageRecord, bool, error) {
	scanOne := func(query string, args ...any) (int64, engine.MessageRecord, bool, error) {
		var rowID int64
		var item engine.MessageRecord
		var selfInt, revokedInt int
		err := tx.QueryRow(query, args...).Scan(
			&rowID, &item.ID, &item.ConversationID, &item.Sequence, &item.ClientMsgID, &item.ServerMsgID,
			&item.SenderID, &item.SenderLabel, &item.ContentType, &item.Content, &selfInt,
			&item.SendTime, &item.CreateTime, &item.Status, &item.DeliveryState, &item.ErrorCode, &item.ErrorReason,
			&revokedInt, &item.RevokedBy, &item.RevokedAt, &item.MutationVersion,
		)
		if err == sql.ErrNoRows {
			return 0, engine.MessageRecord{}, false, nil
		}
		if err != nil {
			return 0, engine.MessageRecord{}, false, err
		}
		item.Self = selfInt != 0
		item.Revoked = revokedInt != 0
		return rowID, item, true, nil
	}

	const selectCols = `
		SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
		       revoked, revoked_by, revoked_at, mutation_version
		FROM messages
	`
	if update.ServerMsgID != "" {
		var (
			rowID int64
			item  engine.MessageRecord
			found bool
			err   error
		)
		if update.ConversationID != "" {
			rowID, item, found, err = scanOne(
				selectCols+` WHERE conversation_id = ? AND server_msg_id = ? AND (self = 1 OR (? != '' AND sender_id = ?)) LIMIT 1`,
				update.ConversationID, update.ServerMsgID, currentUserID, currentUserID,
			)
		} else {
			rowID, item, found, err = scanOne(
				selectCols+` WHERE server_msg_id = ? AND (self = 1 OR (? != '' AND sender_id = ?)) LIMIT 1`,
				update.ServerMsgID, currentUserID, currentUserID,
			)
		}
		if err != nil || found {
			return rowID, item, found, err
		}
	}
	if update.ClientMsgID != "" {
		if update.ConversationID != "" {
			return scanOne(
				selectCols+` WHERE conversation_id = ? AND client_msg_id = ? AND (self = 1 OR (? != '' AND sender_id = ?)) AND (? = '' OR server_msg_id = '' OR server_msg_id = ?) LIMIT 1`,
				update.ConversationID, update.ClientMsgID, currentUserID, currentUserID, update.ServerMsgID, update.ServerMsgID,
			)
		}
		return scanOne(
			selectCols+` WHERE client_msg_id = ? AND (self = 1 OR (? != '' AND sender_id = ?)) AND (? = '' OR server_msg_id = '' OR server_msg_id = ?) LIMIT 1`,
			update.ClientMsgID, currentUserID, currentUserID, update.ServerMsgID, update.ServerMsgID,
		)
	}
	return 0, engine.MessageRecord{}, false, nil
}

func (s *SQLiteStore) applyDecorationsTx(tx *sql.Tx, msg *engine.MessageRecord) error {
	if msg == nil {
		return nil
	}
	if msg.Self && msg.Sequence > 0 {
		peerDelivered, peerRead, err := s.getControlWatermarkTx(tx, msg.ConversationID)
		if err != nil {
			return err
		}
		if conv, ok, err := s.getConversationTx(tx, msg.ConversationID); err == nil && ok {
			if conv.PeerDeliveredSeq > peerDelivered {
				peerDelivered = conv.PeerDeliveredSeq
			}
			if conv.PeerReadSeq > peerRead {
				peerRead = conv.PeerReadSeq
			}
		}
		if peerRead > 0 && msg.Sequence <= peerRead {
			msg.DeliveryState = string(sdktypes.MessageDeliveryRead)
		} else if peerDelivered > 0 && msg.Sequence <= peerDelivered &&
			msg.DeliveryState != string(sdktypes.MessageDeliveryRead) {
			msg.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
		} else if msg.DeliveryState != "failed" &&
			deliveryPriority(msg.DeliveryState) < deliveryPriority(string(sdktypes.MessageDeliveryCommitted)) {
			msg.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
		}
	}
	if msg.ServerMsgID != "" {
		var version, revokedAt int64
		var revokedBy string
		err := tx.QueryRow(`
			SELECT mutation_version, revoked_by, revoked_at
			FROM revoke_tombstones
			WHERE conversation_id = ? AND server_msg_id = ?
		`, msg.ConversationID, msg.ServerMsgID).Scan(&version, &revokedBy, &revokedAt)
		if err == nil && version >= msg.MutationVersion {
			msg.Revoked = true
			msg.RevokedBy = revokedBy
			msg.RevokedAt = revokedAt
			msg.MutationVersion = version
			msg.Content = engine.RevokedPlaceholder
		}
	}
	return nil
}

func (s *SQLiteStore) stageDeliveryAckTx(tx *sql.Tx, ack engine.PendingDeliveryAck) error {
	var maxExisting sql.NullInt64
	if err := tx.QueryRow(`SELECT MAX(delivered_seq) FROM pending_delivery_acks WHERE conversation_id = ?`, ack.ConversationID).Scan(&maxExisting); err != nil {
		return err
	}
	if maxExisting.Valid && maxExisting.Int64 >= ack.DeliveredSeq {
		return nil
	}
	if _, err := tx.Exec(`DELETE FROM pending_delivery_acks WHERE conversation_id = ?`, ack.ConversationID); err != nil {
		return err
	}
	_, err := tx.Exec(`INSERT INTO pending_delivery_acks(operation_id, conversation_id, delivered_seq) VALUES (?, ?, ?)`,
		ack.OperationID, ack.ConversationID, ack.DeliveredSeq)
	return err
}

func (s *SQLiteStore) updatePeerDeliveredTx(tx *sql.Tx, conversationID string, deliveredSeq int64) error {
	if conversationID == "" || deliveredSeq <= 0 {
		return nil
	}
	if _, err := tx.Exec(`
		INSERT INTO control_watermarks(conversation_id, peer_delivered_seq) VALUES (?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET peer_delivered_seq = MAX(peer_delivered_seq, excluded.peer_delivered_seq)
	`, conversationID, deliveredSeq); err != nil {
		return err
	}
	if _, err := tx.Exec(`
		UPDATE conversations SET peer_delivered_seq = MAX(peer_delivered_seq, ?) WHERE conversation_id = ?
	`, deliveredSeq, conversationID); err != nil {
		return err
	}
	_, err := tx.Exec(`
		UPDATE messages
		SET delivery_state = ?
		WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ?
		  AND delivery_state != ? AND delivery_state != ?
	`, string(sdktypes.MessageDeliveryDelivered), conversationID, deliveredSeq,
		string(sdktypes.MessageDeliveryRead), string(sdktypes.MessageDeliveryFailed))
	return err
}

func (s *SQLiteStore) updatePeerReadTx(tx *sql.Tx, conversationID string, readSeq int64) error {
	if conversationID == "" || readSeq <= 0 {
		return nil
	}
	if _, err := tx.Exec(`
		INSERT INTO control_watermarks(conversation_id, peer_read_seq) VALUES (?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET peer_read_seq = MAX(peer_read_seq, excluded.peer_read_seq)
	`, conversationID, readSeq); err != nil {
		return err
	}
	if _, err := tx.Exec(`
		UPDATE conversations SET peer_read_seq = MAX(peer_read_seq, ?) WHERE conversation_id = ?
	`, readSeq, conversationID); err != nil {
		return err
	}
	_, err := tx.Exec(`
		UPDATE messages
		SET delivery_state = ?
		WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ? AND delivery_state != ?
	`, string(sdktypes.MessageDeliveryRead), conversationID, readSeq, string(sdktypes.MessageDeliveryFailed))
	return err
}

func (s *SQLiteStore) applyRevokeTx(tx *sql.Tx, tombstone engine.RevokeTombstone) (engine.MessageRecord, bool, error) {
	if tombstone.ServerMsgID == "" || tombstone.ConversationID == "" {
		return engine.MessageRecord{}, false, nil
	}
	var currentVer int64
	err := tx.QueryRow(`
		SELECT mutation_version FROM revoke_tombstones WHERE conversation_id = ? AND server_msg_id = ?
	`, tombstone.ConversationID, tombstone.ServerMsgID).Scan(&currentVer)
	if err == nil && currentVer > tombstone.MutationVersion {
		return engine.MessageRecord{}, false, nil
	}
	if _, err := tx.Exec(`
		INSERT INTO revoke_tombstones(conversation_id, server_msg_id, mutation_version, revoked_by, revoked_at)
		VALUES (?, ?, ?, ?, ?)
		ON CONFLICT(conversation_id, server_msg_id) DO UPDATE SET
			mutation_version=excluded.mutation_version,
			revoked_by=excluded.revoked_by,
			revoked_at=excluded.revoked_at
	`, tombstone.ConversationID, tombstone.ServerMsgID, tombstone.MutationVersion, tombstone.RevokedBy, tombstone.RevokedAt); err != nil {
		return engine.MessageRecord{}, false, err
	}

	var rowID int64
	var msg engine.MessageRecord
	var selfInt, revokedInt int
	err = tx.QueryRow(`
		SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		       content_type, content, self, send_time, create_time, status, delivery_state, error_code, error_reason,
		       revoked, revoked_by, revoked_at, mutation_version
		FROM messages
		WHERE conversation_id = ? AND server_msg_id = ?
		LIMIT 1
	`, tombstone.ConversationID, tombstone.ServerMsgID).Scan(
		&rowID, &msg.ID, &msg.ConversationID, &msg.Sequence, &msg.ClientMsgID, &msg.ServerMsgID,
		&msg.SenderID, &msg.SenderLabel, &msg.ContentType, &msg.Content, &selfInt,
		&msg.SendTime, &msg.CreateTime, &msg.Status, &msg.DeliveryState, &msg.ErrorCode, &msg.ErrorReason,
		&revokedInt, &msg.RevokedBy, &msg.RevokedAt, &msg.MutationVersion,
	)
	if err == sql.ErrNoRows {
		return engine.MessageRecord{}, false, nil
	}
	if err != nil {
		return engine.MessageRecord{}, false, err
	}
	if tombstone.MutationVersion < msg.MutationVersion {
		return engine.MessageRecord{}, false, nil
	}
	msg.Self = selfInt != 0
	msg.Revoked = true
	msg.RevokedBy = tombstone.RevokedBy
	msg.RevokedAt = tombstone.RevokedAt
	msg.MutationVersion = tombstone.MutationVersion
	msg.Content = engine.RevokedPlaceholder

	if _, err := tx.Exec(`
		UPDATE messages
		SET revoked = 1, revoked_by = ?, revoked_at = ?, mutation_version = ?, content = ?
		WHERE rowid_id = ?
	`, msg.RevokedBy, msg.RevokedAt, msg.MutationVersion, msg.Content, rowID); err != nil {
		return engine.MessageRecord{}, false, err
	}
	if err := s.syncFTSTx(tx, rowID, msg); err != nil {
		return engine.MessageRecord{}, false, err
	}
	return msg, true, nil
}

func (s *SQLiteStore) syncFTSTx(tx *sql.Tx, rowID int64, msg engine.MessageRecord) error {
	if _, err := tx.Exec(`DELETE FROM messages_fts WHERE rowid = ?`, rowID); err != nil {
		return err
	}
	if msg.Revoked || strings.TrimSpace(msg.Content) == "" {
		return nil
	}
	_, err := tx.Exec(`INSERT INTO messages_fts(rowid, content, conversation_id, seq) VALUES (?, ?, ?, ?)`,
		rowID, msg.Content, msg.ConversationID, msg.Sequence)
	return err
}

func scanMessageRow(rows *sql.Rows) (engine.MessageRecord, error) {
	var item engine.MessageRecord
	var selfInt, revokedInt int
	if err := rows.Scan(
		&item.ID, &item.ConversationID, &item.Sequence, &item.ClientMsgID, &item.ServerMsgID,
		&item.SenderID, &item.SenderLabel, &item.ContentType, &item.Content, &selfInt,
		&item.SendTime, &item.CreateTime, &item.Status, &item.DeliveryState, &item.ErrorCode, &item.ErrorReason,
		&revokedInt, &item.RevokedBy, &item.RevokedAt, &item.MutationVersion,
	); err != nil {
		return engine.MessageRecord{}, err
	}
	item.Self = selfInt != 0
	item.Revoked = revokedInt != 0
	return item, nil
}

func migrateSQLiteMessagesColumns(db *sql.DB) error {
	rows, err := db.Query(`PRAGMA table_info(messages)`)
	if err != nil {
		return err
	}
	existing := make(map[string]struct{})
	for rows.Next() {
		var cid, notNull, pk int
		var name, colType string
		var dflt sql.NullString
		if err := rows.Scan(&cid, &name, &colType, &notNull, &dflt, &pk); err != nil {
			_ = rows.Close()
			return err
		}
		existing[name] = struct{}{}
	}
	if err := rows.Close(); err != nil {
		return err
	}
	alterStmts := []struct {
		col  string
		stmt string
	}{
		{"status", `ALTER TABLE messages ADD COLUMN status INTEGER NOT NULL DEFAULT 0`},
		{"error_code", `ALTER TABLE messages ADD COLUMN error_code INTEGER NOT NULL DEFAULT 0`},
		{"error_reason", `ALTER TABLE messages ADD COLUMN error_reason TEXT NOT NULL DEFAULT ''`},
	}
	for _, item := range alterStmts {
		if _, ok := existing[item.col]; !ok {
			if _, err := db.Exec(item.stmt); err != nil {
				return err
			}
		}
	}
	return nil
}

func mergeRecord(existing, incoming engine.MessageRecord) engine.MessageRecord {
	merged := existing
	incomingAuthoritative := incoming.Sequence > 0
	existingAuthoritative := existing.Sequence > 0
	preferExistingPayload := existingAuthoritative && !incomingAuthoritative

	if incomingAuthoritative {
		if incoming.ID != "" {
			merged.ID = incoming.ID
		}
	} else if !existingAuthoritative && incoming.ID != "" {
		merged.ID = incoming.ID
	}
	if incoming.Sequence > merged.Sequence {
		merged.Sequence = incoming.Sequence
	}
	if incomingAuthoritative {
		if incoming.ServerMsgID != "" {
			merged.ServerMsgID = incoming.ServerMsgID
		}
	} else if !existingAuthoritative && incoming.ServerMsgID != "" {
		merged.ServerMsgID = incoming.ServerMsgID
	}
	if incoming.ClientMsgID != "" {
		merged.ClientMsgID = incoming.ClientMsgID
	}
	if incoming.SenderID != "" {
		merged.SenderID = incoming.SenderID
	}
	if incoming.SenderLabel != "" {
		merged.SenderLabel = incoming.SenderLabel
	}
	if !preferExistingPayload && incoming.ContentType != 0 {
		merged.ContentType = incoming.ContentType
	}
	if !merged.Revoked {
		if incomingAuthoritative {
			merged.Content = incoming.Content
		} else if !preferExistingPayload && incoming.Content != "" {
			merged.Content = incoming.Content
		}
	}
	if !preferExistingPayload && incoming.SendTime > 0 {
		merged.SendTime = incoming.SendTime
	}
	if !preferExistingPayload && incoming.CreateTime > 0 {
		merged.CreateTime = incoming.CreateTime
	}
	if incoming.DeliveryState == string(sdktypes.MessageDeliveryFailed) {
		if merged.Sequence == 0 && deliveryPriority(merged.DeliveryState) < deliveryPriority(string(sdktypes.MessageDeliveryCommitted)) {
			merged.DeliveryState = string(sdktypes.MessageDeliveryFailed)
			merged.Status = sdktypes.MessageStatusFailed
			if incoming.ErrorCode != 0 {
				merged.ErrorCode = incoming.ErrorCode
			}
			if incoming.ErrorReason != "" {
				merged.ErrorReason = incoming.ErrorReason
			}
		}
	} else {
		if incoming.DeliveryState != "" && deliveryPriority(incoming.DeliveryState) > deliveryPriority(merged.DeliveryState) {
			merged.DeliveryState = incoming.DeliveryState
			if deliveryPriority(merged.DeliveryState) >= deliveryPriority(string(sdktypes.MessageDeliveryCommitted)) {
				merged.ErrorCode = 0
				merged.ErrorReason = ""
			}
		}
		if incoming.Status != 0 && !(merged.Sequence > 0 && incoming.Status == sdktypes.MessageStatusFailed) {
			merged.Status = incoming.Status
		}
	}
	if incoming.Revoked && incoming.MutationVersion >= merged.MutationVersion {
		merged.Revoked = true
		merged.RevokedBy = incoming.RevokedBy
		merged.RevokedAt = incoming.RevokedAt
		merged.MutationVersion = incoming.MutationVersion
		merged.Content = engine.RevokedPlaceholder
	}
	return merged
}

func deliveryPriority(state string) int {
	switch state {
	case string(sdktypes.MessageDeliverySending):
		return 1
	case string(sdktypes.MessageDeliveryBrokerAccepted):
		return 2
	case "sent", string(sdktypes.MessageDeliveryCommitted):
		return 3
	case string(sdktypes.MessageDeliveryDelivered):
		return 4
	case string(sdktypes.MessageDeliveryRead):
		return 5
	default:
		return 0
	}
}

func boolToInt(v bool) int {
	if v {
		return 1
	}
	return 0
}

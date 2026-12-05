package store

import (
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
	_ "modernc.org/sqlite"
)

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
	delivery_state   TEXT NOT NULL DEFAULT '',
	revoked          INTEGER NOT NULL DEFAULT 0,
	revoked_by       TEXT NOT NULL DEFAULT '',
	revoked_at       INTEGER NOT NULL DEFAULT 0,
	mutation_version INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_messages_conv_seq ON messages(conversation_id, seq DESC, send_time DESC);
CREATE INDEX IF NOT EXISTS idx_messages_server ON messages(conversation_id, server_msg_id);
CREATE INDEX IF NOT EXISTS idx_messages_client ON messages(conversation_id, client_msg_id);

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

CREATE TABLE IF NOT EXISTS sync_state (
	id                  INTEGER PRIMARY KEY CHECK (id = 1),
	conversation_cursor TEXT NOT NULL DEFAULT '{}',
	control_cursor      INTEGER NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO sync_state(id, conversation_cursor, control_cursor) VALUES (1, '{}', 0);
`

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

// SQLiteStore 实现 engine.Store 契约，按 userID 隔离数据库文件，提供 WAL 原子事务与 FTS5 检索。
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

// Open 打开指定路径的 SQLite 存储并初始化 schema。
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

func (s *SQLiteStore) ListConversations() ([]engine.ConversationRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`
		SELECT conversation_id, title, subtitle, kind, last_msg_preview, last_msg_time,
		       unread_count, synced_max_seq, server_max_seq, peer_delivered_seq, peer_read_seq,
		       pinned, not_notify
		FROM conversations
		ORDER BY pinned DESC, last_msg_time DESC, conversation_id ASC
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var result []engine.ConversationRecord
	for rows.Next() {
		var item engine.ConversationRecord
		var pinned, notNotify int
		if err := rows.Scan(
			&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
			&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
			&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.PeerDeliveredSeq, &item.PeerReadSeq,
			&pinned, &notNotify,
		); err != nil {
			return nil, err
		}
		item.Pinned = pinned != 0
		item.NotNotify = notNotify != 0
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
		if existing, ok, err := s.getConversationTx(tx, item.ConversationID); err == nil && ok {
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
	if _, err := tx.Exec(`DELETE FROM conversations WHERE conversation_id = ?`, conversationID); err != nil {
		return err
	}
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
			       content_type, content, self, send_time, create_time, delivery_state,
			       revoked, revoked_by, revoked_at, mutation_version
			FROM messages
			WHERE conversation_id = ? AND seq > 0 AND seq < ?
			ORDER BY seq DESC, send_time DESC, rowid_id DESC
			LIMIT ?
		`, conversationID, beforeSeq, limit)
	} else {
		rows, err = s.db.Query(`
			SELECT msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
			       content_type, content, self, send_time, create_time, delivery_state,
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
	// 反转为按时间/seq 升序返回给上层渲染。
	for i, j := 0, len(desc)-1; i < j; i, j = i+1, j-1 {
		desc[i], desc[j] = desc[j], desc[i]
	}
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
		       content_type, content, self, send_time, create_time, delivery_state,
		       revoked, revoked_by, revoked_at, mutation_version
		FROM messages
		WHERE client_msg_id = ?
		LIMIT 1
	`, clientMsgID).Scan(
		&rowID, &msg.ID, &msg.ConversationID, &msg.Sequence, &msg.ClientMsgID, &msg.ServerMsgID,
		&msg.SenderID, &msg.SenderLabel, &msg.ContentType, &msg.Content, &selfInt,
		&msg.SendTime, &msg.CreateTime, &msg.DeliveryState,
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
		SET msg_id = ?, server_msg_id = ?, seq = ?, create_time = ?, delivery_state = ?,
		    revoked = ?, revoked_by = ?, revoked_at = ?, mutation_version = ?, content = ?
		WHERE rowid_id = ?
	`,
		msg.ID, msg.ServerMsgID, msg.Sequence, msg.CreateTime, msg.DeliveryState,
		boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion, msg.Content,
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
	err := q.QueryRow(`
		SELECT conversation_id, title, subtitle, kind, last_msg_preview, last_msg_time,
		       unread_count, synced_max_seq, server_max_seq, peer_delivered_seq, peer_read_seq,
		       pinned, not_notify
		FROM conversations
		WHERE conversation_id = ?
	`, conversationID).Scan(
		&item.ConversationID, &item.Title, &item.Subtitle, &item.Kind,
		&item.LastMessagePreview, &item.LastMessageTime, &item.UnreadCount,
		&item.SyncedMaxSeq, &item.ServerMaxSeq, &item.PeerDeliveredSeq, &item.PeerReadSeq,
		&pinned, &notNotify,
	)
	if err == sql.ErrNoRows {
		return engine.ConversationRecord{}, false, nil
	}
	if err != nil {
		return engine.ConversationRecord{}, false, err
	}
	item.Pinned = pinned != 0
	item.NotNotify = notNotify != 0
	return item, true, nil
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
			    content_type=?, content=?, self=?, send_time=?, create_time=?, delivery_state=?,
			    revoked=?, revoked_by=?, revoked_at=?, mutation_version=?
			WHERE rowid_id=?
		`,
			msg.ID, msg.Sequence, msg.ClientMsgID, msg.ServerMsgID, msg.SenderID, msg.SenderLabel,
			msg.ContentType, msg.Content, boolToInt(msg.Self), msg.SendTime, msg.CreateTime, msg.DeliveryState,
			boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion,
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
			content_type, content, self, send_time, create_time, delivery_state,
			revoked, revoked_by, revoked_at, mutation_version
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`,
		msg.ID, msg.ConversationID, msg.Sequence, msg.ClientMsgID, msg.ServerMsgID, msg.SenderID, msg.SenderLabel,
		msg.ContentType, msg.Content, boolToInt(msg.Self), msg.SendTime, msg.CreateTime, msg.DeliveryState,
		boolToInt(msg.Revoked), msg.RevokedBy, msg.RevokedAt, msg.MutationVersion,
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
	var (
		query string
		args  []any
	)
	switch {
	case msg.ServerMsgID != "":
		query = `SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		                content_type, content, self, send_time, create_time, delivery_state,
		                revoked, revoked_by, revoked_at, mutation_version
		         FROM messages WHERE conversation_id = ? AND server_msg_id = ? LIMIT 1`
		args = []any{msg.ConversationID, msg.ServerMsgID}
	case msg.ClientMsgID != "":
		query = `SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		                content_type, content, self, send_time, create_time, delivery_state,
		                revoked, revoked_by, revoked_at, mutation_version
		         FROM messages WHERE conversation_id = ? AND client_msg_id = ? LIMIT 1`
		args = []any{msg.ConversationID, msg.ClientMsgID}
	case msg.Sequence > 0:
		query = `SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
		                content_type, content, self, send_time, create_time, delivery_state,
		                revoked, revoked_by, revoked_at, mutation_version
		         FROM messages WHERE conversation_id = ? AND seq = ? LIMIT 1`
		args = []any{msg.ConversationID, msg.Sequence}
	default:
		return 0, engine.MessageRecord{}, false, nil
	}

	var rowID int64
	var item engine.MessageRecord
	var selfInt, revokedInt int
	err := tx.QueryRow(query, args...).Scan(
		&rowID, &item.ID, &item.ConversationID, &item.Sequence, &item.ClientMsgID, &item.ServerMsgID,
		&item.SenderID, &item.SenderLabel, &item.ContentType, &item.Content, &selfInt,
		&item.SendTime, &item.CreateTime, &item.DeliveryState,
		&revokedInt, &item.RevokedBy, &item.RevokedAt, &item.MutationVersion,
	)
	if err == sql.ErrNoRows {
		// 二次匹配：当服务端消息同时带有 clientMsgID 时尝试匹配本地乐观发送消息。
		if msg.ServerMsgID != "" && msg.ClientMsgID != "" {
			err = tx.QueryRow(`
				SELECT rowid_id, msg_id, conversation_id, seq, client_msg_id, server_msg_id, sender_id, sender_label,
				       content_type, content, self, send_time, create_time, delivery_state,
				       revoked, revoked_by, revoked_at, mutation_version
				FROM messages WHERE conversation_id = ? AND client_msg_id = ? LIMIT 1
			`, msg.ConversationID, msg.ClientMsgID).Scan(
				&rowID, &item.ID, &item.ConversationID, &item.Sequence, &item.ClientMsgID, &item.ServerMsgID,
				&item.SenderID, &item.SenderLabel, &item.ContentType, &item.Content, &selfInt,
				&item.SendTime, &item.CreateTime, &item.DeliveryState,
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
		return 0, engine.MessageRecord{}, false, nil
	}
	if err != nil {
		return 0, engine.MessageRecord{}, false, err
	}
	item.Self = selfInt != 0
	item.Revoked = revokedInt != 0
	return rowID, item, true, nil
}

func (s *SQLiteStore) applyDecorationsTx(tx *sql.Tx, msg *engine.MessageRecord) error {
	if msg == nil {
		return nil
	}
	if conv, ok, err := s.getConversationTx(tx, msg.ConversationID); err == nil && ok && msg.Self && msg.Sequence > 0 {
		if conv.PeerReadSeq > 0 && msg.Sequence <= conv.PeerReadSeq {
			msg.DeliveryState = string(sdktypes.MessageDeliveryRead)
		} else if conv.PeerDeliveredSeq > 0 && msg.Sequence <= conv.PeerDeliveredSeq &&
			msg.DeliveryState != string(sdktypes.MessageDeliveryRead) {
			msg.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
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
		INSERT INTO conversations(conversation_id, title, peer_delivered_seq) VALUES (?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET peer_delivered_seq = MAX(peer_delivered_seq, excluded.peer_delivered_seq)
	`, conversationID, conversationID, deliveredSeq); err != nil {
		return err
	}
	_, err := tx.Exec(`
		UPDATE messages
		SET delivery_state = ?
		WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ? AND delivery_state != ?
	`, string(sdktypes.MessageDeliveryDelivered), conversationID, deliveredSeq, string(sdktypes.MessageDeliveryRead))
	return err
}

func (s *SQLiteStore) updatePeerReadTx(tx *sql.Tx, conversationID string, readSeq int64) error {
	if conversationID == "" || readSeq <= 0 {
		return nil
	}
	if _, err := tx.Exec(`
		INSERT INTO conversations(conversation_id, title, peer_read_seq) VALUES (?, ?, ?)
		ON CONFLICT(conversation_id) DO UPDATE SET peer_read_seq = MAX(peer_read_seq, excluded.peer_read_seq)
	`, conversationID, conversationID, readSeq); err != nil {
		return err
	}
	_, err := tx.Exec(`
		UPDATE messages
		SET delivery_state = ?
		WHERE conversation_id = ? AND self = 1 AND seq > 0 AND seq <= ?
	`, string(sdktypes.MessageDeliveryRead), conversationID, readSeq)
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
		       content_type, content, self, send_time, create_time, delivery_state,
		       revoked, revoked_by, revoked_at, mutation_version
		FROM messages
		WHERE conversation_id = ? AND server_msg_id = ?
		LIMIT 1
	`, tombstone.ConversationID, tombstone.ServerMsgID).Scan(
		&rowID, &msg.ID, &msg.ConversationID, &msg.Sequence, &msg.ClientMsgID, &msg.ServerMsgID,
		&msg.SenderID, &msg.SenderLabel, &msg.ContentType, &msg.Content, &selfInt,
		&msg.SendTime, &msg.CreateTime, &msg.DeliveryState,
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
		&item.SendTime, &item.CreateTime, &item.DeliveryState,
		&revokedInt, &item.RevokedBy, &item.RevokedAt, &item.MutationVersion,
	); err != nil {
		return engine.MessageRecord{}, err
	}
	item.Self = selfInt != 0
	item.Revoked = revokedInt != 0
	return item, nil
}

func mergeRecord(existing, incoming engine.MessageRecord) engine.MessageRecord {
	merged := existing
	if incoming.ID != "" {
		merged.ID = incoming.ID
	}
	if incoming.Sequence > merged.Sequence {
		merged.Sequence = incoming.Sequence
	}
	if incoming.ServerMsgID != "" {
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
	if incoming.ContentType != 0 {
		merged.ContentType = incoming.ContentType
	}
	if !merged.Revoked && incoming.Content != "" {
		merged.Content = incoming.Content
	}
	if incoming.SendTime > 0 {
		merged.SendTime = incoming.SendTime
	}
	if incoming.CreateTime > 0 {
		merged.CreateTime = incoming.CreateTime
	}
	if deliveryPriority(incoming.DeliveryState) > deliveryPriority(merged.DeliveryState) {
		merged.DeliveryState = incoming.DeliveryState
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
	case string(sdktypes.MessageDeliveryDelivered):
		return 3
	case string(sdktypes.MessageDeliveryRead):
		return 4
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

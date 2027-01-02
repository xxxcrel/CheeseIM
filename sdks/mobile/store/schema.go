package store

import (
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// CurrentSchemaVersion 是当前移动端 SQLite schema 支持的最高版本。
const CurrentSchemaVersion = 1

var (
	// ErrOwnershipMismatch 表示库归属元数据与当前请求打开的身份不一致。
	ErrOwnershipMismatch = errors.New("mobile store: account ownership mismatch")
	// ErrSchemaVersionTooNew 表示库 schema 版本高于当前实现支持的版本，禁止降级写入。
	ErrSchemaVersionTooNew = errors.New("mobile store: schema version newer than supported")
	// ErrPayloadConflict 表示相同幂等身份试图复用不同载荷或不同目标会话。
	ErrPayloadConflict = errors.New("mobile store: idempotent payload conflict")
	// ErrClientMsgIDTooLong 表示 client_msg_id 超出帧头 16 字节限制。
	ErrClientMsgIDTooLong = errors.New("mobile store: clientMsgId exceeds 16 bytes")
	// ErrInvalidCursor 表示分页游标格式非法。
	ErrInvalidCursor = errors.New("mobile store: invalid pagination cursor")
	// ErrStoreClosed 表示存储句柄已关闭。
	ErrStoreClosed = errors.New("mobile store: store closed")
)

const pragmaStatements = `
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA busy_timeout=5000;
PRAGMA foreign_keys=ON;
`

// migrationV1 建立单账号移动端完整表结构与部分唯一索引。
const migrationV1 = `
CREATE TABLE IF NOT EXISTS account_meta (
	id             INTEGER PRIMARY KEY CHECK (id = 1),
	env            TEXT NOT NULL,
	app_id         TEXT NOT NULL,
	user_id        TEXT NOT NULL,
	install_id     TEXT NOT NULL,
	schema_version INTEGER NOT NULL,
	updated_at     INTEGER NOT NULL DEFAULT 0
);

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
	read_seq           INTEGER NOT NULL DEFAULT 0,
	peer_delivered_seq INTEGER NOT NULL DEFAULT 0,
	peer_read_seq      INTEGER NOT NULL DEFAULT 0,
	pinned             INTEGER NOT NULL DEFAULT 0,
	not_notify         INTEGER NOT NULL DEFAULT 0,
	receive_opt        INTEGER NOT NULL DEFAULT 0,
	updated_at         INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_conversations_page
	ON conversations(pinned DESC, updated_at DESC, conversation_id ASC);

CREATE TABLE IF NOT EXISTS drafts (
	conversation_id TEXT PRIMARY KEY,
	content         TEXT NOT NULL DEFAULT '',
	updated_at      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS messages (
	local_id         TEXT PRIMARY KEY,
	msg_id           TEXT NOT NULL DEFAULT '',
	conversation_id  TEXT NOT NULL,
	seq              INTEGER NOT NULL DEFAULT 0,
	client_msg_id    TEXT NOT NULL DEFAULT '',
	server_msg_id    TEXT NOT NULL DEFAULT '',
	intent_id        TEXT NOT NULL DEFAULT '',
	sender_id        TEXT NOT NULL DEFAULT '',
	sender_label     TEXT NOT NULL DEFAULT '',
	content_type     INTEGER NOT NULL DEFAULT 101,
	content          TEXT NOT NULL DEFAULT '',
	self             INTEGER NOT NULL DEFAULT 0,
	send_time        INTEGER NOT NULL DEFAULT 0,
	create_time      INTEGER NOT NULL DEFAULT 0,
	status           INTEGER NOT NULL DEFAULT 0,
	delivery_state   TEXT NOT NULL DEFAULT '',
	error_code       INTEGER NOT NULL DEFAULT 0,
	error_reason     TEXT NOT NULL DEFAULT '',
	revoked          INTEGER NOT NULL DEFAULT 0,
	revoked_by       TEXT NOT NULL DEFAULT '',
	revoked_at       INTEGER NOT NULL DEFAULT 0,
	mutation_version INTEGER NOT NULL DEFAULT 0,
	local_order      INTEGER NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_messages_conv_seq
	ON messages(conversation_id, seq) WHERE seq > 0;
CREATE UNIQUE INDEX IF NOT EXISTS uk_messages_conv_server_msg
	ON messages(conversation_id, server_msg_id) WHERE server_msg_id != '';
CREATE UNIQUE INDEX IF NOT EXISTS uk_messages_conv_sender_client
	ON messages(conversation_id, sender_id, client_msg_id) WHERE client_msg_id != '';
CREATE UNIQUE INDEX IF NOT EXISTS uk_messages_conv_intent
	ON messages(conversation_id, intent_id) WHERE intent_id != '';
CREATE INDEX IF NOT EXISTS idx_messages_conv_seq_desc
	ON messages(conversation_id, seq DESC, local_order DESC);
CREATE INDEX IF NOT EXISTS idx_messages_conv_seq_asc
	ON messages(conversation_id, seq ASC, local_order ASC);
CREATE INDEX IF NOT EXISTS idx_messages_client_self
	ON messages(client_msg_id, self) WHERE client_msg_id != '';

CREATE TABLE IF NOT EXISTS message_outbox (
	local_id          TEXT PRIMARY KEY,
	conversation_id   TEXT NOT NULL,
	intent_id         TEXT NOT NULL DEFAULT '',
	sender_id         TEXT NOT NULL DEFAULT '',
	client_msg_id     TEXT NOT NULL,
	server_msg_id     TEXT NOT NULL DEFAULT '',
	content_type      INTEGER NOT NULL DEFAULT 101,
	content           TEXT NOT NULL DEFAULT '',
	payload_json      TEXT NOT NULL DEFAULT '',
	state             TEXT NOT NULL,
	attempt_count     INTEGER NOT NULL DEFAULT 0,
	max_attempts      INTEGER NOT NULL DEFAULT 5,
	next_attempt_at   INTEGER NOT NULL DEFAULT 0,
	last_error_code   INTEGER NOT NULL DEFAULT 0,
	last_error_reason TEXT NOT NULL DEFAULT '',
	created_at        INTEGER NOT NULL DEFAULT 0,
	updated_at        INTEGER NOT NULL DEFAULT 0,
	FOREIGN KEY (local_id) REFERENCES messages(local_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_outbox_state_next
	ON message_outbox(state, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_outbox_conv_client
	ON message_outbox(conversation_id, client_msg_id);

CREATE TABLE IF NOT EXISTS pending_delivery_acks (
	operation_id    TEXT PRIMARY KEY,
	conversation_id TEXT NOT NULL,
	device_id       TEXT NOT NULL DEFAULT '',
	delivered_seq   INTEGER NOT NULL,
	created_at      INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_pending_ack_conv_seq
	ON pending_delivery_acks(conversation_id, delivered_seq);

CREATE TABLE IF NOT EXISTS sync_state (
	id                  INTEGER PRIMARY KEY CHECK (id = 1),
	conversation_cursor TEXT NOT NULL DEFAULT '{}',
	updated_at          INTEGER NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO sync_state(id, conversation_cursor, updated_at) VALUES (1, '{}', 0);

CREATE TABLE IF NOT EXISTS coverage_ranges (
	conversation_id TEXT PRIMARY KEY,
	ranges_json     TEXT NOT NULL DEFAULT '[]',
	updated_at      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS mutation_cursors (
	conversation_id   TEXT PRIMARY KEY,
	after_created_at  INTEGER NOT NULL DEFAULT 0,
	after_mutation_id TEXT NOT NULL DEFAULT '',
	updated_at        INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS tombstones (
	conversation_id  TEXT NOT NULL,
	server_msg_id    TEXT NOT NULL,
	mutation_version INTEGER NOT NULL,
	revoked_by       TEXT NOT NULL DEFAULT '',
	revoked_at       INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (conversation_id, server_msg_id)
);

CREATE TABLE IF NOT EXISTS control_watermarks (
	conversation_id    TEXT PRIMARY KEY,
	read_seq           INTEGER NOT NULL DEFAULT 0,
	peer_delivered_seq INTEGER NOT NULL DEFAULT 0,
	peer_read_seq      INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS attachments (
	attachment_id   TEXT PRIMARY KEY,
	local_id        TEXT NOT NULL DEFAULT '',
	conversation_id TEXT NOT NULL DEFAULT '',
	relative_path   TEXT NOT NULL DEFAULT '',
	mime_type       TEXT NOT NULL DEFAULT '',
	size_bytes      INTEGER NOT NULL DEFAULT 0,
	width           INTEGER NOT NULL DEFAULT 0,
	height          INTEGER NOT NULL DEFAULT 0,
	checksum_sha256 TEXT NOT NULL DEFAULT '',
	upload_id       TEXT NOT NULL DEFAULT '',
	upload_state    TEXT NOT NULL DEFAULT 'staged',
	parts_json      TEXT NOT NULL DEFAULT '[]',
	media_id        TEXT NOT NULL DEFAULT '',
	ref_count       INTEGER NOT NULL DEFAULT 1,
	created_at      INTEGER NOT NULL DEFAULT 0,
	updated_at      INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_attachments_local_id ON attachments(local_id);
CREATE INDEX IF NOT EXISTS idx_attachments_upload_state ON attachments(upload_state);
`

type schemaMigration struct {
	version int
	sql     string
}

var migrations = []schemaMigration{
	{version: 1, sql: migrationV1},
}

// applyMigrations 在单事务内按版本顺序执行 schema 迁移，并拒绝高于 CurrentSchemaVersion 的数据库。
func applyMigrations(db *sql.DB, meta AccountMeta) error {
	var userVersion int
	if err := db.QueryRow(`PRAGMA user_version`).Scan(&userVersion); err != nil {
		return fmt.Errorf("read user_version: %w", err)
	}
	if userVersion > CurrentSchemaVersion {
		return fmt.Errorf("%w: db=%d supported=%d", ErrSchemaVersionTooNew, userVersion, CurrentSchemaVersion)
	}

	// 若 account_meta 已存在，在执行任何写入迁移前先校验版本与归属。
	metaExists, err := tableExists(db, "account_meta")
	if err != nil {
		return err
	}
	if metaExists {
		var existing AccountMeta
		err := db.QueryRow(`
			SELECT env, app_id, user_id, install_id, schema_version
			FROM account_meta WHERE id = 1
		`).Scan(&existing.Env, &existing.AppID, &existing.UserID, &existing.InstallID, &existing.SchemaVersion)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return fmt.Errorf("read account_meta: %w", err)
		}
		if err == nil {
			if existing.SchemaVersion > CurrentSchemaVersion {
				return fmt.Errorf("%w: meta=%d supported=%d", ErrSchemaVersionTooNew, existing.SchemaVersion, CurrentSchemaVersion)
			}
			if !existing.MatchesIdentity(meta) {
				return fmt.Errorf("%w: expected=(%s/%s/%s/%s) actual=(%s/%s/%s/%s)",
					ErrOwnershipMismatch,
					meta.Env, meta.AppID, meta.UserID, meta.InstallID,
					existing.Env, existing.AppID, existing.UserID, existing.InstallID,
				)
			}
			if existing.SchemaVersion > userVersion {
				userVersion = existing.SchemaVersion
			}
		}
	}

	now := time.Now().UnixMilli()
	tx, err := db.Begin()
	if err != nil {
		return fmt.Errorf("begin migration tx: %w", err)
	}
	defer tx.Rollback()

	for _, m := range migrations {
		if m.version <= userVersion {
			continue
		}
		if _, err := tx.Exec(m.sql); err != nil {
			return fmt.Errorf("apply migration v%d: %w", m.version, err)
		}
	}

	if _, err := tx.Exec(`
		INSERT INTO account_meta(id, env, app_id, user_id, install_id, schema_version, updated_at)
		VALUES (1, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			schema_version = excluded.schema_version,
			updated_at = excluded.updated_at
	`, meta.Env, meta.AppID, meta.UserID, meta.InstallID, CurrentSchemaVersion, now); err != nil {
		return fmt.Errorf("upsert account_meta: %w", err)
	}

	if _, err := tx.Exec(fmt.Sprintf(`PRAGMA user_version = %d`, CurrentSchemaVersion)); err != nil {
		return fmt.Errorf("set user_version: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("commit migration tx: %w", err)
	}
	return nil
}

func tableExists(db *sql.DB, name string) (bool, error) {
	var count int
	err := db.QueryRow(`SELECT COUNT(1) FROM sqlite_master WHERE type = 'table' AND name = ?`, name).Scan(&count)
	if err != nil {
		return false, err
	}
	return count > 0, nil
}

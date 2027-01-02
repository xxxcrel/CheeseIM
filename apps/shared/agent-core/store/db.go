package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/cheeseim/agent-core/acp"
	_ "modernc.org/sqlite"
)

const (
	// StateDBFileName 为默认 SQLite 状态库文件名。
	StateDBFileName = "agent_state.db"
)

// ErrNotFound 表示请求的本地记录不存在。
var ErrNotFound = errors.New("record not found")

// DefaultDataDir 返回共享运行时数据目录 ~/.cheeseim/agents。
func DefaultDataDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", fmt.Errorf("resolve home dir: %w", err)
	}
	return filepath.Join(home, ".cheeseim", "agents"), nil
}

// Store 封装 agent_state.db 的 SQLite 持久化操作。
type Store struct {
	db     *sql.DB
	dbPath string
}

// Open 在指定数据目录打开或创建 agent_state.db（目录 0700，文件 0600）。
func Open(dataDir string) (*Store, error) {
	if strings.TrimSpace(dataDir) == "" {
		var err error
		dataDir, err = DefaultDataDir()
		if err != nil {
			return nil, err
		}
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create agent data dir: %w", err)
	}
	dbPath := filepath.Join(dataDir, StateDBFileName)
	f, err := os.OpenFile(dbPath, os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, fmt.Errorf("ensure db file permissions: %w", err)
	}
	_ = f.Close()
	_ = os.Chmod(dbPath, 0o600)

	dsn := dbPath + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite db: %w", err)
	}
	db.SetMaxOpenConns(1)

	s := &Store{db: db, dbPath: dbPath}
	if err := s.migrate(context.Background()); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

// Path 返回 SQLite 文件路径。
func (s *Store) Path() string {
	return s.dbPath
}

// Close 关闭底层 SQLite 连接。
func (s *Store) Close() error {
	if s == nil || s.db == nil {
		return nil
	}
	return s.db.Close()
}

func (s *Store) migrate(ctx context.Context) error {
	const schema = `
CREATE TABLE IF NOT EXISTS agent_profiles (
	bot_user_id TEXT PRIMARY KEY,
	name TEXT NOT NULL,
	engine TEXT NOT NULL,
	command TEXT NOT NULL DEFAULT '',
	args_json TEXT NOT NULL DEFAULT '[]',
	default_mode TEXT NOT NULL DEFAULT 'ask',
	owner_user_id TEXT NOT NULL DEFAULT '',
	enabled INTEGER NOT NULL DEFAULT 1,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_threads (
	conversation_id TEXT PRIMARY KEY,
	title TEXT NOT NULL DEFAULT '',
	repo_root TEXT NOT NULL DEFAULT '',
	worktree_path TEXT NOT NULL DEFAULT '',
	branch_name TEXT NOT NULL DEFAULT '',
	base_rev TEXT NOT NULL DEFAULT '',
	active_agent_id TEXT NOT NULL DEFAULT '',
	acp_session_id TEXT NOT NULL DEFAULT '',
	permission_mode TEXT NOT NULL DEFAULT 'ask',
	use_worktree INTEGER NOT NULL DEFAULT 0,
	is_personal_thread INTEGER NOT NULL DEFAULT 1,
	owner_user_id TEXT NOT NULL DEFAULT '',
	archived INTEGER NOT NULL DEFAULT 0,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS thread_session_allowlist (
	conversation_id TEXT NOT NULL,
	tool_pattern TEXT NOT NULL,
	created_at INTEGER NOT NULL,
	PRIMARY KEY (conversation_id, tool_pattern)
);

CREATE TABLE IF NOT EXISTS turn_ledger (
	task_id TEXT PRIMARY KEY,
	conversation_id TEXT NOT NULL,
	agent_id TEXT NOT NULL DEFAULT '',
	acp_session_id TEXT NOT NULL DEFAULT '',
	sender_id TEXT NOT NULL DEFAULT '',
	is_owner INTEGER NOT NULL DEFAULT 0,
	status TEXT NOT NULL,
	prompt TEXT NOT NULL DEFAULT '',
	response_text TEXT NOT NULL DEFAULT '',
	base_rev TEXT NOT NULL DEFAULT '',
	end_rev TEXT NOT NULL DEFAULT '',
	diff_summary TEXT NOT NULL DEFAULT '',
	pending_nonce TEXT NOT NULL DEFAULT '',
	error_message TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	completed_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_turn_ledger_conv ON turn_ledger(conversation_id, created_at DESC);
`
	if _, err := s.db.ExecContext(ctx, schema); err != nil {
		return fmt.Errorf("migrate agent_state schema: %w", err)
	}
	return nil
}

// UpsertProfile 新增或更新托管 Agent 配置。
func (s *Store) UpsertProfile(ctx context.Context, p AgentProfile) (AgentProfile, error) {
	if strings.TrimSpace(p.BotUserID) == "" {
		return AgentProfile{}, errors.New("botUserId is required")
	}
	if !p.DefaultMode.Valid() {
		p.DefaultMode = PermissionAsk
	}
	now := time.Now().UnixMilli()
	if p.CreatedAt == 0 {
		p.CreatedAt = now
	}
	p.UpdatedAt = now
	argsJSON, _ := json.Marshal(p.Args)
	if p.Args == nil {
		argsJSON = []byte("[]")
	}

	_, err := s.db.ExecContext(ctx, `
INSERT INTO agent_profiles (
	bot_user_id, name, engine, command, args_json, default_mode, owner_user_id, enabled, created_at, updated_at
) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(bot_user_id) DO UPDATE SET
	name = excluded.name,
	engine = excluded.engine,
	command = excluded.command,
	args_json = excluded.args_json,
	default_mode = excluded.default_mode,
	owner_user_id = excluded.owner_user_id,
	enabled = excluded.enabled,
	updated_at = excluded.updated_at
`, p.BotUserID, p.Name, string(p.Engine), p.Command, string(argsJSON), string(p.DefaultMode), p.OwnerUserID, boolToInt(p.Enabled), p.CreatedAt, p.UpdatedAt)
	if err != nil {
		return AgentProfile{}, fmt.Errorf("upsert profile: %w", err)
	}
	return s.GetProfile(ctx, p.BotUserID)
}

// GetProfile 按 botUserId 查询配置。
func (s *Store) GetProfile(ctx context.Context, botUserID string) (AgentProfile, error) {
	row := s.db.QueryRowContext(ctx, `
SELECT bot_user_id, name, engine, command, args_json, default_mode, owner_user_id, enabled, created_at, updated_at
FROM agent_profiles WHERE bot_user_id = ?
`, botUserID)
	return scanProfile(row)
}

// ListProfiles 返回全部托管 Agent 配置。
func (s *Store) ListProfiles(ctx context.Context) ([]AgentProfile, error) {
	rows, err := s.db.QueryContext(ctx, `
SELECT bot_user_id, name, engine, command, args_json, default_mode, owner_user_id, enabled, created_at, updated_at
FROM agent_profiles ORDER BY created_at ASC
`)
	if err != nil {
		return nil, fmt.Errorf("list profiles: %w", err)
	}
	defer rows.Close()
	out := make([]AgentProfile, 0)
	for rows.Next() {
		p, err := scanProfile(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// DeleteProfile 删除指定托管 Agent 配置。
func (s *Store) DeleteProfile(ctx context.Context, botUserID string) error {
	_, err := s.db.ExecContext(ctx, `DELETE FROM agent_profiles WHERE bot_user_id = ?`, botUserID)
	if err != nil {
		return fmt.Errorf("delete profile: %w", err)
	}
	return nil
}

// UpsertThread 新增或更新 Agent Thread 元数据。
func (s *Store) UpsertThread(ctx context.Context, t AgentThread) (AgentThread, error) {
	if strings.TrimSpace(t.ConversationID) == "" {
		return AgentThread{}, errors.New("conversationId is required")
	}
	if !t.PermissionMode.Valid() {
		t.PermissionMode = PermissionAsk
	}
	now := time.Now().UnixMilli()
	if t.CreatedAt == 0 {
		t.CreatedAt = now
	}
	t.UpdatedAt = now

	_, err := s.db.ExecContext(ctx, `
INSERT INTO agent_threads (
	conversation_id, title, repo_root, worktree_path, branch_name, base_rev,
	active_agent_id, acp_session_id, permission_mode, use_worktree,
	is_personal_thread, owner_user_id, archived, created_at, updated_at
) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(conversation_id) DO UPDATE SET
	title = excluded.title,
	repo_root = excluded.repo_root,
	worktree_path = excluded.worktree_path,
	branch_name = excluded.branch_name,
	base_rev = excluded.base_rev,
	active_agent_id = excluded.active_agent_id,
	acp_session_id = excluded.acp_session_id,
	permission_mode = excluded.permission_mode,
	use_worktree = excluded.use_worktree,
	is_personal_thread = excluded.is_personal_thread,
	owner_user_id = excluded.owner_user_id,
	archived = excluded.archived,
	updated_at = excluded.updated_at
`, t.ConversationID, t.Title, t.RepoRoot, t.WorktreePath, t.BranchName, t.BaseRev,
		t.ActiveAgentID, t.ACPSessionID, string(t.PermissionMode), boolToInt(t.UseWorktree),
		boolToInt(t.IsPersonalThread), t.OwnerUserID, boolToInt(t.Archived), t.CreatedAt, t.UpdatedAt)
	if err != nil {
		return AgentThread{}, fmt.Errorf("upsert thread: %w", err)
	}
	return s.GetThread(ctx, t.ConversationID)
}

// GetThread 按 conversationId 查询 Thread。
func (s *Store) GetThread(ctx context.Context, conversationID string) (AgentThread, error) {
	row := s.db.QueryRowContext(ctx, `
SELECT conversation_id, title, repo_root, worktree_path, branch_name, base_rev,
       active_agent_id, acp_session_id, permission_mode, use_worktree,
       is_personal_thread, owner_user_id, archived, created_at, updated_at
FROM agent_threads WHERE conversation_id = ?
`, conversationID)
	return scanThread(row)
}

// ListThreads 返回全部未归档（或包含已归档）的 Agent Thread。
func (s *Store) ListThreads(ctx context.Context, includeArchived bool) ([]AgentThread, error) {
	query := `
SELECT conversation_id, title, repo_root, worktree_path, branch_name, base_rev,
       active_agent_id, acp_session_id, permission_mode, use_worktree,
       is_personal_thread, owner_user_id, archived, created_at, updated_at
FROM agent_threads`
	if !includeArchived {
		query += ` WHERE archived = 0`
	}
	query += ` ORDER BY updated_at DESC`

	rows, err := s.db.QueryContext(ctx, query)
	if err != nil {
		return nil, fmt.Errorf("list threads: %w", err)
	}
	defer rows.Close()
	out := make([]AgentThread, 0)
	for rows.Next() {
		t, err := scanThread(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, t)
	}
	return out, rows.Err()
}

// ResetThreadSession 清空指定 Thread 的 ACP sessionId 与会话级审批白名单。
func (s *Store) ResetThreadSession(ctx context.Context, conversationID string) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	res, err := tx.ExecContext(ctx, `
UPDATE agent_threads SET acp_session_id = '', updated_at = ? WHERE conversation_id = ?
`, time.Now().UnixMilli(), conversationID)
	if err != nil {
		return fmt.Errorf("clear acp_session_id: %w", err)
	}
	if affected, _ := res.RowsAffected(); affected == 0 {
		return ErrNotFound
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM thread_session_allowlist WHERE conversation_id = ?`, conversationID); err != nil {
		return fmt.Errorf("clear thread_session_allowlist: %w", err)
	}
	return tx.Commit()
}

// AllowToolForSession 将工具模式加入当前 Thread 的会话白名单。
func (s *Store) AllowToolForSession(ctx context.Context, conversationID, toolPattern string) error {
	if strings.TrimSpace(conversationID) == "" || strings.TrimSpace(toolPattern) == "" {
		return nil
	}
	_, err := s.db.ExecContext(ctx, `
INSERT OR REPLACE INTO thread_session_allowlist (conversation_id, tool_pattern, created_at)
VALUES (?, ?, ?)
`, conversationID, strings.ToLower(strings.TrimSpace(toolPattern)), time.Now().UnixMilli())
	return err
}

// IsToolAllowedForSession 检查工具模式是否命中当前 Thread 的会话白名单。
func (s *Store) IsToolAllowedForSession(ctx context.Context, conversationID, toolPattern string) (bool, error) {
	var count int
	err := s.db.QueryRowContext(ctx, `
SELECT COUNT(1) FROM thread_session_allowlist WHERE conversation_id = ? AND tool_pattern = ?
`, conversationID, strings.ToLower(strings.TrimSpace(toolPattern))).Scan(&count)
	if err != nil {
		return false, err
	}
	return count > 0, nil
}

// ListSessionAllowlist 返回指定 Thread 的全部会话白名单项。
func (s *Store) ListSessionAllowlist(ctx context.Context, conversationID string) ([]string, error) {
	rows, err := s.db.QueryContext(ctx, `
SELECT tool_pattern FROM thread_session_allowlist WHERE conversation_id = ? ORDER BY tool_pattern ASC
`, conversationID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]string, 0)
	for rows.Next() {
		var p string
		if err := rows.Scan(&p); err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// UpsertTurnLedger 新增或更新轮次账本记录。
func (s *Store) UpsertTurnLedger(ctx context.Context, l TurnLedger) error {
	now := time.Now().UnixMilli()
	if l.CreatedAt == 0 {
		l.CreatedAt = now
	}
	l.UpdatedAt = now
	_, err := s.db.ExecContext(ctx, `
INSERT INTO turn_ledger (
	task_id, conversation_id, agent_id, acp_session_id, sender_id, is_owner,
	status, prompt, response_text, base_rev, end_rev, diff_summary,
	pending_nonce, error_message, created_at, updated_at, completed_at
) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(task_id) DO UPDATE SET
	acp_session_id = excluded.acp_session_id,
	status = excluded.status,
	response_text = excluded.response_text,
	end_rev = excluded.end_rev,
	diff_summary = excluded.diff_summary,
	pending_nonce = excluded.pending_nonce,
	error_message = excluded.error_message,
	updated_at = excluded.updated_at,
	completed_at = excluded.completed_at
`, l.TaskID, l.ConversationID, l.AgentID, l.ACPSessionID, l.SenderID, boolToInt(l.IsOwner),
		l.Status, l.Prompt, l.ResponseText, l.BaseRev, l.EndRev, l.DiffSummary,
		l.PendingNonce, l.ErrorMessage, l.CreatedAt, l.UpdatedAt, l.CompletedAt)
	return err
}

// GetTurnLedger 按 taskId 查询轮次记录。
func (s *Store) GetTurnLedger(ctx context.Context, taskID string) (TurnLedger, error) {
	row := s.db.QueryRowContext(ctx, `
SELECT task_id, conversation_id, agent_id, acp_session_id, sender_id, is_owner,
       status, prompt, response_text, base_rev, end_rev, diff_summary,
       pending_nonce, error_message, created_at, updated_at, completed_at
FROM turn_ledger WHERE task_id = ?
`, taskID)
	var l TurnLedger
	var isOwner int
	err := row.Scan(
		&l.TaskID, &l.ConversationID, &l.AgentID, &l.ACPSessionID, &l.SenderID, &isOwner,
		&l.Status, &l.Prompt, &l.ResponseText, &l.BaseRev, &l.EndRev, &l.DiffSummary,
		&l.PendingNonce, &l.ErrorMessage, &l.CreatedAt, &l.UpdatedAt, &l.CompletedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return TurnLedger{}, ErrNotFound
	}
	if err != nil {
		return TurnLedger{}, err
	}
	l.IsOwner = isOwner != 0
	return l, nil
}

type rowScanner interface {
	Scan(dest ...any) error
}

func scanProfile(r rowScanner) (AgentProfile, error) {
	var p AgentProfile
	var engine, argsJSON, mode string
	var enabled int
	err := r.Scan(&p.BotUserID, &p.Name, &engine, &p.Command, &argsJSON, &mode, &p.OwnerUserID, &enabled, &p.CreatedAt, &p.UpdatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return AgentProfile{}, ErrNotFound
	}
	if err != nil {
		return AgentProfile{}, err
	}
	p.Engine = acp.EngineKind(engine)
	p.DefaultMode = PermissionMode(mode)
	p.Enabled = enabled != 0
	if argsJSON != "" {
		_ = json.Unmarshal([]byte(argsJSON), &p.Args)
	}
	return p, nil
}

func scanThread(r rowScanner) (AgentThread, error) {
	var t AgentThread
	var mode string
	var useWorktree, isPersonal, archived int
	err := r.Scan(
		&t.ConversationID, &t.Title, &t.RepoRoot, &t.WorktreePath, &t.BranchName, &t.BaseRev,
		&t.ActiveAgentID, &t.ACPSessionID, &mode, &useWorktree,
		&isPersonal, &t.OwnerUserID, &archived, &t.CreatedAt, &t.UpdatedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return AgentThread{}, ErrNotFound
	}
	if err != nil {
		return AgentThread{}, err
	}
	t.PermissionMode = PermissionMode(mode)
	t.UseWorktree = useWorktree != 0
	t.IsPersonalThread = isPersonal != 0
	t.Archived = archived != 0
	return t, nil
}

func boolToInt(v bool) int {
	if v {
		return 1
	}
	return 0
}

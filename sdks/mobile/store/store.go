package store

import (
	"crypto/rand"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	_ "modernc.org/sqlite"
)

var (
	_ engine.Store               = (*MobileSQLiteStore)(nil)
	_ engine.CoverageStore       = (*MobileSQLiteStore)(nil)
	_ engine.SendRejectionStore  = (*MobileSQLiteStore)(nil)
	_ engine.MutationCursorStore = (*MobileSQLiteStore)(nil)
	_ engine.OutboxStore         = (*MobileSQLiteStore)(nil)
)

// MobileSQLiteStore 是移动端单账号隔离 SQLite 存储实现。
// 采用单连接串行短写事务与 WAL 模式，网络 I/O 禁止进入事务内。
type MobileSQLiteStore struct {
	mu      sync.Mutex
	db      *sql.DB
	path    string
	meta    AccountMeta
	closed  bool
	nextSeq int64
}

// OpenForAccount 按 (env, appID, userID, installID) 隔离目录打开账号库。
func OpenForAccount(baseDir string, meta AccountMeta) (*MobileSQLiteStore, error) {
	if err := validateAccountMeta(meta); err != nil {
		return nil, err
	}
	key := fmt.Sprintf("%s|%s|%s|%s", meta.Env, meta.AppID, meta.UserID, meta.InstallID)
	encoded := base64.RawURLEncoding.EncodeToString([]byte(key))
	dir := filepath.Join(baseDir, "accounts", encoded)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("create account store dir: %w", err)
	}
	return Open(filepath.Join(dir, "im.db"), meta)
}

// Open 打开指定路径的 SQLite 数据库，强制校验归属并执行版本化迁移。
func Open(dbPath string, meta AccountMeta) (*MobileSQLiteStore, error) {
	if err := validateAccountMeta(meta); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o700); err != nil {
		return nil, fmt.Errorf("create db dir: %w", err)
	}
	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)

	if _, err := db.Exec(pragmaStatements); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("configure sqlite pragmas: %w", err)
	}
	if err := applyMigrations(db, meta); err != nil {
		_ = db.Close()
		return nil, err
	}
	meta.SchemaVersion = CurrentSchemaVersion
	return &MobileSQLiteStore{
		db:   db,
		path: dbPath,
		meta: meta,
	}, nil
}

// Meta 返回当前打开数据库的归属与版本元数据副本。
func (s *MobileSQLiteStore) Meta() AccountMeta {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.meta
}

// Path 返回数据库文件路径。
func (s *MobileSQLiteStore) Path() string {
	return s.path
}

// Close 幂等关闭底层数据库连接。
func (s *MobileSQLiteStore) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed || s.db == nil {
		s.closed = true
		s.db = nil
		return nil
	}
	s.closed = true
	err := s.db.Close()
	s.db = nil
	return err
}

func (s *MobileSQLiteStore) requireOpenLocked() error {
	if s.closed || s.db == nil {
		return ErrStoreClosed
	}
	return nil
}

func validateAccountMeta(meta AccountMeta) error {
	if strings.TrimSpace(meta.Env) == "" ||
		strings.TrimSpace(meta.AppID) == "" ||
		strings.TrimSpace(meta.UserID) == "" ||
		strings.TrimSpace(meta.InstallID) == "" {
		return fmt.Errorf("%w: env, appId, userId and installId are required", engine.ErrInvalidArgument)
	}
	return nil
}

// GenerateClientMsgID 生成满足协议 16 字节上限的安全随机 ASCII client_msg_id。
func GenerateClientMsgID() (string, error) {
	var raw [8]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", fmt.Errorf("generate client msg id: %w", err)
	}
	return hex.EncodeToString(raw[:]), nil
}

func generateLocalID() string {
	var raw [12]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return fmt.Sprintf("loc-%d", os.Getpid())
	}
	return "loc_" + hex.EncodeToString(raw[:])
}

func boolToInt(v bool) int {
	if v {
		return 1
	}
	return 0
}

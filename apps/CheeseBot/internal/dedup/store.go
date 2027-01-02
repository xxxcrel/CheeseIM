package dedup

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

// PipelineState 记录单条流水线已观测到的最新可靠版本与状态。
type PipelineState struct {
	Version   int64  `json:"version"`
	Status    string `json:"status"`
	UpdatedAt int64  `json:"updated_at"`
}

type persistedState struct {
	SentIDs   map[string]int64         `json:"sent_ids"`
	Pipelines map[string]PipelineState `json:"pipelines"`
}

// Store 为线程安全的本地去重与流水线状态存储。path 为空时仅保留内存态。
type Store struct {
	mu    sync.Mutex
	path  string
	state persistedState
}

// Open 创建或加载去重状态文件；path 为空字符串时使用纯内存模式。
func Open(path string) (*Store, error) {
	s := &Store{
		path: path,
		state: persistedState{
			SentIDs:   make(map[string]int64),
			Pipelines: make(map[string]PipelineState),
		},
	}
	if path == "" {
		return s, nil
	}
	data, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return s, nil
		}
		return nil, fmt.Errorf("dedup: read %s: %w", path, err)
	}
	if len(data) == 0 {
		return s, nil
	}
	if err := json.Unmarshal(data, &s.state); err != nil {
		return nil, fmt.Errorf("dedup: parse %s: %w", path, err)
	}
	if s.state.SentIDs == nil {
		s.state.SentIDs = make(map[string]int64)
	}
	if s.state.Pipelines == nil {
		s.state.Pipelines = make(map[string]PipelineState)
	}
	return s, nil
}

// PrepareEvent 根据当前流水线状态计算规范化状态（failed -> succeeded 自动映射为 recovered）并判断是否重复投递。
func (s *Store) PrepareEvent(ev protocol.CIEvent) (out protocol.CIEvent, clientMsgID string, shouldSend bool) {
	s.mu.Lock()
	defer s.mu.Unlock()

	out = ev
	if out.Version > 0 && out.Status == protocol.StatusSucceeded {
		key := pipelineKey(out.Project, out.Pipeline)
		if cur, ok := s.state.Pipelines[key]; ok && cur.Status == protocol.StatusFailed && out.Version >= cur.Version {
			out.Status = protocol.StatusRecovered
		}
	}
	clientMsgID = protocol.DeterministicClientMsgID(out)
	if _, exists := s.state.SentIDs[clientMsgID]; exists {
		return out, clientMsgID, false
	}
	return out, clientMsgID, true
}

// MarkSent 记录已发送的 clientMsgId，并按单调递增 version 更新流水线最新状态；乱序旧版本不会回退最新状态。
func (s *Store) MarkSent(ev protocol.CIEvent, clientMsgID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := time.Now().UnixMilli()
	s.state.SentIDs[clientMsgID] = now

	if ev.Version > 0 {
		key := pipelineKey(ev.Project, ev.Pipeline)
		cur, exists := s.state.Pipelines[key]
		if !exists || ev.Version > cur.Version || (ev.Version == cur.Version && ev.Status == protocol.StatusRecovered && cur.Status == protocol.StatusSucceeded) {
			s.state.Pipelines[key] = PipelineState{
				Version:   ev.Version,
				Status:    ev.Status,
				UpdatedAt: now,
			}
		}
	}
	if s.path == "" {
		return nil
	}
	return s.persistLocked()
}

// LatestState 查询指定流水线当前记录的最新版本与状态。
func (s *Store) LatestState(project, pipeline string) (PipelineState, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st, ok := s.state.Pipelines[pipelineKey(project, pipeline)]
	return st, ok
}

func (s *Store) persistLocked() error {
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fmt.Errorf("dedup: mkdir %s: %w", dir, err)
	}
	data, err := json.MarshalIndent(s.state, "", "  ")
	if err != nil {
		return fmt.Errorf("dedup: marshal state: %w", err)
	}
	tmp, err := os.CreateTemp(dir, ".cheesebot-state-*.tmp")
	if err != nil {
		return fmt.Errorf("dedup: create temp file: %w", err)
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("dedup: write temp file: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("dedup: sync temp file: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("dedup: close temp file: %w", err)
	}
	if err := os.Rename(tmpPath, s.path); err != nil {
		return fmt.Errorf("dedup: rename temp file: %w", err)
	}
	cleanup = false
	return nil
}

func pipelineKey(project, pipeline string) string {
	return project + "|" + pipeline
}

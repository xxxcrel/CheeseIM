package agent

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

// TaskRecord 描述持久化在 TaskLedger 中的单条 Agent 任务状态。
type TaskRecord struct {
	TaskID            string `json:"task_id"`
	CorrelationID     string `json:"correlation_id,omitempty"`
	ServerMsgID       string `json:"server_msg_id"`
	ConversationID    string `json:"conversation_id"`
	SenderID          string `json:"sender_id"`
	Prompt            string `json:"prompt"`
	QuotedText        string `json:"quoted_text,omitempty"`
	Mode              string `json:"mode"`
	Stage             string `json:"stage"`
	Status            string `json:"status"`
	StateVersion      int64  `json:"state_version"`
	ApprovalNonce     string `json:"approval_nonce,omitempty"`
	ApprovalExpiresAt int64  `json:"approval_expires_at,omitempty"`
	ApprovedBy        string `json:"approved_by,omitempty"`
	ResultSummary     string `json:"result_summary,omitempty"`
	Error             string `json:"error,omitempty"`
	PendingCardID     string `json:"pending_card_id,omitempty"`
	PendingCardText   string `json:"pending_card_text,omitempty"`
	CreatedAt         int64  `json:"created_at"`
	UpdatedAt         int64  `json:"updated_at"`
}

type ledgerState struct {
	Tasks        map[string]*TaskRecord `json:"tasks"`
	MsgToTask    map[string]string      `json:"msg_to_task"`
	PausedGroups map[string]bool        `json:"paused_groups"`
	GroupHits    map[string][]int64     `json:"group_hits"`
}

// TaskLedger 为线程安全的原子持久化任务账本；path 为空时退化为纯内存模式。
type TaskLedger struct {
	mu    sync.Mutex
	path  string
	state ledgerState
}

// OpenTaskLedger 打开或初始化本地 TaskLedger。
func OpenTaskLedger(path string) (*TaskLedger, error) {
	l := &TaskLedger{
		path: strings.TrimSpace(path),
		state: ledgerState{
			Tasks:        make(map[string]*TaskRecord),
			MsgToTask:    make(map[string]string),
			PausedGroups: make(map[string]bool),
			GroupHits:    make(map[string][]int64),
		},
	}
	if l.path == "" {
		return l, nil
	}
	data, err := os.ReadFile(l.path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return l, nil
		}
		return nil, fmt.Errorf("agent ledger: read %s: %w", l.path, err)
	}
	if len(data) == 0 {
		return l, nil
	}
	if err := json.Unmarshal(data, &l.state); err != nil {
		return nil, fmt.Errorf("agent ledger: parse %s: %w", l.path, err)
	}
	if l.state.Tasks == nil {
		l.state.Tasks = make(map[string]*TaskRecord)
	}
	if l.state.MsgToTask == nil {
		l.state.MsgToTask = make(map[string]string)
	}
	if l.state.PausedGroups == nil {
		l.state.PausedGroups = make(map[string]bool)
	}
	if l.state.GroupHits == nil {
		l.state.GroupHits = make(map[string][]int64)
	}
	return l, nil
}

// IsPaused 判断指定会话是否已被 Owner 暂停共享。
func (l *TaskLedger) IsPaused(convID string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.state.PausedGroups[strings.TrimSpace(convID)]
}

// SetPaused 设置指定会话的暂停状态并原子落盘。
func (l *TaskLedger) SetPaused(convID string, paused bool) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	key := strings.TrimSpace(convID)
	if paused {
		l.state.PausedGroups[key] = true
	} else {
		delete(l.state.PausedGroups, key)
	}
	return l.persistLocked()
}

// AllowGroupQuota 校验并记录指定会话在 1 小时滑动窗口内的调用配额（maxPerHour <= 0 表示不限制）。
func (l *TaskLedger) AllowGroupQuota(convID string, maxPerHour int, now time.Time) (bool, int) {
	if maxPerHour <= 0 {
		return true, 0
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	key := strings.TrimSpace(convID)
	cutoff := now.Add(-time.Hour).UnixMilli()
	prev := l.state.GroupHits[key]
	kept := prev[:0]
	for _, ts := range prev {
		if ts >= cutoff {
			kept = append(kept, ts)
		}
	}
	if len(kept) >= maxPerHour {
		l.state.GroupHits[key] = kept
		return false, len(kept)
	}
	kept = append(kept, now.UnixMilli())
	l.state.GroupHits[key] = kept
	_ = l.persistLocked()
	return true, len(kept)
}

// CreateOrGet 按 serverMsgId 幂等创建任务记录；若已存在则返回 created=false，防止重放重复执行。
func (l *TaskLedger) CreateOrGet(serverMsgID, convID, senderID, prompt, quotedText, mode string) (TaskRecord, bool, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	msgID := strings.TrimSpace(serverMsgID)
	if existingID, ok := l.state.MsgToTask[msgID]; ok {
		if rec, exists := l.state.Tasks[existingID]; exists {
			return *rec, false, nil
		}
	}
	now := time.Now().UnixMilli()
	taskID := "t_" + randomHex(6)
	rec := &TaskRecord{
		TaskID:         taskID,
		CorrelationID:  taskID,
		ServerMsgID:    msgID,
		ConversationID: strings.TrimSpace(convID),
		SenderID:       strings.TrimSpace(senderID),
		Prompt:         prompt,
		QuotedText:     quotedText,
		Mode:           mode,
		Stage:          "init",
		Status:         protocol.AgentTaskStatusRunning,
		StateVersion:   1,
		CreatedAt:      now,
		UpdatedAt:      now,
	}
	l.state.Tasks[taskID] = rec
	l.state.MsgToTask[msgID] = taskID
	if err := l.persistLocked(); err != nil {
		return TaskRecord{}, false, err
	}
	return *rec, true, nil
}

// Get 按 taskId 查询任务快照。
func (l *TaskLedger) Get(taskID string) (TaskRecord, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return TaskRecord{}, false
	}
	return *rec, true
}

// AdvanceStage 推进任务阶段并递增 StateVersion。
func (l *TaskLedger) AdvanceStage(taskID, stage, status, summary, errMsg string) (TaskRecord, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return TaskRecord{}, fmt.Errorf("agent ledger: task %q not found", taskID)
	}
	rec.Stage = stage
	rec.Status = status
	rec.StateVersion++
	rec.ResultSummary = summary
	rec.Error = errMsg
	rec.UpdatedAt = time.Now().UnixMilli()
	if err := l.persistLocked(); err != nil {
		return TaskRecord{}, err
	}
	return *rec, nil
}

// RequestApproval 将任务置为 WAITING_APPROVAL 并签发一次性 128-bit approvalNonce。
func (l *TaskLedger) RequestApproval(taskID, stage, summary string, ttl time.Duration) (TaskRecord, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return TaskRecord{}, fmt.Errorf("agent ledger: task %q not found", taskID)
	}
	if ttl <= 0 {
		ttl = 10 * time.Minute
	}
	now := time.Now()
	rec.Stage = stage
	rec.Status = protocol.AgentTaskStatusWaitingApproval
	rec.StateVersion++
	rec.ApprovalNonce = "n_" + randomHex(8)
	rec.ApprovalExpiresAt = now.Add(ttl).UnixMilli()
	rec.ResultSummary = summary
	rec.UpdatedAt = now.UnixMilli()
	if err := l.persistLocked(); err != nil {
		return TaskRecord{}, err
	}
	return *rec, nil
}

// ConsumeApproval 严格核验审批人、一次性 nonce 与 TTL；通过后清空 nonce 防止重放。
func (l *TaskLedger) ConsumeApproval(taskID, nonce, approverID, ownerUserID string, approve bool, now time.Time) (TaskRecord, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return TaskRecord{}, fmt.Errorf("任务 %s 不存在", taskID)
	}
	if ownerUserID != "" && strings.TrimSpace(approverID) != strings.TrimSpace(ownerUserID) {
		return TaskRecord{}, errors.New("仅 Agent 拥有者可执行审批")
	}
	if rec.Status != protocol.AgentTaskStatusWaitingApproval {
		return TaskRecord{}, fmt.Errorf("任务 %s 当前不处于待审批状态 (%s)", taskID, rec.Status)
	}
	if rec.ApprovalNonce == "" || rec.ApprovalNonce != strings.TrimSpace(nonce) {
		return TaskRecord{}, errors.New("审批令牌无效或已使用")
	}
	if rec.ApprovalExpiresAt > 0 && now.UnixMilli() > rec.ApprovalExpiresAt {
		rec.ApprovalNonce = ""
		rec.Status = protocol.AgentTaskStatusCancelled
		rec.StateVersion++
		rec.Error = "审批已超时"
		rec.UpdatedAt = now.UnixMilli()
		_ = l.persistLocked()
		return TaskRecord{}, errors.New("审批已超时，任务已取消")
	}
	rec.ApprovalNonce = ""
	rec.ApprovedBy = strings.TrimSpace(approverID)
	rec.StateVersion++
	rec.UpdatedAt = now.UnixMilli()
	if approve {
		rec.Status = protocol.AgentTaskStatusRunning
		rec.Stage = "approved"
	} else {
		rec.Status = protocol.AgentTaskStatusCancelled
		rec.Stage = "rejected"
		rec.Error = "审批已拒绝"
	}
	if err := l.persistLocked(); err != nil {
		return TaskRecord{}, err
	}
	return *rec, nil
}

// SavePendingCard 在发送卡片前先持久化待发报文，保障崩溃后可按原 clientMsgId 补发。
func (l *TaskLedger) SavePendingCard(taskID, clientMsgID, cardText string) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return fmt.Errorf("agent ledger: task %q not found", taskID)
	}
	rec.PendingCardID = clientMsgID
	rec.PendingCardText = cardText
	rec.UpdatedAt = time.Now().UnixMilli()
	return l.persistLocked()
}

// MarkCardSent 清除已成功发送的待补发卡片记录。
func (l *TaskLedger) MarkCardSent(taskID, clientMsgID string) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.state.Tasks[strings.TrimSpace(taskID)]
	if !ok {
		return nil
	}
	if rec.PendingCardID == clientMsgID {
		rec.PendingCardID = ""
		rec.PendingCardText = ""
		rec.UpdatedAt = time.Now().UnixMilli()
		return l.persistLocked()
	}
	return nil
}

// RecoverOnStartup 在进程重启后：
// 1. 将重启前未结束的 RUNNING 任务收敛为 FAILED (runner_restarted)，不静默重跑；
// 2. 返回需要补发卡片的任务列表（崩溃于发送前的终态或中断态）。
func (l *TaskLedger) RecoverOnStartup() ([]TaskRecord, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	var toResend []TaskRecord
	changed := false
	now := time.Now().UnixMilli()
	for _, rec := range l.state.Tasks {
		if rec.Status == protocol.AgentTaskStatusRunning {
			rec.Status = protocol.AgentTaskStatusFailed
			rec.Stage = "interrupted"
			rec.StateVersion++
			rec.Error = "runner_restarted"
			rec.UpdatedAt = now
			changed = true
			toResend = append(toResend, *rec)
			continue
		}
		if rec.PendingCardID != "" && rec.PendingCardText != "" {
			toResend = append(toResend, *rec)
		}
	}
	if changed {
		if err := l.persistLocked(); err != nil {
			return nil, err
		}
	}
	return toResend, nil
}

func (l *TaskLedger) persistLocked() error {
	if l.path == "" {
		return nil
	}
	dir := filepath.Dir(l.path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("agent ledger: mkdir %s: %w", dir, err)
	}
	data, err := json.MarshalIndent(l.state, "", "  ")
	if err != nil {
		return fmt.Errorf("agent ledger: marshal: %w", err)
	}
	tmp, err := os.CreateTemp(dir, ".cheeseagent-ledger-*.tmp")
	if err != nil {
		return fmt.Errorf("agent ledger: create temp: %w", err)
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, l.path); err != nil {
		return err
	}
	cleanup = false
	return nil
}

func randomHex(nBytes int) string {
	buf := make([]byte, nBytes)
	if _, err := rand.Read(buf); err != nil {
		return fmt.Sprintf("%x", time.Now().UnixNano())
	}
	return hex.EncodeToString(buf)
}

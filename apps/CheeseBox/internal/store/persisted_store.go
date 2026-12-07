package store

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"

	"github.com/cheeseim/cheesebox/internal/domain"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// 本地存储路径与当前 schema 版本。
const (
	storeFileName             = "cheesebox_store.json"
	CurrentStoreSchemaVersion = 2
)

// PersistedStore 持久化存储，提供原子写入、控制态快照落盘、覆盖区间持久化与旧版 schema 迁移。
type PersistedStore struct {
	mu                  sync.RWMutex
	dir                 string
	schemaVersion       int
	messages            map[string][]MessageRecord
	conversations       map[string]ConversationRecord
	cursor              sdktypes.ConversationSyncCursor
	controlCursor       int64
	pendingDeliveryAcks map[string]PendingDeliveryAck
	deliveredSeqByConv  map[string]int64
	readSeqByConv       map[string]int64
	revokesByServerID   map[string]domain.RevokeInfo
	coveredRangesByConv map[string][]imsync.SeqInterval
}

// PendingDeliveryAck 是消息已落盘、但尚未收到服务端确认的设备送达高水位。
type PendingDeliveryAck struct {
	OperationID    string `json:"operation_id"`
	ConversationID string `json:"conversation_id"`
	DeliveredSeq   int64  `json:"delivered_seq"`
}

// MessageRecord 消息记录
type MessageRecord struct {
	ID              string `json:"id"`
	ConversationID  string `json:"conversation_id"`
	Sequence        int64  `json:"seq"`
	ClientMsgID     string `json:"client_msg_id"`
	ServerMsgID     string `json:"server_msg_id"`
	SenderID        string `json:"sender_id"`
	SenderLabel     string `json:"sender_label"`
	Content         string `json:"content"`
	Self            bool   `json:"self"`
	SendTime        int64  `json:"send_time"`
	CreateTime      int64  `json:"create_time"`
	DeliveryState   string `json:"delivery_state,omitempty"`
	Revoked         bool   `json:"revoked,omitempty"`
	RevokedBy       string `json:"revoked_by,omitempty"`
	RevokedAt       int64  `json:"revoked_at,omitempty"`
	MutationVersion int64  `json:"mutation_version,omitempty"`
}

// ConversationRecord 会话记录
type ConversationRecord struct {
	ConversationID     string `json:"conversation_id"`
	Title              string `json:"title"`
	Subtitle           string `json:"subtitle,omitempty"`
	Kind               int    `json:"kind,omitempty"`
	LastMessagePreview string `json:"last_message_preview"`
	LastMessageTime    int64  `json:"last_message_time"`
	UnreadCount        int    `json:"unread_count"`
	SyncedMaxSeq       int64  `json:"synced_max_seq,omitempty"`
	ServerMaxSeq       int64  `json:"server_max_seq,omitempty"`
	Pinned             bool   `json:"pinned,omitempty"`
	NotNotify          bool   `json:"not_notify,omitempty"`
	ReceiveOpt         int    `json:"receive_opt,omitempty"`
}

// NewPersistedStore 创建持久化存储；仅文件不存在时初始化为空，损坏或读取失败显式返回错误。
func NewPersistedStore(dir string) (*PersistedStore, error) {
	if dir == "" {
		defaultDir, err := defaultStoreDir()
		if err != nil {
			return nil, err
		}
		dir = defaultDir
	}
	if err := os.MkdirAll(dir, 0755); err != nil {
		return nil, fmt.Errorf("create store dir failed: %w", err)
	}
	store := &PersistedStore{
		dir:                 dir,
		schemaVersion:       CurrentStoreSchemaVersion,
		messages:            make(map[string][]MessageRecord),
		conversations:       make(map[string]ConversationRecord),
		pendingDeliveryAcks: make(map[string]PendingDeliveryAck),
		deliveredSeqByConv:  make(map[string]int64),
		readSeqByConv:       make(map[string]int64),
		revokesByServerID:   make(map[string]domain.RevokeInfo),
		coveredRangesByConv: make(map[string][]imsync.SeqInterval),
	}
	if err := store.load(); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("load persisted store failed: %w", err)
	}
	return store, nil
}

// NewPersistedStoreForUser 创建用户维度持久化存储，避免多个账号共用同一个本地文件。
func NewPersistedStoreForUser(baseDir, userID string) (*PersistedStore, error) {
	if userID == "" {
		return nil, fmt.Errorf("userID required")
	}
	if baseDir == "" {
		defaultDir, err := defaultStoreDir()
		if err != nil {
			return nil, err
		}
		baseDir = defaultDir
	}
	encodedUserID := base64.RawURLEncoding.EncodeToString([]byte(userID))
	return NewPersistedStore(filepath.Join(baseDir, "users", encodedUserID))
}

func defaultStoreDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", fmt.Errorf("get home dir failed: %w", err)
	}
	return filepath.Join(home, ".cheesebox"), nil
}

func (s *PersistedStore) path() string {
	return filepath.Join(s.dir, storeFileName)
}

// load 从磁盘加载数据并执行旧版 schema（v0/v1 -> v2）兼容迁移。
func (s *PersistedStore) load() error {
	data, err := os.ReadFile(s.path())
	if err != nil {
		return err
	}
	var stored storedData
	if err := json.Unmarshal(data, &stored); err != nil {
		return err
	}
	s.messages = stored.Messages
	if s.messages == nil {
		s.messages = make(map[string][]MessageRecord)
	}
	s.conversations = stored.Conversations
	if s.conversations == nil {
		s.conversations = make(map[string]ConversationRecord)
	}
	s.cursor = stored.ConversationCursor
	s.controlCursor = stored.ControlEventCursor
	s.pendingDeliveryAcks = stored.PendingDeliveryAcks
	if s.pendingDeliveryAcks == nil {
		s.pendingDeliveryAcks = make(map[string]PendingDeliveryAck)
	}
	s.deliveredSeqByConv = stored.DeliveredSeqByConv
	if s.deliveredSeqByConv == nil {
		s.deliveredSeqByConv = make(map[string]int64)
	}
	s.readSeqByConv = stored.ReadSeqByConv
	if s.readSeqByConv == nil {
		s.readSeqByConv = make(map[string]int64)
	}
	s.revokesByServerID = stored.RevokesByServerID
	if s.revokesByServerID == nil {
		s.revokesByServerID = make(map[string]domain.RevokeInfo)
	}
	s.coveredRangesByConv = make(map[string][]imsync.SeqInterval, len(stored.CoveredRangesByConv))
	for convID, ranges := range stored.CoveredRangesByConv {
		if norm := imsync.NormalizeIntervals(ranges); len(norm) > 0 {
			s.coveredRangesByConv[convID] = norm
		}
	}

	if stored.SchemaVersion < CurrentStoreSchemaVersion {
		s.migrateFromLegacyLocked()
	}
	s.schemaVersion = CurrentStoreSchemaVersion
	return nil
}

func (s *PersistedStore) migrateFromLegacyLocked() {
	for convID, msgs := range s.messages {
		if len(s.coveredRangesByConv[convID]) == 0 {
			var ranges []imsync.SeqInterval
			for _, msg := range msgs {
				if msg.Sequence > 0 {
					ranges = imsync.MergeInterval(ranges, msg.Sequence, msg.Sequence)
				}
			}
			if len(ranges) > 0 {
				s.coveredRangesByConv[convID] = ranges
			}
		}
		for _, msg := range msgs {
			if msg.Revoked && msg.ServerMsgID != "" {
				existing, ok := s.revokesByServerID[msg.ServerMsgID]
				if !ok || msg.MutationVersion >= existing.MutationVersion {
					s.revokesByServerID[msg.ServerMsgID] = domain.RevokeInfo{
						ServerMsgID:     msg.ServerMsgID,
						OperatorName:    msg.RevokedBy,
						RevokedAt:       msg.RevokedAt,
						MutationVersion: msg.MutationVersion,
					}
				}
			}
		}
	}
}

// save 以临时文件 + fsync + rename 原子落盘，失败时清理临时文件。
func (s *PersistedStore) save() error {
	data := storedData{
		SchemaVersion:       CurrentStoreSchemaVersion,
		Messages:            s.messages,
		Conversations:       s.conversations,
		ConversationCursor:  s.cursor,
		ControlEventCursor:  s.controlCursor,
		PendingDeliveryAcks: s.pendingDeliveryAcks,
		DeliveredSeqByConv:  s.deliveredSeqByConv,
		ReadSeqByConv:       s.readSeqByConv,
		RevokesByServerID:   s.revokesByServerID,
		CoveredRangesByConv: s.coveredRangesByConv,
	}
	encoded, err := json.Marshal(data)
	if err != nil {
		return err
	}
	temporaryPath := s.path() + ".tmp"
	f, err := os.OpenFile(temporaryPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0644)
	if err != nil {
		return err
	}
	if _, err := f.Write(encoded); err != nil {
		_ = f.Close()
		_ = os.Remove(temporaryPath)
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		_ = os.Remove(temporaryPath)
		return err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(temporaryPath)
		return err
	}
	if err := os.Rename(temporaryPath, s.path()); err != nil {
		_ = os.Remove(temporaryPath)
		return err
	}
	return nil
}

// storedData 存储数据结构
type storedData struct {
	SchemaVersion       int                             `json:"schema_version"`
	Messages            map[string][]MessageRecord      `json:"messages"`
	Conversations       map[string]ConversationRecord   `json:"conversations"`
	ConversationCursor  sdktypes.ConversationSyncCursor `json:"conversation_cursor"`
	ControlEventCursor  int64                           `json:"control_event_cursor"`
	PendingDeliveryAcks map[string]PendingDeliveryAck   `json:"pending_delivery_acks,omitempty"`
	DeliveredSeqByConv  map[string]int64                `json:"delivered_seq_by_conv,omitempty"`
	ReadSeqByConv       map[string]int64                `json:"read_seq_by_conv,omitempty"`
	RevokesByServerID   map[string]domain.RevokeInfo    `json:"revokes_by_server_id,omitempty"`
	CoveredRangesByConv map[string][]imsync.SeqInterval `json:"covered_ranges_by_conv,omitempty"`
}

// StageDeliveryAck 与消息快照写入同一个本地文件，确保只有已持久化消息才会被确认。
func (s *PersistedStore) StageDeliveryAck(ack PendingDeliveryAck) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ack.OperationID == "" || ack.ConversationID == "" || ack.DeliveredSeq <= 0 {
		return fmt.Errorf("invalid pending delivery ack")
	}
	replaced := make(map[string]PendingDeliveryAck)
	for operationID, current := range s.pendingDeliveryAcks {
		if current.ConversationID != ack.ConversationID {
			continue
		}
		if current.DeliveredSeq >= ack.DeliveredSeq {
			return nil
		}
		replaced[operationID] = current
		delete(s.pendingDeliveryAcks, operationID)
	}
	s.pendingDeliveryAcks[ack.OperationID] = ack
	if err := s.save(); err != nil {
		delete(s.pendingDeliveryAcks, ack.OperationID)
		for operationID, current := range replaced {
			s.pendingDeliveryAcks[operationID] = current
		}
		return err
	}
	return nil
}

func (s *PersistedStore) PendingDeliveryAcks() []PendingDeliveryAck {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make([]PendingDeliveryAck, 0, len(s.pendingDeliveryAcks))
	for _, ack := range s.pendingDeliveryAcks {
		result = append(result, ack)
	}
	return result
}

func (s *PersistedStore) CompleteDeliveryAck(operationID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	ack, ok := s.pendingDeliveryAcks[operationID]
	if !ok {
		return nil
	}
	delete(s.pendingDeliveryAcks, operationID)
	if err := s.save(); err != nil {
		s.pendingDeliveryAcks[operationID] = ack
		return err
	}
	return nil
}

// GetMessages 获取会话消息
func (s *PersistedStore) GetMessages(conversationID string) []MessageRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return append([]MessageRecord(nil), s.messages[conversationID]...)
}

// GetAllMessages 返回所有会话的已持久化消息快照。
func (s *PersistedStore) GetAllMessages() map[string][]MessageRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make(map[string][]MessageRecord, len(s.messages))
	for convID, msgs := range s.messages {
		result[convID] = append([]MessageRecord(nil), msgs...)
	}
	return result
}

// AppendMessage 追加消息
func (s *PersistedStore) AppendMessage(conversationID string, msg MessageRecord) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.messages[conversationID]
	s.messages[conversationID] = append(append([]MessageRecord(nil), prev...), msg)
	if err := s.save(); err != nil {
		s.messages[conversationID] = prev
	}
}

// SetMessages 设置会话消息（覆盖）
func (s *PersistedStore) SetMessages(conversationID string, msgs []MessageRecord) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.messages[conversationID]
	s.messages[conversationID] = append([]MessageRecord(nil), msgs...)
	if err := s.save(); err != nil {
		s.messages[conversationID] = prev
	}
}

// GetConversations 获取所有会话
func (s *PersistedStore) GetConversations() map[string]ConversationRecord {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make(map[string]ConversationRecord, len(s.conversations))
	for k, v := range s.conversations {
		result[k] = v
	}
	return result
}

// UpsertConversation 更新或插入会话
func (s *PersistedStore) UpsertConversation(conv ConversationRecord) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, existed := s.conversations[conv.ConversationID]
	s.conversations[conv.ConversationID] = conv
	if err := s.save(); err != nil {
		if existed {
			s.conversations[conv.ConversationID] = prev
		} else {
			delete(s.conversations, conv.ConversationID)
		}
	}
}

// GetConversationCursor 获取本地会话元数据同步游标。
func (s *PersistedStore) GetConversationCursor() sdktypes.ConversationSyncCursor {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.cursor
}

// SetConversationCursor 保存本地会话元数据同步游标。
func (s *PersistedStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.cursor
	s.cursor = cursor
	if err := s.save(); err != nil {
		s.cursor = prev
	}
}

func (s *PersistedStore) GetControlEventCursor() int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.controlCursor
}

func (s *PersistedStore) SetControlEventCursor(cursor int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if cursor <= s.controlCursor {
		return nil
	}
	previous := s.controlCursor
	s.controlCursor = cursor
	if err := s.save(); err != nil {
		s.controlCursor = previous
		return err
	}
	return nil
}

// GetControlSnapshots 返回持久化的送达水位、已读水位与撤回 tombstone 快照。
func (s *PersistedStore) GetControlSnapshots() (map[string]int64, map[string]int64, map[string]domain.RevokeInfo) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	delivered := make(map[string]int64, len(s.deliveredSeqByConv))
	for k, v := range s.deliveredSeqByConv {
		delivered[k] = v
	}
	read := make(map[string]int64, len(s.readSeqByConv))
	for k, v := range s.readSeqByConv {
		read[k] = v
	}
	revokes := make(map[string]domain.RevokeInfo, len(s.revokesByServerID))
	for k, v := range s.revokesByServerID {
		revokes[k] = v
	}
	return delivered, read, revokes
}

// SaveDeliveredSeq 持久化对端送达高水位，写盘失败回滚内存态。
func (s *PersistedStore) SaveDeliveredSeq(conversationID string, seq int64) error {
	if conversationID == "" || seq <= 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.deliveredSeqByConv[conversationID]
	if seq <= prev {
		return nil
	}
	s.deliveredSeqByConv[conversationID] = seq
	if err := s.save(); err != nil {
		if prev == 0 {
			delete(s.deliveredSeqByConv, conversationID)
		} else {
			s.deliveredSeqByConv[conversationID] = prev
		}
		return err
	}
	return nil
}

// SaveReadSeq 持久化对端已读高水位，写盘失败回滚内存态。
func (s *PersistedStore) SaveReadSeq(conversationID string, seq int64) error {
	if conversationID == "" || seq <= 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.readSeqByConv[conversationID]
	if seq <= prev {
		return nil
	}
	s.readSeqByConv[conversationID] = seq
	if err := s.save(); err != nil {
		if prev == 0 {
			delete(s.readSeqByConv, conversationID)
		} else {
			s.readSeqByConv[conversationID] = prev
		}
		return err
	}
	return nil
}

// SaveRevoke 持久化消息撤回 tombstone，写盘失败回滚内存态。
func (s *PersistedStore) SaveRevoke(info domain.RevokeInfo) error {
	if info.ServerMsgID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, existed := s.revokesByServerID[info.ServerMsgID]
	if existed && prev.MutationVersion > info.MutationVersion {
		return nil
	}
	s.revokesByServerID[info.ServerMsgID] = info
	if err := s.save(); err != nil {
		if existed {
			s.revokesByServerID[info.ServerMsgID] = prev
		} else {
			delete(s.revokesByServerID, info.ServerMsgID)
		}
		return err
	}
	return nil
}

// ApplyControlSnapshotAndCursor 在单次原子落盘中同时持久化控制快照、更新消息与控制游标；
// 任意写盘失败均完整回滚，确保控制游标绝不先于控制快照提交。
func (s *PersistedStore) ApplyControlSnapshotAndCursor(
	nextCursor int64,
	delivered map[string]int64,
	read map[string]int64,
	revokes map[string]domain.RevokeInfo,
	updatedMessages map[string][]MessageRecord,
) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	prevCursor := s.controlCursor
	prevDelivered := cloneSeqMap(s.deliveredSeqByConv)
	prevRead := cloneSeqMap(s.readSeqByConv)
	prevRevokes := cloneRevokeMap(s.revokesByServerID)
	prevMessages := make(map[string][]MessageRecord, len(updatedMessages))
	for convID := range updatedMessages {
		prevMessages[convID] = append([]MessageRecord(nil), s.messages[convID]...)
	}

	for convID, seq := range delivered {
		if seq > s.deliveredSeqByConv[convID] {
			s.deliveredSeqByConv[convID] = seq
		}
	}
	for convID, seq := range read {
		if seq > s.readSeqByConv[convID] {
			s.readSeqByConv[convID] = seq
		}
	}
	for serverMsgID, info := range revokes {
		if existing, ok := s.revokesByServerID[serverMsgID]; !ok || info.MutationVersion >= existing.MutationVersion {
			s.revokesByServerID[serverMsgID] = info
		}
	}
	for convID, msgs := range updatedMessages {
		s.messages[convID] = append([]MessageRecord(nil), msgs...)
	}
	if nextCursor > s.controlCursor {
		s.controlCursor = nextCursor
	}

	if err := s.save(); err != nil {
		s.controlCursor = prevCursor
		s.deliveredSeqByConv = prevDelivered
		s.readSeqByConv = prevRead
		s.revokesByServerID = prevRevokes
		for convID, msgs := range prevMessages {
			if msgs == nil {
				delete(s.messages, convID)
			} else {
				s.messages[convID] = msgs
			}
		}
		return err
	}
	return nil
}

// GetCoveredRanges 返回指定会话持久化的已覆盖 seq 区间。
func (s *PersistedStore) GetCoveredRanges(conversationID string) []imsync.SeqInterval {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return append([]imsync.SeqInterval(nil), s.coveredRangesByConv[conversationID]...)
}

// GetAllCoveredRanges 返回所有会话持久化的覆盖区间快照。
func (s *PersistedStore) GetAllCoveredRanges() map[string][]imsync.SeqInterval {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make(map[string][]imsync.SeqInterval, len(s.coveredRangesByConv))
	for convID, ranges := range s.coveredRangesByConv {
		result[convID] = append([]imsync.SeqInterval(nil), ranges...)
	}
	return result
}

// SaveCoveredRanges 持久化指定会话的覆盖区间，写盘失败回滚内存态。
func (s *PersistedStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if conversationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, existed := s.coveredRangesByConv[conversationID]
	norm := imsync.NormalizeIntervals(ranges)
	if len(norm) == 0 {
		delete(s.coveredRangesByConv, conversationID)
	} else {
		s.coveredRangesByConv[conversationID] = norm
	}
	if err := s.save(); err != nil {
		if existed {
			s.coveredRangesByConv[conversationID] = prev
		} else {
			delete(s.coveredRangesByConv, conversationID)
		}
		return err
	}
	return nil
}

// DeleteConversation 删除本地会话摘要、消息与覆盖区间，保留独立控制态快照。
func (s *PersistedStore) DeleteConversation(conversationID string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.conversations, conversationID)
	delete(s.messages, conversationID)
	delete(s.coveredRangesByConv, conversationID)
	_ = s.save()
}

func cloneSeqMap(src map[string]int64) map[string]int64 {
	dst := make(map[string]int64, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

func cloneRevokeMap(src map[string]domain.RevokeInfo) map[string]domain.RevokeInfo {
	dst := make(map[string]domain.RevokeInfo, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

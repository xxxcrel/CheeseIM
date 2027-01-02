package engine

import (
	"fmt"
	"sort"
	"sync"
	"time"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type controlWatermark struct {
	peerDeliveredSeq int64
	peerReadSeq      int64
}

// MemoryStore 提供线程安全的纯内存 Store 实现，用于单元测试与无落盘运行模式。
type MemoryStore struct {
	mu                  sync.RWMutex
	conversations       map[string]ConversationRecord
	messages            map[string][]MessageRecord
	coveredRanges       map[string][]imsync.SeqInterval
	controlWatermarks   map[string]controlWatermark
	pendingDeliveryAcks map[string]PendingDeliveryAck
	tombstones          map[string]RevokeTombstone
	mutationCursors     map[string]sdktypes.MessageMutationSyncCursor
	outbox              map[string]OutboxEntry
	outboxByIntent      map[string]string
	conversationCursor  sdktypes.ConversationSyncCursor
}

// NewMemoryStore 创建新的内存持久化实现。
func NewMemoryStore() *MemoryStore {
	return &MemoryStore{
		conversations:       make(map[string]ConversationRecord),
		messages:            make(map[string][]MessageRecord),
		coveredRanges:       make(map[string][]imsync.SeqInterval),
		controlWatermarks:   make(map[string]controlWatermark),
		pendingDeliveryAcks: make(map[string]PendingDeliveryAck),
		tombstones:          make(map[string]RevokeTombstone),
		mutationCursors:     make(map[string]sdktypes.MessageMutationSyncCursor),
		outbox:              make(map[string]OutboxEntry),
		outboxByIntent:      make(map[string]string),
	}
}

func (s *MemoryStore) Close() error { return nil }

func (s *MemoryStore) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	src := s.coveredRanges[conversationID]
	if len(src) == 0 {
		return nil, nil
	}
	out := make([]imsync.SeqInterval, len(src))
	copy(out, src)
	return out, nil
}

func (s *MemoryStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if conversationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	norm := imsync.NormalizeIntervals(ranges)
	s.coveredRanges[conversationID] = norm
	if conv, ok := s.conversations[conversationID]; ok {
		conv.CoveredRanges = append([]imsync.SeqInterval(nil), norm...)
		s.conversations[conversationID] = conv
	}
	return nil
}

func (s *MemoryStore) ListConversations() ([]ConversationRecord, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make([]ConversationRecord, 0, len(s.conversations))
	for _, conv := range s.conversations {
		s.hydrateConversationLocked(&conv)
		result = append(result, conv)
	}
	sortConversations(result)
	return result, nil
}

func (s *MemoryStore) GetConversation(conversationID string) (ConversationRecord, bool, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	conv, ok := s.conversations[conversationID]
	if ok {
		s.hydrateConversationLocked(&conv)
	}
	return conv, ok, nil
}

func (s *MemoryStore) hydrateConversationLocked(conv *ConversationRecord) {
	if conv == nil {
		return
	}
	if wm, ok := s.controlWatermarks[conv.ConversationID]; ok {
		if wm.peerDeliveredSeq > conv.PeerDeliveredSeq {
			conv.PeerDeliveredSeq = wm.peerDeliveredSeq
		}
		if wm.peerReadSeq > conv.PeerReadSeq {
			conv.PeerReadSeq = wm.peerReadSeq
		}
	}
	if ranges := s.coveredRanges[conv.ConversationID]; len(ranges) > 0 {
		conv.CoveredRanges = append([]imsync.SeqInterval(nil), ranges...)
	}
}

func (s *MemoryStore) UpsertConversations(items []ConversationRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, item := range items {
		if item.ConversationID == "" {
			continue
		}
		if existing, ok := s.conversations[item.ConversationID]; ok {
			if item.ReadSeq < existing.ReadSeq {
				item.ReadSeq = existing.ReadSeq
			}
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
		wm := s.controlWatermarks[item.ConversationID]
		peerDeliveredAdvanced := false
		if item.PeerDeliveredSeq > wm.peerDeliveredSeq {
			wm.peerDeliveredSeq = item.PeerDeliveredSeq
			peerDeliveredAdvanced = true
		} else {
			item.PeerDeliveredSeq = wm.peerDeliveredSeq
		}
		peerReadAdvanced := false
		if item.PeerReadSeq > wm.peerReadSeq {
			wm.peerReadSeq = item.PeerReadSeq
			peerReadAdvanced = true
		} else {
			item.PeerReadSeq = wm.peerReadSeq
		}
		s.controlWatermarks[item.ConversationID] = wm
		if len(item.CoveredRanges) > 0 {
			s.coveredRanges[item.ConversationID] = imsync.NormalizeIntervals(
				append(append([]imsync.SeqInterval(nil), s.coveredRanges[item.ConversationID]...), item.CoveredRanges...),
			)
		}
		item.CoveredRanges = append([]imsync.SeqInterval(nil), s.coveredRanges[item.ConversationID]...)
		s.conversations[item.ConversationID] = item
		if peerDeliveredAdvanced {
			s.updatePeerDeliveredLocked(item.ConversationID, item.PeerDeliveredSeq)
		}
		if peerReadAdvanced {
			s.updatePeerReadLocked(item.ConversationID, item.PeerReadSeq)
		}
	}
	return nil
}

func (s *MemoryStore) DeleteConversation(conversationID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.conversations, conversationID)
	delete(s.messages, conversationID)
	delete(s.coveredRanges, conversationID)
	for opID, ack := range s.pendingDeliveryAcks {
		if ack.ConversationID == conversationID {
			delete(s.pendingDeliveryAcks, opID)
		}
	}
	return nil
}

func (s *MemoryStore) ListMessages(conversationID string, beforeSeq int64, limit int) ([]MessageRecord, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if limit <= 0 {
		limit = 50
	}
	all := s.messages[conversationID]
	if len(all) == 0 {
		return nil, nil
	}
	filtered := make([]MessageRecord, 0, len(all))
	for _, msg := range all {
		if beforeSeq > 0 && msg.Sequence > 0 && msg.Sequence >= beforeSeq {
			continue
		}
		if beforeSeq > 0 && msg.Sequence == 0 {
			continue
		}
		filtered = append(filtered, msg)
	}
	if len(filtered) > limit {
		filtered = filtered[len(filtered)-limit:]
	}
	result := make([]MessageRecord, len(filtered))
	copy(result, filtered)
	return result, nil
}

func (s *MemoryStore) GetMaxMessageSeq(conversationID string) (int64, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var maxSeq int64
	for _, msg := range s.messages[conversationID] {
		if msg.Sequence > maxSeq {
			maxSeq = msg.Sequence
		}
	}
	return maxSeq, nil
}

func (s *MemoryStore) UpsertMessages(conversationID string, msgs []MessageRecord) ([]MessageRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.upsertMessagesLocked(conversationID, msgs), nil
}

func (s *MemoryStore) SaveIncomingWithDeliveryAck(msg MessageRecord, ack *PendingDeliveryAck) (MessageRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ack != nil && *ack == (PendingDeliveryAck{}) {
		ack = nil
	}
	if ack != nil {
		if ack.OperationID == "" || ack.ConversationID == "" || ack.DeliveredSeq <= 0 {
			return MessageRecord{}, fmt.Errorf("%w: invalid pending delivery ack", ErrInvalidArgument)
		}
	}
	saved := s.upsertMessagesLocked(msg.ConversationID, []MessageRecord{msg})
	if ack != nil {
		s.stageDeliveryAckLocked(*ack)
	}
	if len(saved) > 0 {
		return saved[0], nil
	}
	return msg, nil
}

func (s *MemoryStore) PendingDeliveryAcks() ([]PendingDeliveryAck, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	result := make([]PendingDeliveryAck, 0, len(s.pendingDeliveryAcks))
	for _, ack := range s.pendingDeliveryAcks {
		result = append(result, ack)
	}
	sort.Slice(result, func(i, j int) bool {
		if result[i].ConversationID != result[j].ConversationID {
			return result[i].ConversationID < result[j].ConversationID
		}
		return result[i].DeliveredSeq < result[j].DeliveredSeq
	})
	return result, nil
}

func (s *MemoryStore) CompleteDeliveryAck(operationID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.pendingDeliveryAcks, operationID)
	return nil
}

func (s *MemoryStore) ApplySendAck(clientMsgID, serverMsgID string) (MessageRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for convID, items := range s.messages {
		for i := range items {
			if !items[i].Self || items[i].ClientMsgID != clientMsgID {
				continue
			}
			items[i].ServerMsgID = serverMsgID
			if items[i].DeliveryState == "" || items[i].DeliveryState == string(sdktypes.MessageDeliverySending) {
				items[i].DeliveryState = string(sdktypes.MessageDeliveryBrokerAccepted)
				items[i].Status = sdktypes.MessageStatusAccepted
			}
			// 合并可能已经先到的同 serverMsgID 实时回显消息。
			for j := range items {
				if j == i || serverMsgID == "" || items[j].ServerMsgID != serverMsgID {
					continue
				}
				if items[j].Sequence > items[i].Sequence {
					items[i].Sequence = items[j].Sequence
				}
				if items[j].CreateTime > 0 {
					items[i].CreateTime = items[j].CreateTime
				}
				items = append(items[:j], items[j+1:]...)
				if j < i {
					i--
				}
				break
			}
			s.applyDecorationsLocked(convID, &items[i])
			sortMessages(items)
			s.messages[convID] = items
			return items[i], true, nil
		}
	}
	return MessageRecord{}, false, nil
}

func (s *MemoryStore) UpdatePeerDelivered(conversationID string, deliveredSeq int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.updatePeerDeliveredLocked(conversationID, deliveredSeq)
	return nil
}

func (s *MemoryStore) UpdatePeerRead(conversationID string, readSeq int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.updatePeerReadLocked(conversationID, readSeq)
	return nil
}

func (s *MemoryStore) ApplyRevoke(tombstone RevokeTombstone) (MessageRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	msg, updated := s.applyRevokeLocked(tombstone)
	return msg, updated, nil
}

// ApplySendRejected 将尚未提交落盘的己方发送消息幂等收敛为失败态，永不降级已定序/已提交消息。
func (s *MemoryStore) ApplySendRejected(update sdktypes.MessageSendRejectedUpdate, currentUserID string) (MessageRecord, bool, error) {
	if update.SenderID != "" && currentUserID != "" && update.SenderID != currentUserID {
		return MessageRecord{}, false, nil
	}
	if update.ServerMsgID == "" && update.ClientMsgID == "" {
		return MessageRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	applyInConv := func(convID string) (MessageRecord, bool) {
		items := s.messages[convID]
		idx := findRejectedSelfMessage(items, update, currentUserID)
		if idx < 0 {
			return MessageRecord{}, false
		}
		updated, changed := transitionMessageToRejected(items[idx], update)
		if !changed {
			return items[idx], false
		}
		items[idx] = updated
		s.messages[convID] = items
		return items[idx], true
	}

	if update.ConversationID != "" {
		msg, changed := applyInConv(update.ConversationID)
		return msg, changed, nil
	}
	for convID := range s.messages {
		if msg, changed := applyInConv(convID); changed {
			return msg, true, nil
		}
	}
	return MessageRecord{}, false, nil
}

func (s *MemoryStore) GetConversationCursor() (sdktypes.ConversationSyncCursor, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.conversationCursor, nil
}

func (s *MemoryStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.conversationCursor = cursor
	return nil
}

func (s *MemoryStore) GetMutationCursor(conversationID string) (sdktypes.MessageMutationSyncCursor, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.mutationCursors[conversationID], nil
}

func (s *MemoryStore) SetMutationCursor(conversationID string, cursor sdktypes.MessageMutationSyncCursor) error {
	if conversationID == "" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if prev, ok := s.mutationCursors[conversationID]; !ok || isMutationCursorAfter(cursor, prev) {
		s.mutationCursors[conversationID] = cursor
	}
	return nil
}

// EnqueueOutboxAtomic 在同一锁保护下原子写入本地消息记录与出站队列条目，按 intentID 幂等去重。
func (s *MemoryStore) EnqueueOutboxAtomic(msg MessageRecord, entry OutboxEntry, _ bool) (MessageRecord, OutboxEntry, error) {
	if entry.LocalID == "" || entry.ConversationID == "" {
		return MessageRecord{}, OutboxEntry{}, fmt.Errorf("%w: localId and conversationId required", ErrInvalidArgument)
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	if entry.IntentID != "" {
		if existingID, ok := s.outboxByIntent[entry.IntentID]; ok {
			existing := s.outbox[existingID]
			if existing.Content != entry.Content || existing.ConversationID != entry.ConversationID {
				return MessageRecord{}, OutboxEntry{}, fmt.Errorf("%w: intentId conflict", ErrInvalidArgument)
			}
			for _, m := range s.messages[existing.ConversationID] {
				if m.ClientMsgID == existing.ClientMsgID {
					return m, existing, nil
				}
			}
			return msg, existing, nil
		}
	}
	if entry.State == "" {
		entry.State = OutboxQueued
	}
	nowMs := time.Now().UnixMilli()
	if entry.CreatedAt == 0 {
		entry.CreatedAt = nowMs
	}
	if entry.UpdatedAt == 0 {
		entry.UpdatedAt = nowMs
	}
	saved := s.upsertMessagesLocked(msg.ConversationID, []MessageRecord{msg})
	s.outbox[entry.LocalID] = entry
	if entry.IntentID != "" {
		s.outboxByIntent[entry.IntentID] = entry.LocalID
	}
	if len(saved) > 0 {
		return saved[0], entry, nil
	}
	return msg, entry, nil
}

// GetOutboxByIntent 按业务意图 ID 查询已入队条目。
func (s *MemoryStore) GetOutboxByIntent(intentID string) (OutboxEntry, bool, error) {
	if intentID == "" {
		return OutboxEntry{}, false, nil
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	localID, ok := s.outboxByIntent[intentID]
	if !ok {
		return OutboxEntry{}, false, nil
	}
	entry, exists := s.outbox[localID]
	return entry, exists, nil
}

// ListPendingOutbox 返回尚未进入终态（非 failed）的出站条目，按创建时间升序排列。
func (s *MemoryStore) ListPendingOutbox(limit int) ([]OutboxEntry, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]OutboxEntry, 0, len(s.outbox))
	for _, entry := range s.outbox {
		if entry.State == OutboxFailed {
			continue
		}
		out = append(out, entry)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].CreatedAt != out[j].CreatedAt {
			return out[i].CreatedAt < out[j].CreatedAt
		}
		return out[i].LocalID < out[j].LocalID
	})
	if limit > 0 && len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

// UpdateOutboxState 更新指定出站条目的状态、尝试次数及错误详情。
func (s *MemoryStore) UpdateOutboxState(localID string, state OutboxState, serverMsgID string, attemptDelta int, nextAttemptAt int64, errCode int, errMsg string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, ok := s.outbox[localID]
	if !ok {
		return nil
	}
	if state != "" {
		entry.State = state
	}
	if serverMsgID != "" {
		entry.ServerMsgID = serverMsgID
	}
	entry.AttemptCount += attemptDelta
	entry.NextAttemptAt = nextAttemptAt
	entry.LastErrorCode = errCode
	entry.LastErrorMsg = errMsg
	entry.UpdatedAt = time.Now().UnixMilli()
	s.outbox[localID] = entry
	return nil
}

// ResolveOutboxCommitted 将已提交的出站消息原位推进为 committed 并从出站队列移除。
func (s *MemoryStore) ResolveOutboxCommitted(clientMsgID, serverMsgID string, seq int64) (MessageRecord, bool, error) {
	if clientMsgID == "" {
		return MessageRecord{}, false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	for localID, entry := range s.outbox {
		if entry.ClientMsgID == clientMsgID {
			if entry.IntentID != "" {
				delete(s.outboxByIntent, entry.IntentID)
			}
			delete(s.outbox, localID)
			break
		}
	}

	for convID, items := range s.messages {
		for i := range items {
			if !items[i].Self || items[i].ClientMsgID != clientMsgID {
				continue
			}
			if serverMsgID != "" {
				items[i].ServerMsgID = serverMsgID
			}
			if seq > items[i].Sequence {
				items[i].Sequence = seq
			}
			items[i].DeliveryState = string(sdktypes.MessageDeliveryCommitted)
			items[i].Status = sdktypes.MessageStatusDelivered
			s.applyDecorationsLocked(convID, &items[i])
			sortMessages(items)
			s.messages[convID] = items
			return items[i], true, nil
		}
	}
	return MessageRecord{}, false, nil
}

// DeleteOutbox 从内存出站队列移除指定条目。
func (s *MemoryStore) DeleteOutbox(localID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if entry, ok := s.outbox[localID]; ok {
		if entry.IntentID != "" {
			delete(s.outboxByIntent, entry.IntentID)
		}
		delete(s.outbox, localID)
	}
	return nil
}

func (s *MemoryStore) stageDeliveryAckLocked(ack PendingDeliveryAck) {
	for opID, existing := range s.pendingDeliveryAcks {
		if existing.ConversationID != ack.ConversationID {
			continue
		}
		if existing.DeliveredSeq >= ack.DeliveredSeq {
			return
		}
		delete(s.pendingDeliveryAcks, opID)
	}
	s.pendingDeliveryAcks[ack.OperationID] = ack
}

func (s *MemoryStore) upsertMessagesLocked(conversationID string, incoming []MessageRecord) []MessageRecord {
	existing := s.messages[conversationID]
	result := make([]MessageRecord, 0, len(incoming))
	for _, msg := range incoming {
		if msg.ConversationID == "" {
			msg.ConversationID = conversationID
		}
		idx := findMatchingMessage(existing, msg)
		if idx >= 0 {
			merged := mergeMessageRecord(existing[idx], msg)
			s.applyDecorationsLocked(conversationID, &merged)
			existing[idx] = merged
			result = append(result, merged)
		} else {
			s.applyDecorationsLocked(conversationID, &msg)
			existing = append(existing, msg)
			result = append(result, msg)
		}
	}
	sortMessages(existing)
	s.messages[conversationID] = existing
	return result
}

func (s *MemoryStore) updatePeerDeliveredLocked(conversationID string, deliveredSeq int64) {
	if conversationID == "" || deliveredSeq <= 0 {
		return
	}
	wm := s.controlWatermarks[conversationID]
	if deliveredSeq > wm.peerDeliveredSeq {
		wm.peerDeliveredSeq = deliveredSeq
		s.controlWatermarks[conversationID] = wm
	}
	if conv, ok := s.conversations[conversationID]; ok && deliveredSeq > conv.PeerDeliveredSeq {
		conv.PeerDeliveredSeq = deliveredSeq
		s.conversations[conversationID] = conv
	}
	items := s.messages[conversationID]
	for i := range items {
		if items[i].Self && items[i].Sequence > 0 && items[i].Sequence <= deliveredSeq &&
			items[i].DeliveryState != string(sdktypes.MessageDeliveryRead) &&
			items[i].DeliveryState != string(sdktypes.MessageDeliveryFailed) {
			items[i].DeliveryState = string(sdktypes.MessageDeliveryDelivered)
		}
	}
	s.messages[conversationID] = items
}

func (s *MemoryStore) updatePeerReadLocked(conversationID string, readSeq int64) {
	if conversationID == "" || readSeq <= 0 {
		return
	}
	wm := s.controlWatermarks[conversationID]
	if readSeq > wm.peerReadSeq {
		wm.peerReadSeq = readSeq
		s.controlWatermarks[conversationID] = wm
	}
	if conv, ok := s.conversations[conversationID]; ok && readSeq > conv.PeerReadSeq {
		conv.PeerReadSeq = readSeq
		s.conversations[conversationID] = conv
	}
	items := s.messages[conversationID]
	for i := range items {
		if items[i].Self && items[i].Sequence > 0 && items[i].Sequence <= readSeq {
			items[i].DeliveryState = string(sdktypes.MessageDeliveryRead)
		}
	}
	s.messages[conversationID] = items
}

func (s *MemoryStore) applyRevokeLocked(tombstone RevokeTombstone) (MessageRecord, bool) {
	if tombstone.ServerMsgID == "" {
		return MessageRecord{}, false
	}
	if prev, ok := s.tombstones[tombstone.ServerMsgID]; ok && prev.MutationVersion > tombstone.MutationVersion {
		return MessageRecord{}, false
	}
	s.tombstones[tombstone.ServerMsgID] = tombstone
	items := s.messages[tombstone.ConversationID]
	for i := range items {
		if items[i].ServerMsgID == tombstone.ServerMsgID {
			s.applyTombstoneToMessage(&items[i], tombstone)
			s.messages[tombstone.ConversationID] = items
			return items[i], true
		}
	}
	return MessageRecord{}, false
}

func (s *MemoryStore) applyDecorationsLocked(conversationID string, msg *MessageRecord) {
	if msg == nil {
		return
	}
	conv := s.conversations[conversationID]
	wm := s.controlWatermarks[conversationID]
	peerRead := conv.PeerReadSeq
	if wm.peerReadSeq > peerRead {
		peerRead = wm.peerReadSeq
	}
	peerDelivered := conv.PeerDeliveredSeq
	if wm.peerDeliveredSeq > peerDelivered {
		peerDelivered = wm.peerDeliveredSeq
	}
	if msg.Self && msg.Sequence > 0 {
		if peerRead > 0 && msg.Sequence <= peerRead {
			msg.DeliveryState = string(sdktypes.MessageDeliveryRead)
		} else if peerDelivered > 0 && msg.Sequence <= peerDelivered &&
			msg.DeliveryState != string(sdktypes.MessageDeliveryRead) {
			msg.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
		} else if msg.DeliveryState != "failed" &&
			deliveryRank(msg.DeliveryState) < deliveryRank(string(sdktypes.MessageDeliveryCommitted)) {
			msg.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
		}
	}
	if msg.ServerMsgID != "" {
		if tombstone, ok := s.tombstones[msg.ServerMsgID]; ok && tombstone.MutationVersion >= msg.MutationVersion {
			s.applyTombstoneToMessage(msg, tombstone)
		}
	}
}

func (s *MemoryStore) applyTombstoneToMessage(msg *MessageRecord, tombstone RevokeTombstone) {
	if msg == nil || tombstone.MutationVersion < msg.MutationVersion {
		return
	}
	msg.Revoked = true
	msg.RevokedBy = tombstone.RevokedBy
	msg.RevokedAt = tombstone.RevokedAt
	msg.MutationVersion = tombstone.MutationVersion
	msg.Content = RevokedPlaceholder
}

func findMatchingMessage(items []MessageRecord, target MessageRecord) int {
	if target.ServerMsgID != "" {
		for i, item := range items {
			if item.ServerMsgID == target.ServerMsgID {
				return i
			}
		}
	}
	if target.ClientMsgID != "" {
		for i, item := range items {
			if item.ClientMsgID != target.ClientMsgID {
				continue
			}
			if target.ServerMsgID != "" && item.ServerMsgID != "" && target.ServerMsgID != item.ServerMsgID {
				continue
			}
			if sameMessageSender(item, target) {
				return i
			}
		}
	}
	if target.Sequence > 0 {
		for i, item := range items {
			if item.Sequence != target.Sequence {
				continue
			}
			if target.ServerMsgID != "" && item.ServerMsgID != "" && target.ServerMsgID != item.ServerMsgID {
				continue
			}
			return i
		}
	}
	return -1
}

func sameMessageSender(a, b MessageRecord) bool {
	if a.SenderID != "" && b.SenderID != "" {
		return a.SenderID == b.SenderID
	}
	return a.Self == b.Self
}

func mergeMessageRecord(existing, incoming MessageRecord) MessageRecord {
	merged := existing
	incomingAuthoritative := incoming.Sequence > 0
	existingAuthoritative := existing.Sequence > 0
	preferExistingPayload := existingAuthoritative && !incomingAuthoritative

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
		if merged.Sequence == 0 && deliveryRank(merged.DeliveryState) < deliveryRank(string(sdktypes.MessageDeliveryCommitted)) {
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
		if incoming.DeliveryState != "" && deliveryRank(incoming.DeliveryState) > deliveryRank(merged.DeliveryState) {
			merged.DeliveryState = incoming.DeliveryState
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
		merged.Content = RevokedPlaceholder
	}
	return merged
}

func deliveryRank(state string) int {
	switch state {
	case string(sdktypes.MessageDeliverySending):
		return 1
	case string(sdktypes.MessageDeliveryBrokerAccepted):
		return 2
	case string(sdktypes.MessageDeliveryCommitted):
		return 3
	case string(sdktypes.MessageDeliveryDelivered):
		return 4
	case string(sdktypes.MessageDeliveryRead):
		return 5
	default:
		return 0
	}
}

func sortMessages(items []MessageRecord) {
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].Sequence > 0 && items[j].Sequence > 0 && items[i].Sequence != items[j].Sequence {
			return items[i].Sequence < items[j].Sequence
		}
		if items[i].SendTime != items[j].SendTime {
			return items[i].SendTime < items[j].SendTime
		}
		return items[i].ID < items[j].ID
	})
}

func sortConversations(items []ConversationRecord) {
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].Pinned != items[j].Pinned {
			return items[i].Pinned
		}
		if items[i].LastMessageTime != items[j].LastMessageTime {
			return items[i].LastMessageTime > items[j].LastMessageTime
		}
		return items[i].ConversationID < items[j].ConversationID
	})
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

func isSelfMessageRecord(item MessageRecord, currentUserID string) bool {
	if currentUserID != "" {
		if item.SenderID != "" {
			return item.SenderID == currentUserID
		}
		return item.Self
	}
	return item.Self
}

func findRejectedSelfMessage(items []MessageRecord, update sdktypes.MessageSendRejectedUpdate, currentUserID string) int {
	if update.ServerMsgID != "" {
		for i, item := range items {
			if isSelfMessageRecord(item, currentUserID) && item.ServerMsgID == update.ServerMsgID {
				return i
			}
		}
	}
	if update.ClientMsgID != "" {
		for i, item := range items {
			if !isSelfMessageRecord(item, currentUserID) || item.ClientMsgID != update.ClientMsgID {
				continue
			}
			if update.ServerMsgID != "" && item.ServerMsgID != "" && item.ServerMsgID != update.ServerMsgID {
				continue
			}
			return i
		}
	}
	return -1
}

func isMessageCommittedOrBeyond(item MessageRecord) bool {
	return item.Sequence > 0 || deliveryRank(item.DeliveryState) >= deliveryRank(string(sdktypes.MessageDeliveryCommitted))
}

func transitionMessageToRejected(item MessageRecord, update sdktypes.MessageSendRejectedUpdate) (MessageRecord, bool) {
	if isMessageCommittedOrBeyond(item) {
		return item, false
	}
	reason := firstNonEmpty(update.Reason, update.Permission)
	next := item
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
	if next.ServerMsgID == item.ServerMsgID &&
		next.DeliveryState == item.DeliveryState &&
		next.Status == item.Status &&
		next.ErrorCode == item.ErrorCode &&
		next.ErrorReason == item.ErrorReason {
		return item, false
	}
	return next, true
}

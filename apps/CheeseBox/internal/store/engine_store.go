package store

import (
	"fmt"
	"sort"

	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

var (
	_ engine.Store              = (*JSONEngineStore)(nil)
	_ engine.CoverageStore      = (*JSONEngineStore)(nil)
	_ engine.SendRejectionStore = (*JSONEngineStore)(nil)
)

// JSONEngineStore 将 CheeseBox 按用户隔离的原子 JSON v2 存储适配为 sdks/go/engine.Store 与 CoverageStore。
// 所有消息、会话摘要、覆盖区间、pending delivery ACK 与控制态快照统一经本入口原子落盘与恢复。
type JSONEngineStore struct {
	ps *PersistedStore
}

// NewJSONEngineStore 打开指定目录下的 JSON 引擎存储。
func NewJSONEngineStore(dir string) (*JSONEngineStore, error) {
	ps, err := NewPersistedStore(dir)
	if err != nil {
		return nil, err
	}
	return &JSONEngineStore{ps: ps}, nil
}

// NewJSONEngineStoreForUser 打开按 userID 隔离的 JSON 引擎存储。
func NewJSONEngineStoreForUser(baseDir, userID string) (*JSONEngineStore, error) {
	ps, err := NewPersistedStoreForUser(baseDir, userID)
	if err != nil {
		return nil, err
	}
	return &JSONEngineStore{ps: ps}, nil
}

// WrapPersistedStore 将已打开的 *PersistedStore 包装为 engine.Store。
func WrapPersistedStore(ps *PersistedStore) *JSONEngineStore {
	return &JSONEngineStore{ps: ps}
}

func (s *JSONEngineStore) Close() error {
	return nil
}

func (s *JSONEngineStore) ListConversations() ([]engine.ConversationRecord, error) {
	s.ps.mu.RLock()
	defer s.ps.mu.RUnlock()
	out := make([]engine.ConversationRecord, 0, len(s.ps.conversations))
	for _, conv := range s.ps.conversations {
		out = append(out, s.toEngineConversationLocked(conv))
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Pinned != out[j].Pinned {
			return out[i].Pinned
		}
		if out[i].LastMessageTime == out[j].LastMessageTime {
			return out[i].ConversationID < out[j].ConversationID
		}
		return out[i].LastMessageTime > out[j].LastMessageTime
	})
	return out, nil
}

func (s *JSONEngineStore) GetConversation(conversationID string) (engine.ConversationRecord, bool, error) {
	s.ps.mu.RLock()
	defer s.ps.mu.RUnlock()
	conv, ok := s.ps.conversations[conversationID]
	if !ok {
		return engine.ConversationRecord{}, false, nil
	}
	return s.toEngineConversationLocked(conv), true, nil
}

func (s *JSONEngineStore) UpsertConversations(items []engine.ConversationRecord) error {
	if len(items) == 0 {
		return nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prevConvs := cloneConversationMap(s.ps.conversations)
	prevDelivered := cloneSeqMap(s.ps.deliveredSeqByConv)
	prevRead := cloneSeqMap(s.ps.readSeqByConv)
	prevCovered := cloneCoveredMap(s.ps.coveredRangesByConv)
	prevMessages := cloneAllMessagesMap(s.ps.messages)
	touchedConvs := make(map[string]struct{})

	for _, item := range items {
		if item.ConversationID == "" {
			continue
		}
		existing, ok := s.ps.conversations[item.ConversationID]
		if ok {
			if item.Title == "" {
				item.Title = existing.Title
			}
			if item.Subtitle == "" {
				item.Subtitle = existing.Subtitle
			}
			if item.Kind == 0 {
				item.Kind = existing.Kind
			}
			if item.LastMessagePreview == "" && existing.LastMessagePreview != "" {
				item.LastMessagePreview = existing.LastMessagePreview
			}
			if item.LastMessageTime < existing.LastMessageTime {
				item.LastMessageTime = existing.LastMessageTime
			}
			if item.SyncedMaxSeq < existing.SyncedMaxSeq {
				item.SyncedMaxSeq = existing.SyncedMaxSeq
			}
			if item.ServerMaxSeq < existing.ServerMaxSeq {
				item.ServerMaxSeq = existing.ServerMaxSeq
			}
		}
		if item.Title == "" {
			item.Title = item.ConversationID
		}
		s.ps.conversations[item.ConversationID] = ConversationRecord{
			ConversationID:     item.ConversationID,
			Title:              item.Title,
			Subtitle:           item.Subtitle,
			Kind:               item.Kind,
			LastMessagePreview: item.LastMessagePreview,
			LastMessageTime:    item.LastMessageTime,
			UnreadCount:        item.UnreadCount,
			SyncedMaxSeq:       item.SyncedMaxSeq,
			ServerMaxSeq:       item.ServerMaxSeq,
			Pinned:             item.Pinned,
			NotNotify:          item.NotNotify,
			ReceiveOpt:         item.ReceiveOpt,
		}
		if item.PeerDeliveredSeq > s.ps.deliveredSeqByConv[item.ConversationID] {
			s.ps.deliveredSeqByConv[item.ConversationID] = item.PeerDeliveredSeq
			touchedConvs[item.ConversationID] = struct{}{}
		} else if item.PeerDeliveredSeq > 0 {
			touchedConvs[item.ConversationID] = struct{}{}
		}
		if item.PeerReadSeq > s.ps.readSeqByConv[item.ConversationID] {
			s.ps.readSeqByConv[item.ConversationID] = item.PeerReadSeq
			touchedConvs[item.ConversationID] = struct{}{}
		} else if item.PeerReadSeq > 0 {
			touchedConvs[item.ConversationID] = struct{}{}
		}
		if len(item.CoveredRanges) > 0 {
			s.ps.coveredRangesByConv[item.ConversationID] = imsync.NormalizeIntervals(
				append(append([]imsync.SeqInterval(nil), s.ps.coveredRangesByConv[item.ConversationID]...), item.CoveredRanges...),
			)
		}
	}
	for convID := range touchedConvs {
		s.reapplyWatermarksToMessagesLocked(convID)
	}

	if err := s.ps.save(); err != nil {
		s.ps.conversations = prevConvs
		s.ps.deliveredSeqByConv = prevDelivered
		s.ps.readSeqByConv = prevRead
		s.ps.coveredRangesByConv = prevCovered
		s.ps.messages = prevMessages
		return err
	}
	return nil
}

func (s *JSONEngineStore) DeleteConversation(conversationID string) error {
	if conversationID == "" {
		return nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prevConv, hadConv := s.ps.conversations[conversationID]
	prevMsgs, hadMsgs := s.ps.messages[conversationID]
	prevCovered, hadCovered := s.ps.coveredRangesByConv[conversationID]
	prevPending := clonePendingAckMap(s.ps.pendingDeliveryAcks)

	delete(s.ps.conversations, conversationID)
	delete(s.ps.messages, conversationID)
	delete(s.ps.coveredRangesByConv, conversationID)
	for opID, ack := range s.ps.pendingDeliveryAcks {
		if ack.ConversationID == conversationID {
			delete(s.ps.pendingDeliveryAcks, opID)
		}
	}

	if err := s.ps.save(); err != nil {
		if hadConv {
			s.ps.conversations[conversationID] = prevConv
		}
		if hadMsgs {
			s.ps.messages[conversationID] = prevMsgs
		}
		if hadCovered {
			s.ps.coveredRangesByConv[conversationID] = prevCovered
		}
		s.ps.pendingDeliveryAcks = prevPending
		return err
	}
	return nil
}

func (s *JSONEngineStore) ListMessages(conversationID string, beforeSeq int64, limit int) ([]engine.MessageRecord, error) {
	s.ps.mu.RLock()
	defer s.ps.mu.RUnlock()
	if limit <= 0 {
		limit = 50
	}
	stored := s.ps.messages[conversationID]
	if len(stored) == 0 {
		return nil, nil
	}
	filtered := make([]engine.MessageRecord, 0, len(stored))
	for _, m := range stored {
		if beforeSeq > 0 && m.Sequence >= beforeSeq {
			continue
		}
		filtered = append(filtered, s.applyControlToEngineMsgLocked(conversationID, toEngineMessageRecord(m)))
	}
	sortEngineMessages(filtered)
	if len(filtered) > limit {
		filtered = filtered[len(filtered)-limit:]
	}
	return filtered, nil
}

func (s *JSONEngineStore) GetMaxMessageSeq(conversationID string) (int64, error) {
	s.ps.mu.RLock()
	defer s.ps.mu.RUnlock()
	var maxSeq int64
	for _, m := range s.ps.messages[conversationID] {
		if m.Sequence > maxSeq {
			maxSeq = m.Sequence
		}
	}
	return maxSeq, nil
}

func (s *JSONEngineStore) UpsertMessages(conversationID string, msgs []engine.MessageRecord) ([]engine.MessageRecord, error) {
	if conversationID == "" || len(msgs) == 0 {
		return nil, nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prev := append([]MessageRecord(nil), s.ps.messages[conversationID]...)
	merged, saved := s.upsertMessagesLocked(conversationID, msgs)
	s.ps.messages[conversationID] = merged
	if err := s.ps.save(); err != nil {
		if prev == nil {
			delete(s.ps.messages, conversationID)
		} else {
			s.ps.messages[conversationID] = prev
		}
		return nil, err
	}
	return saved, nil
}

// SaveIncomingWithDeliveryAck 在单次原子 JSON 落盘内同时写入消息与 pending delivery ACK，
// 写盘失败完整回滚内存状态并返回错误，绝不提前发 ACK。
func (s *JSONEngineStore) SaveIncomingWithDeliveryAck(msg engine.MessageRecord, ack *engine.PendingDeliveryAck) (engine.MessageRecord, error) {
	if msg.ConversationID == "" {
		return engine.MessageRecord{}, fmt.Errorf("conversationID required")
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prevMsgs := append([]MessageRecord(nil), s.ps.messages[msg.ConversationID]...)
	prevPending := clonePendingAckMap(s.ps.pendingDeliveryAcks)

	merged, saved := s.upsertMessagesLocked(msg.ConversationID, []engine.MessageRecord{msg})
	s.ps.messages[msg.ConversationID] = merged

	if ack != nil && ack.OperationID != "" && ack.ConversationID != "" && ack.DeliveredSeq > 0 {
		shouldStage := true
		for opID, existing := range s.ps.pendingDeliveryAcks {
			if existing.ConversationID != ack.ConversationID {
				continue
			}
			if existing.DeliveredSeq >= ack.DeliveredSeq {
				shouldStage = false
				break
			}
			delete(s.ps.pendingDeliveryAcks, opID)
		}
		if shouldStage {
			s.ps.pendingDeliveryAcks[ack.OperationID] = PendingDeliveryAck{
				OperationID:    ack.OperationID,
				ConversationID: ack.ConversationID,
				DeliveredSeq:   ack.DeliveredSeq,
			}
		}
	}

	if err := s.ps.save(); err != nil {
		if prevMsgs == nil {
			delete(s.ps.messages, msg.ConversationID)
		} else {
			s.ps.messages[msg.ConversationID] = prevMsgs
		}
		s.ps.pendingDeliveryAcks = prevPending
		return engine.MessageRecord{}, err
	}
	if len(saved) > 0 {
		return saved[0], nil
	}
	return s.applyControlToEngineMsgLocked(msg.ConversationID, msg), nil
}

func (s *JSONEngineStore) PendingDeliveryAcks() ([]engine.PendingDeliveryAck, error) {
	acks := s.ps.PendingDeliveryAcks()
	out := make([]engine.PendingDeliveryAck, 0, len(acks))
	for _, ack := range acks {
		out = append(out, engine.PendingDeliveryAck{
			OperationID:    ack.OperationID,
			ConversationID: ack.ConversationID,
			DeliveredSeq:   ack.DeliveredSeq,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].ConversationID == out[j].ConversationID {
			return out[i].DeliveredSeq < out[j].DeliveredSeq
		}
		return out[i].ConversationID < out[j].ConversationID
	})
	return out, nil
}

func (s *JSONEngineStore) CompleteDeliveryAck(operationID string) error {
	return s.ps.CompleteDeliveryAck(operationID)
}

func (s *JSONEngineStore) ApplySendAck(clientMsgID, serverMsgID string) (engine.MessageRecord, bool, error) {
	if clientMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	for convID, msgs := range s.ps.messages {
		for idx, m := range msgs {
			if !m.Self || m.ClientMsgID != clientMsgID {
				continue
			}
			prev := append([]MessageRecord(nil), msgs...)
			updated := toEngineMessageRecord(m)
			if serverMsgID != "" {
				updated.ServerMsgID = serverMsgID
				updated.ID = serverMsgID
			}
			if updated.DeliveryState == "" || updated.DeliveryState == string(sdktypes.MessageDeliverySending) {
				updated.DeliveryState = string(sdktypes.MessageDeliveryBrokerAccepted)
				updated.Status = sdktypes.MessageStatusAccepted
			}
			copied := append([]MessageRecord(nil), msgs...)
			// 合并可能已经先到的同 serverMsgID 实时回显消息。
			for j := range copied {
				if j == idx || serverMsgID == "" || copied[j].ServerMsgID != serverMsgID {
					continue
				}
				if copied[j].Sequence > updated.Sequence {
					updated.Sequence = copied[j].Sequence
				}
				if copied[j].CreateTime > 0 {
					updated.CreateTime = copied[j].CreateTime
				}
				copied = append(copied[:j], copied[j+1:]...)
				if j < idx {
					idx--
				}
				break
			}
			updated = s.applyControlToEngineMsgLocked(convID, updated)
			copied[idx] = fromEngineMessageRecord(updated)
			s.ps.messages[convID] = copied
			if err := s.ps.save(); err != nil {
				s.ps.messages[convID] = prev
				return engine.MessageRecord{}, false, err
			}
			return updated, true, nil
		}
	}
	return engine.MessageRecord{}, false, nil
}

func (s *JSONEngineStore) UpdatePeerDelivered(conversationID string, deliveredSeq int64) error {
	if conversationID == "" || deliveredSeq <= 0 {
		return nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	if deliveredSeq <= s.ps.deliveredSeqByConv[conversationID] {
		return nil
	}
	prevDelivered := s.ps.deliveredSeqByConv[conversationID]
	prevMsgs := append([]MessageRecord(nil), s.ps.messages[conversationID]...)

	s.ps.deliveredSeqByConv[conversationID] = deliveredSeq
	s.reapplyWatermarksToMessagesLocked(conversationID)

	if err := s.ps.save(); err != nil {
		if prevDelivered == 0 {
			delete(s.ps.deliveredSeqByConv, conversationID)
		} else {
			s.ps.deliveredSeqByConv[conversationID] = prevDelivered
		}
		if prevMsgs == nil {
			delete(s.ps.messages, conversationID)
		} else {
			s.ps.messages[conversationID] = prevMsgs
		}
		return err
	}
	return nil
}

func (s *JSONEngineStore) UpdatePeerRead(conversationID string, readSeq int64) error {
	if conversationID == "" || readSeq <= 0 {
		return nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	if readSeq <= s.ps.readSeqByConv[conversationID] {
		return nil
	}
	prevRead := s.ps.readSeqByConv[conversationID]
	prevMsgs := append([]MessageRecord(nil), s.ps.messages[conversationID]...)

	s.ps.readSeqByConv[conversationID] = readSeq
	s.reapplyWatermarksToMessagesLocked(conversationID)

	if err := s.ps.save(); err != nil {
		if prevRead == 0 {
			delete(s.ps.readSeqByConv, conversationID)
		} else {
			s.ps.readSeqByConv[conversationID] = prevRead
		}
		if prevMsgs == nil {
			delete(s.ps.messages, conversationID)
		} else {
			s.ps.messages[conversationID] = prevMsgs
		}
		return err
	}
	return nil
}

func (s *JSONEngineStore) ApplyRevoke(tombstone engine.RevokeTombstone) (engine.MessageRecord, bool, error) {
	if tombstone.ServerMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prevRevoke, hadRevoke := s.ps.revokesByServerID[tombstone.ServerMsgID]
	if hadRevoke && prevRevoke.MutationVersion > tombstone.MutationVersion {
		return engine.MessageRecord{}, false, nil
	}

	info := domain.RevokeInfo{
		ServerMsgID:     tombstone.ServerMsgID,
		OperatorName:    tombstone.RevokedBy,
		RevokedAt:       tombstone.RevokedAt,
		MutationVersion: tombstone.MutationVersion,
	}
	prevMsgsByConv := make(map[string][]MessageRecord)
	s.ps.revokesByServerID[tombstone.ServerMsgID] = info

	var updatedMsg engine.MessageRecord
	found := false
	for convID, msgs := range s.ps.messages {
		for idx, m := range msgs {
			if m.ServerMsgID != tombstone.ServerMsgID {
				continue
			}
			prevMsgsByConv[convID] = append([]MessageRecord(nil), msgs...)
			em := applyRevokeToEngineMsg(toEngineMessageRecord(m), info)
			copied := append([]MessageRecord(nil), msgs...)
			copied[idx] = fromEngineMessageRecord(em)
			s.ps.messages[convID] = copied
			updatedMsg = em
			found = true
			break
		}
		if found {
			break
		}
	}

	if err := s.ps.save(); err != nil {
		if hadRevoke {
			s.ps.revokesByServerID[tombstone.ServerMsgID] = prevRevoke
		} else {
			delete(s.ps.revokesByServerID, tombstone.ServerMsgID)
		}
		for convID, prev := range prevMsgsByConv {
			s.ps.messages[convID] = prev
		}
		return engine.MessageRecord{}, false, err
	}
	return updatedMsg, found, nil
}

// ApplySendRejected 将尚未提交落盘的己方发送消息幂等收敛为失败态，永不降级已定序/已提交消息。
func (s *JSONEngineStore) ApplySendRejected(update sdktypes.MessageSendRejectedUpdate, currentUserID string) (engine.MessageRecord, bool, error) {
	if update.SenderID != "" && currentUserID != "" && update.SenderID != currentUserID {
		return engine.MessageRecord{}, false, nil
	}
	if update.ServerMsgID == "" && update.ClientMsgID == "" {
		return engine.MessageRecord{}, false, nil
	}
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	applyInConv := func(convID string) (engine.MessageRecord, bool, error) {
		msgs := s.ps.messages[convID]
		idx := findRejectedSelfStoredMessage(msgs, update, currentUserID)
		if idx < 0 {
			return engine.MessageRecord{}, false, nil
		}
		existing := toEngineMessageRecord(msgs[idx])
		if existing.Sequence > 0 || deliveryStateRank(existing.DeliveryState) >= deliveryStateRank(string(sdktypes.MessageDeliveryCommitted)) {
			return existing, false, nil
		}
		reason := firstNonEmptyStore(update.Reason, update.Permission)
		next := existing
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
		if next.ServerMsgID == existing.ServerMsgID &&
			next.DeliveryState == existing.DeliveryState &&
			next.Status == existing.Status &&
			next.ErrorCode == existing.ErrorCode &&
			next.ErrorReason == existing.ErrorReason {
			return existing, false, nil
		}
		prev := append([]MessageRecord(nil), msgs...)
		copied := append([]MessageRecord(nil), msgs...)
		copied[idx] = fromEngineMessageRecord(next)
		s.ps.messages[convID] = copied
		if err := s.ps.save(); err != nil {
			s.ps.messages[convID] = prev
			return engine.MessageRecord{}, false, err
		}
		return next, true, nil
	}

	if update.ConversationID != "" {
		return applyInConv(update.ConversationID)
	}
	for convID := range s.ps.messages {
		msg, changed, err := applyInConv(convID)
		if err != nil || changed {
			return msg, changed, err
		}
	}
	return engine.MessageRecord{}, false, nil
}

func isSelfStoredMessage(item MessageRecord, currentUserID string) bool {
	if currentUserID != "" {
		if item.SenderID != "" {
			return item.SenderID == currentUserID
		}
		return item.Self
	}
	return item.Self
}

func findRejectedSelfStoredMessage(items []MessageRecord, update sdktypes.MessageSendRejectedUpdate, currentUserID string) int {
	if update.ServerMsgID != "" {
		for i, item := range items {
			if isSelfStoredMessage(item, currentUserID) && item.ServerMsgID == update.ServerMsgID {
				return i
			}
		}
	}
	if update.ClientMsgID != "" {
		for i, item := range items {
			if !isSelfStoredMessage(item, currentUserID) || item.ClientMsgID != update.ClientMsgID {
				continue
			}
			if update.ServerMsgID != "" && item.ServerMsgID != "" && update.ServerMsgID != item.ServerMsgID {
				continue
			}
			return i
		}
	}
	return -1
}

func (s *JSONEngineStore) GetConversationCursor() (sdktypes.ConversationSyncCursor, error) {
	return s.ps.GetConversationCursor(), nil
}

func (s *JSONEngineStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) error {
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()
	prev := s.ps.cursor
	s.ps.cursor = cursor
	if err := s.ps.save(); err != nil {
		s.ps.cursor = prev
		return err
	}
	return nil
}

func (s *JSONEngineStore) GetControlEventCursor() (int64, error) {
	return s.ps.GetControlEventCursor(), nil
}

// ApplyControlEventPage 在单次原子落盘中同时应用已读、送达、撤回并推进控制游标；
// 落盘失败完整回滚，保证游标绝不先于控制快照提交。
func (s *JSONEngineStore) ApplyControlEventPage(
	nextCursor int64,
	reads []sdktypes.ReadUpdate,
	deliveries []sdktypes.DeliveryUpdate,
	revokes []sdktypes.RevokeUpdate,
) error {
	s.ps.mu.Lock()
	defer s.ps.mu.Unlock()

	prevCursor := s.ps.controlCursor
	prevDelivered := cloneSeqMap(s.ps.deliveredSeqByConv)
	prevRead := cloneSeqMap(s.ps.readSeqByConv)
	prevRevokes := cloneRevokeMap(s.ps.revokesByServerID)
	prevMessages := cloneAllMessagesMap(s.ps.messages)

	touchedConvs := make(map[string]struct{})
	for _, d := range deliveries {
		if d.ConversationID != "" && d.DeliveredSeq > s.ps.deliveredSeqByConv[d.ConversationID] {
			s.ps.deliveredSeqByConv[d.ConversationID] = d.DeliveredSeq
			touchedConvs[d.ConversationID] = struct{}{}
		}
	}
	for _, r := range reads {
		if r.ConversationID != "" && r.ReadSeq > s.ps.readSeqByConv[r.ConversationID] {
			s.ps.readSeqByConv[r.ConversationID] = r.ReadSeq
			touchedConvs[r.ConversationID] = struct{}{}
		}
	}
	for _, rv := range revokes {
		if rv.ServerMsgID == "" {
			continue
		}
		info := domain.RevokeInfo{
			ServerMsgID:     rv.ServerMsgID,
			OperatorUserID:  rv.OperatorUserID,
			OperatorName:    firstNonEmptyStore(rv.OperatorName, rv.OperatorUserID),
			RevokedAt:       rv.RevokedAt,
			MutationVersion: rv.MutationVersion,
		}
		if existing, ok := s.ps.revokesByServerID[rv.ServerMsgID]; !ok || info.MutationVersion >= existing.MutationVersion {
			s.ps.revokesByServerID[rv.ServerMsgID] = info
		}
		if rv.ConversationID != "" {
			touchedConvs[rv.ConversationID] = struct{}{}
		}
	}
	for convID := range touchedConvs {
		s.reapplyWatermarksToMessagesLocked(convID)
	}
	// 对未显式带 conversationID 的撤回也扫描已存储消息确保应用 tombstone。
	for convID := range s.ps.messages {
		if _, done := touchedConvs[convID]; !done && len(revokes) > 0 {
			s.reapplyWatermarksToMessagesLocked(convID)
		}
	}
	if nextCursor > s.ps.controlCursor {
		s.ps.controlCursor = nextCursor
	}

	if err := s.ps.save(); err != nil {
		s.ps.controlCursor = prevCursor
		s.ps.deliveredSeqByConv = prevDelivered
		s.ps.readSeqByConv = prevRead
		s.ps.revokesByServerID = prevRevokes
		s.ps.messages = prevMessages
		return err
	}
	return nil
}

func (s *JSONEngineStore) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	return s.ps.GetCoveredRanges(conversationID), nil
}

func (s *JSONEngineStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	return s.ps.SaveCoveredRanges(conversationID, ranges)
}

func (s *JSONEngineStore) upsertMessagesLocked(conversationID string, incoming []engine.MessageRecord) ([]MessageRecord, []engine.MessageRecord) {
	existing := s.ps.messages[conversationID]
	engineList := make([]engine.MessageRecord, 0, len(existing)+len(incoming))
	indexByServer := make(map[string]int, len(existing)+len(incoming))
	indexByClient := make(map[string]int, len(existing)+len(incoming))
	indexBySeq := make(map[int64]int, len(existing)+len(incoming))

	recordIndexes := func(m engine.MessageRecord, idx int) {
		if m.ServerMsgID != "" {
			indexByServer[m.ServerMsgID] = idx
		}
		if m.Sequence > 0 {
			indexBySeq[m.Sequence] = idx
		}
		if ck := clientIdentityKey(m); ck != "" {
			indexByClient[ck] = idx
		}
		if m.ClientMsgID != "" && m.Self {
			indexByClient[selfFallbackClientKey(m.ClientMsgID)] = idx
		}
	}

	for _, raw := range existing {
		m := s.applyControlToEngineMsgLocked(conversationID, toEngineMessageRecord(raw))
		idx := len(engineList)
		engineList = append(engineList, m)
		recordIndexes(m, idx)
	}

	findMatch := func(m engine.MessageRecord) (int, bool) {
		if m.ServerMsgID != "" {
			if idx, ok := indexByServer[m.ServerMsgID]; ok {
				return idx, true
			}
		}
		if ck := clientIdentityKey(m); ck != "" {
			if idx, ok := indexByClient[ck]; ok && canMergeByClientID(engineList[idx], m) {
				return idx, true
			}
		}
		if m.ClientMsgID != "" && m.Self {
			if idx, ok := indexByClient[selfFallbackClientKey(m.ClientMsgID)]; ok && canMergeByClientID(engineList[idx], m) {
				return idx, true
			}
		}
		if m.Sequence > 0 {
			if idx, ok := indexBySeq[m.Sequence]; ok && !hasConflictingServerID(engineList[idx], m) {
				return idx, true
			}
		}
		return -1, false
	}

	saved := make([]engine.MessageRecord, 0, len(incoming))
	for _, raw := range incoming {
		raw.ConversationID = conversationID
		m := s.applyControlToEngineMsgLocked(conversationID, raw)
		if idx, found := findMatch(m); found {
			merged := mergeEngineMessageRecord(engineList[idx], m)
			merged = s.applyControlToEngineMsgLocked(conversationID, merged)
			engineList[idx] = merged
			recordIndexes(merged, idx)
			saved = append(saved, merged)
		} else {
			idx := len(engineList)
			engineList = append(engineList, m)
			recordIndexes(m, idx)
			saved = append(saved, m)
		}
	}

	sortEngineMessages(engineList)
	stored := make([]MessageRecord, 0, len(engineList))
	for _, m := range engineList {
		stored = append(stored, fromEngineMessageRecord(m))
	}
	return stored, saved
}

func clientIdentityKey(m engine.MessageRecord) string {
	if m.ClientMsgID == "" {
		return ""
	}
	if m.SenderID != "" {
		return "sender:" + m.SenderID + "\x00" + m.ClientMsgID
	}
	if m.Self {
		return selfFallbackClientKey(m.ClientMsgID)
	}
	return "peer:\x00" + m.ClientMsgID
}

func selfFallbackClientKey(clientMsgID string) string {
	return "self:\x00" + clientMsgID
}

func hasConflictingServerID(a, b engine.MessageRecord) bool {
	return a.ServerMsgID != "" && b.ServerMsgID != "" && a.ServerMsgID != b.ServerMsgID
}

func canMergeByClientID(existing, incoming engine.MessageRecord) bool {
	if hasConflictingServerID(existing, incoming) {
		return false
	}
	if existing.SenderID != "" && incoming.SenderID != "" {
		return existing.SenderID == incoming.SenderID
	}
	return existing.Self == incoming.Self
}

func (s *JSONEngineStore) reapplyWatermarksToMessagesLocked(conversationID string) {
	msgs := s.ps.messages[conversationID]
	if len(msgs) == 0 {
		return
	}
	updated := make([]MessageRecord, len(msgs))
	for i, m := range msgs {
		em := s.applyControlToEngineMsgLocked(conversationID, toEngineMessageRecord(m))
		updated[i] = fromEngineMessageRecord(em)
	}
	s.ps.messages[conversationID] = updated
}

func (s *JSONEngineStore) applyControlToEngineMsgLocked(conversationID string, m engine.MessageRecord) engine.MessageRecord {
	if m.ServerMsgID != "" {
		if info, ok := s.ps.revokesByServerID[m.ServerMsgID]; ok {
			m = applyRevokeToEngineMsg(m, info)
		}
	}
	if m.Self && m.Sequence > 0 && m.DeliveryState != string(sdktypes.MessageDeliveryFailed) {
		if readSeq := s.ps.readSeqByConv[conversationID]; readSeq >= m.Sequence {
			m.DeliveryState = string(sdktypes.MessageDeliveryRead)
		} else if deliveredSeq := s.ps.deliveredSeqByConv[conversationID]; deliveredSeq >= m.Sequence &&
			m.DeliveryState != string(sdktypes.MessageDeliveryRead) {
			m.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
		} else if m.DeliveryState == "sent" ||
			deliveryStateRank(m.DeliveryState) < deliveryStateRank(string(sdktypes.MessageDeliveryCommitted)) {
			m.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
		}
	}
	return m
}

func (s *JSONEngineStore) toEngineConversationLocked(conv ConversationRecord) engine.ConversationRecord {
	return engine.ConversationRecord{
		ConversationID:     conv.ConversationID,
		Title:              conv.Title,
		Subtitle:           conv.Subtitle,
		Kind:               conv.Kind,
		LastMessagePreview: conv.LastMessagePreview,
		LastMessageTime:    conv.LastMessageTime,
		UnreadCount:        conv.UnreadCount,
		SyncedMaxSeq:       conv.SyncedMaxSeq,
		ServerMaxSeq:       conv.ServerMaxSeq,
		CoveredRanges:      append([]imsync.SeqInterval(nil), s.ps.coveredRangesByConv[conv.ConversationID]...),
		PeerDeliveredSeq:   s.ps.deliveredSeqByConv[conv.ConversationID],
		PeerReadSeq:        s.ps.readSeqByConv[conv.ConversationID],
		Pinned:             conv.Pinned,
		NotNotify:          conv.NotNotify,
		ReceiveOpt:         conv.ReceiveOpt,
	}
}

func applyRevokeToEngineMsg(m engine.MessageRecord, info domain.RevokeInfo) engine.MessageRecord {
	if m.Revoked && m.MutationVersion > info.MutationVersion {
		return m
	}
	m.Revoked = true
	m.Content = engine.RevokedPlaceholder
	m.RevokedBy = firstNonEmptyStore(info.OperatorName, info.OperatorUserID)
	m.RevokedAt = info.RevokedAt
	m.MutationVersion = info.MutationVersion
	return m
}

func mergeEngineMessageRecord(existing, incoming engine.MessageRecord) engine.MessageRecord {
	out := existing
	incomingAuthoritative := incoming.Sequence > 0
	existingAuthoritative := existing.Sequence > 0
	preferExistingPayload := existingAuthoritative && !incomingAuthoritative

	if incomingAuthoritative {
		if incoming.ID != "" {
			out.ID = incoming.ID
		}
	} else if !existingAuthoritative && incoming.ID != "" {
		out.ID = incoming.ID
	}
	if incoming.Sequence > out.Sequence {
		out.Sequence = incoming.Sequence
	}
	if incoming.ClientMsgID != "" {
		out.ClientMsgID = incoming.ClientMsgID
	}
	if incomingAuthoritative {
		if incoming.ServerMsgID != "" {
			out.ServerMsgID = incoming.ServerMsgID
		}
	} else if !existingAuthoritative && incoming.ServerMsgID != "" {
		out.ServerMsgID = incoming.ServerMsgID
	}
	if incoming.SenderID != "" {
		out.SenderID = incoming.SenderID
	}
	if incoming.SenderLabel != "" {
		out.SenderLabel = incoming.SenderLabel
	}
	if !preferExistingPayload && incoming.ContentType != 0 {
		out.ContentType = incoming.ContentType
	}
	if !out.Revoked {
		if incomingAuthoritative {
			out.Content = incoming.Content
		} else if !preferExistingPayload && incoming.Content != "" {
			out.Content = incoming.Content
		}
	}
	if !preferExistingPayload && incoming.SendTime > 0 {
		out.SendTime = incoming.SendTime
	}
	if !preferExistingPayload && incoming.CreateTime > 0 {
		out.CreateTime = incoming.CreateTime
	}
	out.Self = out.Self || incoming.Self
	if incoming.DeliveryState == string(sdktypes.MessageDeliveryFailed) {
		if out.Sequence == 0 && deliveryStateRank(out.DeliveryState) < deliveryStateRank(string(sdktypes.MessageDeliveryCommitted)) {
			out.DeliveryState = string(sdktypes.MessageDeliveryFailed)
			out.Status = sdktypes.MessageStatusFailed
			if incoming.ErrorCode != 0 {
				out.ErrorCode = incoming.ErrorCode
			}
			if incoming.ErrorReason != "" {
				out.ErrorReason = incoming.ErrorReason
			}
		}
	} else {
		if incoming.DeliveryState != "" && deliveryStateRank(incoming.DeliveryState) > deliveryStateRank(out.DeliveryState) {
			out.DeliveryState = incoming.DeliveryState
			if deliveryStateRank(out.DeliveryState) >= deliveryStateRank(string(sdktypes.MessageDeliveryCommitted)) {
				out.ErrorCode = 0
				out.ErrorReason = ""
			}
		}
		if incoming.Status != 0 && !(out.Sequence > 0 && incoming.Status == sdktypes.MessageStatusFailed) {
			out.Status = incoming.Status
		}
	}
	if incoming.Revoked && incoming.MutationVersion >= out.MutationVersion {
		out.Revoked = true
		out.Content = engine.RevokedPlaceholder
		out.RevokedBy = incoming.RevokedBy
		out.RevokedAt = incoming.RevokedAt
		out.MutationVersion = incoming.MutationVersion
	}
	return out
}

func deliveryStateRank(state string) int {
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

func engineMessageKey(m engine.MessageRecord) string {
	if m.ServerMsgID != "" {
		return "server:" + m.ServerMsgID
	}
	if m.Sequence > 0 {
		return fmt.Sprintf("seq:%d", m.Sequence)
	}
	if ck := clientIdentityKey(m); ck != "" {
		return ck
	}
	return "id:" + m.ID
}

func sortEngineMessages(items []engine.MessageRecord) {
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].Sequence != items[j].Sequence {
			if items[i].Sequence == 0 {
				return false
			}
			if items[j].Sequence == 0 {
				return true
			}
			return items[i].Sequence < items[j].Sequence
		}
		if items[i].SendTime != items[j].SendTime {
			return items[i].SendTime < items[j].SendTime
		}
		return items[i].ID < items[j].ID
	})
}

func toEngineMessageRecord(m MessageRecord) engine.MessageRecord {
	return engine.MessageRecord{
		ID:              m.ID,
		ConversationID:  m.ConversationID,
		Sequence:        m.Sequence,
		ClientMsgID:     m.ClientMsgID,
		ServerMsgID:     m.ServerMsgID,
		SenderID:        m.SenderID,
		SenderLabel:     m.SenderLabel,
		ContentType:     m.ContentType,
		Content:         m.Content,
		Self:            m.Self,
		SendTime:        m.SendTime,
		CreateTime:      m.CreateTime,
		Status:          m.Status,
		DeliveryState:   m.DeliveryState,
		ErrorCode:       m.ErrorCode,
		ErrorReason:     m.ErrorReason,
		Revoked:         m.Revoked,
		RevokedBy:       m.RevokedBy,
		RevokedAt:       m.RevokedAt,
		MutationVersion: m.MutationVersion,
	}
}

func fromEngineMessageRecord(m engine.MessageRecord) MessageRecord {
	return MessageRecord{
		ID:              m.ID,
		ConversationID:  m.ConversationID,
		Sequence:        m.Sequence,
		ClientMsgID:     m.ClientMsgID,
		ServerMsgID:     m.ServerMsgID,
		SenderID:        m.SenderID,
		SenderLabel:     m.SenderLabel,
		ContentType:     m.ContentType,
		Content:         m.Content,
		Self:            m.Self,
		SendTime:        m.SendTime,
		CreateTime:      m.CreateTime,
		Status:          m.Status,
		DeliveryState:   m.DeliveryState,
		ErrorCode:       m.ErrorCode,
		ErrorReason:     m.ErrorReason,
		Revoked:         m.Revoked,
		RevokedBy:       m.RevokedBy,
		RevokedAt:       m.RevokedAt,
		MutationVersion: m.MutationVersion,
	}
}

func cloneConversationMap(src map[string]ConversationRecord) map[string]ConversationRecord {
	dst := make(map[string]ConversationRecord, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

func cloneCoveredMap(src map[string][]imsync.SeqInterval) map[string][]imsync.SeqInterval {
	dst := make(map[string][]imsync.SeqInterval, len(src))
	for k, v := range src {
		dst[k] = append([]imsync.SeqInterval(nil), v...)
	}
	return dst
}

func clonePendingAckMap(src map[string]PendingDeliveryAck) map[string]PendingDeliveryAck {
	dst := make(map[string]PendingDeliveryAck, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

func cloneAllMessagesMap(src map[string][]MessageRecord) map[string][]MessageRecord {
	dst := make(map[string][]MessageRecord, len(src))
	for k, v := range src {
		dst[k] = append([]MessageRecord(nil), v...)
	}
	return dst
}

func firstNonEmptyStore(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

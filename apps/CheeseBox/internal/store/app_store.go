package store

import (
	"fmt"
	"sort"
	"time"

	"github.com/cheeseim/cheesebox/internal/domain"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// Persister 持久化接口
type Persister interface {
	GetMessages(conversationID string) []MessageRecord
	AppendMessage(conversationID string, msg MessageRecord)
	SetMessages(conversationID string, msgs []MessageRecord)
	GetConversations() map[string]ConversationRecord
	UpsertConversation(conv ConversationRecord)
	GetConversationCursor() sdktypes.ConversationSyncCursor
	SetConversationCursor(cursor sdktypes.ConversationSyncCursor)
	GetControlEventCursor() int64
	SetControlEventCursor(cursor int64) error
	StageDeliveryAck(ack PendingDeliveryAck) error
	PendingDeliveryAcks() []PendingDeliveryAck
	CompleteDeliveryAck(operationID string) error
	DeleteConversation(conversationID string)
}

// ControlSnapshotPersister 扩展控制快照、全量消息导入与原子游标提交能力，由 *PersistedStore 实现。
type ControlSnapshotPersister interface {
	GetAllMessages() map[string][]MessageRecord
	GetControlSnapshots() (delivered map[string]int64, read map[string]int64, revokes map[string]domain.RevokeInfo)
	SaveDeliveredSeq(conversationID string, seq int64) error
	SaveReadSeq(conversationID string, seq int64) error
	SaveRevoke(info domain.RevokeInfo) error
	ApplyControlSnapshotAndCursor(
		nextCursor int64,
		delivered map[string]int64,
		read map[string]int64,
		revokes map[string]domain.RevokeInfo,
		updatedMessages map[string][]MessageRecord,
	) error
}

// CoveragePersister 扩展覆盖区间持久化能力，由 *PersistedStore 实现。
type CoveragePersister interface {
	GetCoveredRanges(conversationID string) []imsync.SeqInterval
	GetAllCoveredRanges() map[string][]imsync.SeqInterval
	SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error
}

var (
	_ Persister                = (*PersistedStore)(nil)
	_ ControlSnapshotPersister = (*PersistedStore)(nil)
	_ CoveragePersister        = (*PersistedStore)(nil)
)

func (s *AppStore) StageDeliveryAck(ack PendingDeliveryAck) error {
	if s.persister == nil {
		return fmt.Errorf("delivery ack requires local persistence")
	}
	return s.persister.StageDeliveryAck(ack)
}

func (s *AppStore) PendingDeliveryAcks() []PendingDeliveryAck {
	if s.persister == nil {
		return nil
	}
	return s.persister.PendingDeliveryAcks()
}

func (s *AppStore) CompleteDeliveryAck(operationID string) error {
	if s.persister == nil {
		return nil
	}
	return s.persister.CompleteDeliveryAck(operationID)
}

type AppStore struct {
	ConnectionStatus       domain.ConnectionStatus
	CurrentUserID          string
	ActiveNav              domain.NavKey
	ActiveConversation     string
	Friends                []domain.FriendSummary
	IncomingFriendRequests []domain.FriendRequestSummary
	OutgoingFriendRequests []domain.FriendRequestSummary
	Groups                 []domain.GroupSummary
	Conversations          map[string]domain.ConversationSummary
	ConversationOrder      []string
	MessagesByConv         map[string][]domain.MessageItem
	CoveredRangesByConv    map[string][]imsync.SeqInterval
	DeliveredSeqByConv     map[string]int64
	ReadSeqByConv          map[string]int64
	RevokesByServerID      map[string]domain.RevokeInfo
	TypingByConv           map[string]domain.TypingIndicator
	Toast                  domain.Toast
	ConversationCursor     sdktypes.ConversationSyncCursor
	ControlEventCursor     int64
	persister              Persister
}

func New() *AppStore {
	return &AppStore{
		ConnectionStatus:    domain.ConnectionStatusDisconnected,
		ActiveNav:           domain.NavKeyChats,
		Conversations:       make(map[string]domain.ConversationSummary),
		MessagesByConv:      make(map[string][]domain.MessageItem),
		CoveredRangesByConv: make(map[string][]imsync.SeqInterval),
		DeliveredSeqByConv:  make(map[string]int64),
		ReadSeqByConv:       make(map[string]int64),
		RevokesByServerID:   make(map[string]domain.RevokeInfo),
		TypingByConv:        make(map[string]domain.TypingIndicator),
	}
}

// UsePersister 切换本地持久化命名空间，并恢复该命名空间下的会话、历史消息、覆盖区间与控制态快照。
func (s *AppStore) UsePersister(persister Persister) {
	s.persister = persister
	s.Friends = nil
	s.Groups = nil
	s.IncomingFriendRequests = nil
	s.OutgoingFriendRequests = nil
	s.Conversations = make(map[string]domain.ConversationSummary)
	s.ConversationOrder = nil
	s.MessagesByConv = make(map[string][]domain.MessageItem)
	s.CoveredRangesByConv = make(map[string][]imsync.SeqInterval)
	s.DeliveredSeqByConv = make(map[string]int64)
	s.ReadSeqByConv = make(map[string]int64)
	s.RevokesByServerID = make(map[string]domain.RevokeInfo)
	s.TypingByConv = make(map[string]domain.TypingIndicator)
	s.ConversationCursor = sdktypes.ConversationSyncCursor{}
	s.ControlEventCursor = 0
	s.loadFromPersister()
}

// ResetSession 清理当前账号的内存态，但保留磁盘上的用户隔离历史，供该账号下次登录恢复。
func (s *AppStore) ResetSession() {
	s.ConnectionStatus = domain.ConnectionStatusLoggedOut
	s.CurrentUserID = ""
	s.ActiveNav = domain.NavKeyChats
	s.ActiveConversation = ""
	s.Friends = nil
	s.IncomingFriendRequests = nil
	s.OutgoingFriendRequests = nil
	s.Groups = nil
	s.Conversations = make(map[string]domain.ConversationSummary)
	s.ConversationOrder = nil
	s.MessagesByConv = make(map[string][]domain.MessageItem)
	s.CoveredRangesByConv = make(map[string][]imsync.SeqInterval)
	s.DeliveredSeqByConv = make(map[string]int64)
	s.ReadSeqByConv = make(map[string]int64)
	s.RevokesByServerID = make(map[string]domain.RevokeInfo)
	s.TypingByConv = make(map[string]domain.TypingIndicator)
	s.Toast = domain.Toast{}
	s.ConversationCursor = sdktypes.ConversationSyncCursor{}
	s.ControlEventCursor = 0
	s.persister = nil
}

// loadFromPersister 从持久化存储完整导入会话、历史消息、覆盖区间与控制态快照。
func (s *AppStore) loadFromPersister() {
	if s.persister == nil {
		return
	}
	convs := s.persister.GetConversations()
	s.ConversationCursor = s.persister.GetConversationCursor()
	s.ControlEventCursor = s.persister.GetControlEventCursor()
	if cp, ok := s.persister.(ControlSnapshotPersister); ok {
		delivered, read, revokes := cp.GetControlSnapshots()
		for k, v := range delivered {
			s.DeliveredSeqByConv[k] = v
		}
		for k, v := range read {
			s.ReadSeqByConv[k] = v
		}
		for k, v := range revokes {
			s.RevokesByServerID[k] = v
		}
		for convID, records := range cp.GetAllMessages() {
			s.MessagesByConv[convID] = s.recordsToDomainItems(convID, records)
		}
	}
	if covp, ok := s.persister.(CoveragePersister); ok {
		for convID, ranges := range covp.GetAllCoveredRanges() {
			s.CoveredRangesByConv[convID] = imsync.NormalizeIntervals(ranges)
		}
	}
	for id, conv := range convs {
		s.Conversations[id] = domain.ConversationSummary{
			ConversationID:     conv.ConversationID,
			Title:              conv.Title,
			LastMessagePreview: conv.LastMessagePreview,
			LastMessageTime:    conv.LastMessageTime,
			UnreadCount:        conv.UnreadCount,
		}
		if _, loaded := s.MessagesByConv[id]; !loaded {
			if records := s.persister.GetMessages(id); len(records) > 0 {
				s.MessagesByConv[id] = s.recordsToDomainItems(id, records)
			}
		}
	}
	s.rebuildOrder()
}

func (s *AppStore) recordsToDomainItems(conversationID string, records []MessageRecord) []domain.MessageItem {
	items := make([]domain.MessageItem, 0, len(records))
	for _, rec := range records {
		item := domain.MessageItem{
			ID:              rec.ID,
			ConversationID:  firstNonEmpty(rec.ConversationID, conversationID),
			Sequence:        rec.Sequence,
			ClientMsgID:     rec.ClientMsgID,
			ServerMsgID:     rec.ServerMsgID,
			SenderID:        rec.SenderID,
			SenderLabel:     rec.SenderLabel,
			Content:         rec.Content,
			Self:            rec.Self,
			SendTime:        rec.SendTime,
			CreateTime:      rec.CreateTime,
			DeliveryState:   rec.DeliveryState,
			Revoked:         rec.Revoked,
			RevokedBy:       rec.RevokedBy,
			RevokedAt:       rec.RevokedAt,
			MutationVersion: rec.MutationVersion,
		}
		s.applyControlDecorations(conversationID, &item)
		items = append(items, item)
	}
	return items
}

func (s *AppStore) GetCoveredRanges(conversationID string) []imsync.SeqInterval {
	if ranges, ok := s.CoveredRangesByConv[conversationID]; ok {
		return append([]imsync.SeqInterval(nil), ranges...)
	}
	if covp, ok := s.persister.(CoveragePersister); ok {
		ranges := imsync.NormalizeIntervals(covp.GetCoveredRanges(conversationID))
		if len(ranges) > 0 {
			s.CoveredRangesByConv[conversationID] = ranges
			return append([]imsync.SeqInterval(nil), ranges...)
		}
	}
	return nil
}

func (s *AppStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if conversationID == "" {
		return nil
	}
	norm := imsync.NormalizeIntervals(ranges)
	if covp, ok := s.persister.(CoveragePersister); ok {
		if err := covp.SaveCoveredRanges(conversationID, norm); err != nil {
			return err
		}
	}
	if len(norm) == 0 {
		delete(s.CoveredRangesByConv, conversationID)
	} else {
		s.CoveredRangesByConv[conversationID] = norm
	}
	return nil
}

func (s *AppStore) SetConnectionStatus(status domain.ConnectionStatus) {
	s.ConnectionStatus = status
}

func (s *AppStore) SetCurrentUserID(userID string) {
	s.CurrentUserID = userID
}

func (s *AppStore) SetActiveNav(nav domain.NavKey) {
	s.ActiveNav = nav
}

func (s *AppStore) SetActiveConversation(conversationID string) {
	s.ActiveConversation = conversationID
}

func (s *AppStore) SetFriends(items []domain.FriendSummary) {
	s.Friends = append([]domain.FriendSummary(nil), items...)
}

func (s *AppStore) SetFriendRequests(incoming, outgoing []domain.FriendRequestSummary) {
	s.IncomingFriendRequests = append([]domain.FriendRequestSummary(nil), incoming...)
	s.OutgoingFriendRequests = append([]domain.FriendRequestSummary(nil), outgoing...)
}

func (s *AppStore) SetGroups(items []domain.GroupSummary) {
	s.Groups = append([]domain.GroupSummary(nil), items...)
}

func (s *AppStore) UpsertConversation(item domain.ConversationSummary) {
	s.Conversations[item.ConversationID] = item
	s.rebuildOrder()
	if s.persister != nil {
		s.persister.UpsertConversation(ConversationRecord{
			ConversationID:     item.ConversationID,
			Title:              item.Title,
			LastMessagePreview: item.LastMessagePreview,
			LastMessageTime:    item.LastMessageTime,
			UnreadCount:        item.UnreadCount,
		})
	}
}

func (s *AppStore) RemoveConversation(conversationID string) {
	delete(s.Conversations, conversationID)
	delete(s.MessagesByConv, conversationID)
	delete(s.CoveredRangesByConv, conversationID)
	delete(s.DeliveredSeqByConv, conversationID)
	delete(s.ReadSeqByConv, conversationID)
	delete(s.TypingByConv, conversationID)
	if s.ActiveConversation == conversationID {
		s.ActiveConversation = ""
	}
	s.rebuildOrder()
	if s.persister != nil {
		s.persister.DeleteConversation(conversationID)
	}
}

func (s *AppStore) SetMessages(conversationID string, items []domain.MessageItem) {
	existing := s.MessagesByConv[conversationID]
	for i := range items {
		if items[i].DeliveryState == "" {
			items[i].DeliveryState = s.deliveryStateFor(items[i], existing)
		}
		s.applyControlDecorations(conversationID, &items[i])
	}
	s.MessagesByConv[conversationID] = append([]domain.MessageItem(nil), items...)
	if s.persister != nil {
		s.persister.SetMessages(conversationID, domainItemsToRecords(items))
	}
}

func (s *AppStore) AppendMessage(conversationID string, item domain.MessageItem) {
	key := messageIdentity(item)
	if key != "" {
		for _, existing := range s.MessagesByConv[conversationID] {
			if messageIdentity(existing) == key {
				return
			}
		}
	}
	if item.ConversationID == "" {
		item.ConversationID = conversationID
	}
	s.applyControlDecorations(conversationID, &item)
	s.MessagesByConv[conversationID] = append(s.MessagesByConv[conversationID], item)
	if s.persister != nil {
		s.persister.AppendMessage(conversationID, domainItemToRecord(item))
	}
}

func (s *AppStore) UpdateSendAck(clientMsgID, serverMsgID string) {
	for conversationID, items := range s.MessagesByConv {
		for i := range items {
			if items[i].ClientMsgID != clientMsgID {
				continue
			}
			items[i].ServerMsgID = serverMsgID
			items[i].DeliveryState = string(sdktypes.MessageDeliveryBrokerAccepted)
			for j := range items {
				if j == i || items[j].ServerMsgID != serverMsgID {
					continue
				}
				items[i].Sequence = items[j].Sequence
				items[i].CreateTime = items[j].CreateTime
				items = append(items[:j], items[j+1:]...)
				break
			}
			s.SetMessages(conversationID, items)
			return
		}
	}
}

func (s *AppStore) UpdateDeliveredThrough(conversationID string, deliveredSeq int64) {
	if deliveredSeq <= 0 || conversationID == "" {
		return
	}
	if deliveredSeq > s.DeliveredSeqByConv[conversationID] {
		s.DeliveredSeqByConv[conversationID] = deliveredSeq
		if cp, ok := s.persister.(ControlSnapshotPersister); ok {
			_ = cp.SaveDeliveredSeq(conversationID, deliveredSeq)
		}
	}
	items := s.MessagesByConv[conversationID]
	changed := false
	for i := range items {
		if items[i].Self && items[i].Sequence > 0 && items[i].Sequence <= deliveredSeq &&
			items[i].DeliveryState != string(sdktypes.MessageDeliveryRead) {
			items[i].DeliveryState = string(sdktypes.MessageDeliveryDelivered)
			changed = true
		}
	}
	if changed {
		s.SetMessages(conversationID, items)
	}
}

func (s *AppStore) UpdateReadThrough(conversationID string, readSeq int64) {
	if readSeq <= 0 || conversationID == "" {
		return
	}
	if readSeq > s.ReadSeqByConv[conversationID] {
		s.ReadSeqByConv[conversationID] = readSeq
		if cp, ok := s.persister.(ControlSnapshotPersister); ok {
			_ = cp.SaveReadSeq(conversationID, readSeq)
		}
	}
	items := s.MessagesByConv[conversationID]
	changed := false
	for i := range items {
		if items[i].Self && items[i].Sequence > 0 && items[i].Sequence <= readSeq {
			items[i].DeliveryState = string(sdktypes.MessageDeliveryRead)
			changed = true
		}
	}
	if changed {
		s.SetMessages(conversationID, items)
	}
}

func (s *AppStore) ApplyRevoke(update sdktypes.RevokeUpdate) {
	if update.ServerMsgID == "" {
		return
	}
	existing, ok := s.RevokesByServerID[update.ServerMsgID]
	if ok && existing.MutationVersion > update.MutationVersion {
		return
	}
	info := domain.RevokeInfo{
		ServerMsgID: update.ServerMsgID, OperatorUserID: update.OperatorUserID,
		OperatorName: update.OperatorName, RevokedAt: update.RevokedAt,
		MutationVersion: update.MutationVersion,
	}
	s.RevokesByServerID[update.ServerMsgID] = info
	if cp, ok := s.persister.(ControlSnapshotPersister); ok {
		_ = cp.SaveRevoke(info)
	}
	items := s.MessagesByConv[update.ConversationID]
	for i := range items {
		if items[i].ServerMsgID == update.ServerMsgID {
			s.applyRevokeToItem(&items[i])
			s.SetMessages(update.ConversationID, items)
			return
		}
	}
}

// ApplyControlEventPage 原子持久化一整页控制事件快照与新游标；落盘失败时不提交内存快照也不推进游标。
func (s *AppStore) ApplyControlEventPage(
	nextCursor int64,
	reads []sdktypes.ReadUpdate,
	deliveries []sdktypes.DeliveryUpdate,
	revokes []sdktypes.RevokeUpdate,
) error {
	nextDelivered := make(map[string]int64)
	nextRead := make(map[string]int64)
	nextRevokes := make(map[string]domain.RevokeInfo)
	affectedConvs := make(map[string]struct{})

	for _, d := range deliveries {
		if d.ConversationID == "" || d.DeliveredSeq <= 0 {
			continue
		}
		cur := s.DeliveredSeqByConv[d.ConversationID]
		if v := nextDelivered[d.ConversationID]; v > cur {
			cur = v
		}
		if d.DeliveredSeq > cur {
			nextDelivered[d.ConversationID] = d.DeliveredSeq
			affectedConvs[d.ConversationID] = struct{}{}
		}
	}
	for _, r := range reads {
		if r.ConversationID == "" || r.ReadSeq <= 0 {
			continue
		}
		cur := s.ReadSeqByConv[r.ConversationID]
		if v := nextRead[r.ConversationID]; v > cur {
			cur = v
		}
		if r.ReadSeq > cur {
			nextRead[r.ConversationID] = r.ReadSeq
			affectedConvs[r.ConversationID] = struct{}{}
		}
	}
	for _, rv := range revokes {
		if rv.ServerMsgID == "" {
			continue
		}
		if existing, ok := s.RevokesByServerID[rv.ServerMsgID]; ok && existing.MutationVersion > rv.MutationVersion {
			continue
		}
		if staged, ok := nextRevokes[rv.ServerMsgID]; ok && staged.MutationVersion > rv.MutationVersion {
			continue
		}
		nextRevokes[rv.ServerMsgID] = domain.RevokeInfo{
			ServerMsgID:     rv.ServerMsgID,
			OperatorUserID:  rv.OperatorUserID,
			OperatorName:    rv.OperatorName,
			RevokedAt:       rv.RevokedAt,
			MutationVersion: rv.MutationVersion,
		}
		if rv.ConversationID != "" {
			affectedConvs[rv.ConversationID] = struct{}{}
		}
	}

	updatedDomainMsgs := make(map[string][]domain.MessageItem)
	updatedRecordMsgs := make(map[string][]MessageRecord)
	for convID := range affectedConvs {
		orig := s.MessagesByConv[convID]
		if len(orig) == 0 {
			continue
		}
		cloned := append([]domain.MessageItem(nil), orig...)
		changed := false
		delivSeq := s.DeliveredSeqByConv[convID]
		if v := nextDelivered[convID]; v > delivSeq {
			delivSeq = v
		}
		readSeq := s.ReadSeqByConv[convID]
		if v := nextRead[convID]; v > readSeq {
			readSeq = v
		}
		for i := range cloned {
			before := cloned[i]
			if cloned[i].Self && cloned[i].Sequence > 0 {
				if readSeq > 0 && cloned[i].Sequence <= readSeq {
					cloned[i].DeliveryState = string(sdktypes.MessageDeliveryRead)
				} else if delivSeq > 0 && cloned[i].Sequence <= delivSeq &&
					cloned[i].DeliveryState != string(sdktypes.MessageDeliveryRead) {
					cloned[i].DeliveryState = string(sdktypes.MessageDeliveryDelivered)
				}
			}
			if cloned[i].ServerMsgID != "" {
				if info, ok := nextRevokes[cloned[i].ServerMsgID]; ok && info.MutationVersion >= cloned[i].MutationVersion {
					cloned[i].Revoked = true
					cloned[i].RevokedBy = firstNonEmpty(info.OperatorName, info.OperatorUserID)
					cloned[i].RevokedAt = info.RevokedAt
					cloned[i].MutationVersion = info.MutationVersion
					cloned[i].Content = "[message revoked]"
				}
			}
			if cloned[i] != before {
				changed = true
			}
		}
		if changed {
			updatedDomainMsgs[convID] = cloned
			updatedRecordMsgs[convID] = domainItemsToRecords(cloned)
		}
	}

	if s.persister != nil {
		if cp, ok := s.persister.(ControlSnapshotPersister); ok {
			if err := cp.ApplyControlSnapshotAndCursor(nextCursor, nextDelivered, nextRead, nextRevokes, updatedRecordMsgs); err != nil {
				return err
			}
		} else {
			if err := s.persister.SetControlEventCursor(nextCursor); err != nil {
				return err
			}
			for convID, recs := range updatedRecordMsgs {
				s.persister.SetMessages(convID, recs)
			}
		}
	}

	// 持久化成功后再提交内存态快照与游标。
	for convID, seq := range nextDelivered {
		if seq > s.DeliveredSeqByConv[convID] {
			s.DeliveredSeqByConv[convID] = seq
		}
	}
	for convID, seq := range nextRead {
		if seq > s.ReadSeqByConv[convID] {
			s.ReadSeqByConv[convID] = seq
		}
	}
	for serverMsgID, info := range nextRevokes {
		s.RevokesByServerID[serverMsgID] = info
	}
	for convID, items := range updatedDomainMsgs {
		s.MessagesByConv[convID] = items
	}
	if nextCursor > s.ControlEventCursor {
		s.ControlEventCursor = nextCursor
	}
	return nil
}

func (s *AppStore) ApplyTyping(update sdktypes.TypingUpdate) {
	if update.ConversationID == "" || update.SenderID == "" {
		return
	}
	if update.Action == sdktypes.TypingActionStop || update.ExpiresAt <= time.Now().UnixMilli() {
		if current, ok := s.TypingByConv[update.ConversationID]; ok && current.SenderID == update.SenderID {
			delete(s.TypingByConv, update.ConversationID)
		}
		return
	}
	s.TypingByConv[update.ConversationID] = domain.TypingIndicator{
		SenderID: update.SenderID, SenderLabel: update.SenderID, ExpiresAt: update.ExpiresAt,
	}
}

func (s *AppStore) ExpireTyping(conversationID, senderID string, expiresAt int64) {
	current, ok := s.TypingByConv[conversationID]
	if ok && current.SenderID == senderID && current.ExpiresAt == expiresAt {
		delete(s.TypingByConv, conversationID)
	}
}

func (s *AppStore) ActiveTyping(conversationID string, now int64) (domain.TypingIndicator, bool) {
	indicator, ok := s.TypingByConv[conversationID]
	if !ok || indicator.ExpiresAt <= now {
		return domain.TypingIndicator{}, false
	}
	return indicator, true
}

func (s *AppStore) applyControlDecorations(conversationID string, item *domain.MessageItem) {
	if item == nil {
		return
	}
	if item.Self && item.Sequence > 0 {
		if s.ReadSeqByConv[conversationID] > 0 && item.Sequence <= s.ReadSeqByConv[conversationID] {
			item.DeliveryState = string(sdktypes.MessageDeliveryRead)
		} else if s.DeliveredSeqByConv[conversationID] > 0 && item.Sequence <= s.DeliveredSeqByConv[conversationID] &&
			item.DeliveryState != string(sdktypes.MessageDeliveryRead) {
			item.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
		}
	}
	s.applyRevokeToItem(item)
}

func (s *AppStore) applyRevokeToItem(item *domain.MessageItem) {
	if item == nil || item.ServerMsgID == "" {
		return
	}
	revoke, ok := s.RevokesByServerID[item.ServerMsgID]
	if !ok || revoke.MutationVersion < item.MutationVersion {
		return
	}
	item.Revoked = true
	item.RevokedBy = firstNonEmpty(revoke.OperatorName, revoke.OperatorUserID)
	item.RevokedAt = revoke.RevokedAt
	item.MutationVersion = revoke.MutationVersion
	item.Content = "[message revoked]"
}

func (s *AppStore) deliveryStateFor(item domain.MessageItem, existing []domain.MessageItem) string {
	for _, candidate := range existing {
		if (item.ServerMsgID != "" && candidate.ServerMsgID == item.ServerMsgID) ||
			(item.ClientMsgID != "" && candidate.ClientMsgID == item.ClientMsgID) {
			return candidate.DeliveryState
		}
	}
	return ""
}

func domainItemsToRecords(items []domain.MessageItem) []MessageRecord {
	records := make([]MessageRecord, len(items))
	for i, item := range items {
		records[i] = domainItemToRecord(item)
	}
	return records
}

func domainItemToRecord(item domain.MessageItem) MessageRecord {
	return MessageRecord{
		ID:              item.ID,
		ConversationID:  item.ConversationID,
		Sequence:        item.Sequence,
		ClientMsgID:     item.ClientMsgID,
		ServerMsgID:     item.ServerMsgID,
		SenderID:        item.SenderID,
		SenderLabel:     item.SenderLabel,
		Content:         item.Content,
		Self:            item.Self,
		SendTime:        item.SendTime,
		CreateTime:      item.CreateTime,
		DeliveryState:   item.DeliveryState,
		Revoked:         item.Revoked,
		RevokedBy:       item.RevokedBy,
		RevokedAt:       item.RevokedAt,
		MutationVersion: item.MutationVersion,
	}
}

func messageIdentity(item domain.MessageItem) string {
	if item.ServerMsgID != "" {
		return "server:" + item.ServerMsgID
	}
	if item.ClientMsgID != "" {
		return "client:" + item.ClientMsgID
	}
	if item.Sequence > 0 {
		return fmt.Sprintf("seq:%d", item.Sequence)
	}
	if item.ID != "" {
		return "id:" + item.ID
	}
	return ""
}

func (s *AppStore) SetConversationCursor(cursor sdktypes.ConversationSyncCursor) {
	s.ConversationCursor = cursor
	if s.persister != nil {
		s.persister.SetConversationCursor(cursor)
	}
}

func (s *AppStore) SetControlEventCursor(cursor int64) error {
	if cursor <= s.ControlEventCursor {
		return nil
	}
	if s.persister != nil {
		if err := s.persister.SetControlEventCursor(cursor); err != nil {
			return err
		}
	}
	s.ControlEventCursor = cursor
	return nil
}

func (s *AppStore) PushToast(kind domain.ToastKind, message string) {
	s.Toast = domain.Toast{
		Kind:    kind,
		Message: message,
		At:      time.Now(),
	}
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

func (s *AppStore) rebuildOrder() {
	order := make([]string, 0, len(s.Conversations))
	for conversationID := range s.Conversations {
		order = append(order, conversationID)
	}
	sort.Slice(order, func(i, j int) bool {
		return s.Conversations[order[i]].LastMessageTime > s.Conversations[order[j]].LastMessageTime
	})
	s.ConversationOrder = order
}

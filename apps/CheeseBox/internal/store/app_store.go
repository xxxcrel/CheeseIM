package store

import (
	"fmt"
	"sort"
	"strings"

	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// AppStore 仅承载 CheeseBox TUI 的展示投影与界面焦点状态，不持有持久化、游标或同步状态机。
// 所有消息与会话真相统一归属 sdks/go/engine 与其注入的持久化 Store。
type AppStore struct {
	ConnectionStatus       domain.ConnectionStatus
	CurrentUserID          string
	ActiveNav              domain.NavKey
	ActiveConversation     string
	Friends                []domain.FriendSummary
	IncomingFriendRequests []domain.FriendRequestSummary
	OutgoingFriendRequests []domain.FriendRequestSummary
	Groups                 []domain.GroupSummary
	Blacklist              []string
	UserReceiveOpt         int
	Conversations          map[string]domain.ConversationSummary
	ConversationOrder      []string
	MessagesByConv         map[string][]domain.MessageItem
	TypingByConv           map[string]domain.TypingIndicator
	Toast                  domain.Toast
}

// New 创建空 TUI 视图状态容器。
func New() *AppStore {
	return &AppStore{
		ConnectionStatus: domain.ConnectionStatusDisconnected,
		ActiveNav:        domain.NavKeyChats,
		Conversations:    make(map[string]domain.ConversationSummary),
		MessagesByConv:   make(map[string][]domain.MessageItem),
		TypingByConv:     make(map[string]domain.TypingIndicator),
	}
}

// ResetSession 清理当前账号的 UI 内存投影态；磁盘历史保留在用户隔离存储中。
func (s *AppStore) ResetSession() {
	s.ConnectionStatus = domain.ConnectionStatusLoggedOut
	s.CurrentUserID = ""
	s.ActiveNav = domain.NavKeyChats
	s.ActiveConversation = ""
	s.Friends = nil
	s.IncomingFriendRequests = nil
	s.OutgoingFriendRequests = nil
	s.Groups = nil
	s.Blacklist = nil
	s.UserReceiveOpt = 0
	s.Conversations = make(map[string]domain.ConversationSummary)
	s.ConversationOrder = nil
	s.MessagesByConv = make(map[string][]domain.MessageItem)
	s.TypingByConv = make(map[string]domain.TypingIndicator)
	s.Toast = domain.Toast{}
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
	if conv, ok := s.Conversations[conversationID]; ok {
		conv.UnreadCount = 0
		s.Conversations[conversationID] = conv
	}
}

func (s *AppStore) SetFriends(friends []domain.FriendSummary) {
	s.Friends = append([]domain.FriendSummary(nil), friends...)
}

func (s *AppStore) SetFriendRequests(incoming, outgoing []domain.FriendRequestSummary) {
	s.IncomingFriendRequests = append([]domain.FriendRequestSummary(nil), incoming...)
	s.OutgoingFriendRequests = append([]domain.FriendRequestSummary(nil), outgoing...)
}

func (s *AppStore) SetGroups(groups []domain.GroupSummary) {
	s.Groups = append([]domain.GroupSummary(nil), groups...)
}

func (s *AppStore) SetBlacklist(userIDs []string) {
	s.Blacklist = append([]string(nil), userIDs...)
	sort.Strings(s.Blacklist)
}

func (s *AppStore) SetUserReceiveOpt(opt int) {
	s.UserReceiveOpt = opt
}

// TotalUnread 汇总当前所有会话的未读消息总数。
func (s *AppStore) TotalUnread() int {
	total := 0
	for _, conv := range s.Conversations {
		if conv.UnreadCount > 0 {
			total += conv.UnreadCount
		}
	}
	return total
}

// SearchMessages 在指定会话的本地缓存消息中按关键字大小写不敏感匹配。
func (s *AppStore) SearchMessages(conversationID, keyword string) []domain.MessageItem {
	q := strings.ToLower(strings.TrimSpace(keyword))
	if q == "" {
		return s.MessagesByConv[conversationID]
	}
	items := s.MessagesByConv[conversationID]
	var matched []domain.MessageItem
	for _, item := range items {
		if strings.Contains(strings.ToLower(item.Content), q) ||
			strings.Contains(strings.ToLower(item.SenderLabel), q) ||
			strings.Contains(strings.ToLower(item.SenderID), q) {
			matched = append(matched, item)
		}
	}
	return matched
}

// ApplyRoster 将 engine.RosterSnapshot 投影到 TUI 视图状态。
func (s *AppStore) ApplyRoster(roster engine.RosterSnapshot) {
	friends := make([]domain.FriendSummary, 0, len(roster.Friends))
	for _, f := range roster.Friends {
		friends = append(friends, domain.FriendSummary{
			UserID:      f.UserID,
			DisplayName: firstNonEmptyStore(f.DisplayName, f.UserID),
			AvatarSeed:  f.AvatarURL,
		})
	}
	incoming := make([]domain.FriendRequestSummary, 0, len(roster.IncomingRequests))
	for _, req := range roster.IncomingRequests {
		incoming = append(incoming, domain.FriendRequestSummary{
			UserID:         req.FromUserID,
			RequestMessage: req.RequestMessage,
			Status:         int(req.Status),
			CreateTime:     req.CreateTime,
		})
	}
	outgoing := make([]domain.FriendRequestSummary, 0, len(roster.OutgoingRequests))
	for _, req := range roster.OutgoingRequests {
		outgoing = append(outgoing, domain.FriendRequestSummary{
			UserID:         req.ToUserID,
			RequestMessage: req.RequestMessage,
			Status:         int(req.Status),
			CreateTime:     req.CreateTime,
		})
	}
	groups := make([]domain.GroupSummary, 0, len(roster.Groups))
	for _, g := range roster.Groups {
		groups = append(groups, domain.GroupSummary{
			GroupID:   g.GroupID,
			GroupName: firstNonEmptyStore(g.GroupName, g.GroupID),
			FaceURL:   g.AvatarURL,
		})
	}
	s.SetFriends(friends)
	s.SetFriendRequests(incoming, outgoing)
	s.SetGroups(groups)
}

// ApplyConversations 用 engine 快照全量刷新会话列表投影，并按最新水位同步本地已缓存消息的送达/已读态。
func (s *AppStore) ApplyConversations(records []engine.ConversationRecord) {
	next := make(map[string]domain.ConversationSummary, len(records))
	for _, rec := range records {
		summary := toDomainConversationSummary(rec)
		next[rec.ConversationID] = summary
		s.reconcileViewMessagesWithWatermarks(summary)
	}
	s.Conversations = next
	s.sortConversationOrder()
}

// ApplyConversation 增量更新单个会话摘要投影，并联动推进该会话中本地缓存自发消息的送达/已读态。
func (s *AppStore) ApplyConversation(rec engine.ConversationRecord) {
	s.UpsertConversation(toDomainConversationSummary(rec))
}

func (s *AppStore) UpsertConversation(summary domain.ConversationSummary) {
	if summary.ConversationID == "" {
		return
	}
	if prev, ok := s.Conversations[summary.ConversationID]; ok {
		if summary.PeerDeliveredSeq < prev.PeerDeliveredSeq {
			summary.PeerDeliveredSeq = prev.PeerDeliveredSeq
		}
		if summary.PeerReadSeq < prev.PeerReadSeq {
			summary.PeerReadSeq = prev.PeerReadSeq
		}
	}
	s.Conversations[summary.ConversationID] = summary
	s.reconcileViewMessagesWithWatermarks(summary)
	s.sortConversationOrder()
}

func (s *AppStore) RemoveConversation(conversationID string) {
	delete(s.Conversations, conversationID)
	delete(s.MessagesByConv, conversationID)
	delete(s.TypingByConv, conversationID)
	if s.ActiveConversation == conversationID {
		s.ActiveConversation = ""
	}
	s.sortConversationOrder()
}

// ApplyMessages 用 engine 返回的权威消息列表刷新会话消息投影。
func (s *AppStore) ApplyMessages(conversationID string, records []engine.MessageRecord) {
	items := make([]domain.MessageItem, 0, len(records))
	for _, rec := range records {
		items = append(items, toDomainMessageItem(rec))
	}
	s.SetMessages(conversationID, items)
}

// UpsertMessages 将 engine 事件携带的增量消息合并到当前会话展示投影。
func (s *AppStore) UpsertMessages(conversationID string, records []engine.MessageRecord) {
	for _, rec := range records {
		s.AppendMessage(conversationID, toDomainMessageItem(rec))
	}
}

func (s *AppStore) SetMessages(conversationID string, items []domain.MessageItem) {
	copied := append([]domain.MessageItem(nil), items...)
	if conv, ok := s.Conversations[conversationID]; ok {
		applyWatermarksToViewItems(copied, conv.PeerDeliveredSeq, conv.PeerReadSeq)
	}
	s.MessagesByConv[conversationID] = copied
}

func (s *AppStore) AppendMessage(conversationID string, item domain.MessageItem) {
	if conv, ok := s.Conversations[conversationID]; ok {
		item = decorateViewItemWithWatermarks(item, conv.PeerDeliveredSeq, conv.PeerReadSeq)
	}
	existing := s.MessagesByConv[conversationID]
	for i := range existing {
		if matchesViewMessage(existing[i], item) {
			merged := mergeViewMessage(existing[i], item)
			if conv, ok := s.Conversations[conversationID]; ok {
				merged = decorateViewItemWithWatermarks(merged, conv.PeerDeliveredSeq, conv.PeerReadSeq)
			}
			existing[i] = merged
			sortViewMessages(existing)
			s.MessagesByConv[conversationID] = existing
			return
		}
	}
	existing = append(existing, item)
	sortViewMessages(existing)
	s.MessagesByConv[conversationID] = existing
}

func (s *AppStore) reconcileViewMessagesWithWatermarks(conv domain.ConversationSummary) {
	items := s.MessagesByConv[conv.ConversationID]
	if len(items) == 0 || (conv.PeerDeliveredSeq <= 0 && conv.PeerReadSeq <= 0) {
		return
	}
	applyWatermarksToViewItems(items, conv.PeerDeliveredSeq, conv.PeerReadSeq)
	s.MessagesByConv[conv.ConversationID] = items
}

func (s *AppStore) SetTyping(indicator engine.TypingIndicator) {
	if indicator.ConversationID == "" {
		return
	}
	s.TypingByConv[indicator.ConversationID] = domain.TypingIndicator{
		SenderID:    indicator.SenderID,
		SenderLabel: firstNonEmptyStore(indicator.SenderLabel, indicator.SenderID),
		ExpiresAt:   indicator.ExpiresAt,
	}
}

func (s *AppStore) ClearTyping(conversationID string) {
	delete(s.TypingByConv, conversationID)
}

func (s *AppStore) ActiveTyping(conversationID string, nowMillis int64) (domain.TypingIndicator, bool) {
	indicator, ok := s.TypingByConv[conversationID]
	if !ok || indicator.ExpiresAt <= nowMillis {
		return domain.TypingIndicator{}, false
	}
	return indicator, true
}

func (s *AppStore) PushToast(kind domain.ToastKind, message string) {
	s.Toast = domain.Toast{Kind: kind, Message: message}
}

// PushErrorToast 写入保留结构化错误元数据的错误提示，支持切换语言后按码重渲染。
func (s *AppStore) PushErrorToast(message string, meta domain.ErrorMeta) {
	copied := meta
	s.Toast = domain.Toast{
		Kind:    domain.ToastKindError,
		Message: message,
		Error:   &copied,
	}
}

func (s *AppStore) ClearToast() {
	s.Toast = domain.Toast{}
}

func (s *AppStore) sortConversationOrder() {
	order := make([]string, 0, len(s.Conversations))
	for id := range s.Conversations {
		order = append(order, id)
	}
	sort.Slice(order, func(i, j int) bool {
		left := s.Conversations[order[i]]
		right := s.Conversations[order[j]]
		if left.Pinned != right.Pinned {
			return left.Pinned
		}
		if left.LastMessageTime == right.LastMessageTime {
			return left.ConversationID < right.ConversationID
		}
		return left.LastMessageTime > right.LastMessageTime
	})
	s.ConversationOrder = order
}

func toDomainConversationSummary(rec engine.ConversationRecord) domain.ConversationSummary {
	kind := domain.ConversationKindDirect
	if sdktypes.ConversationKind(rec.Kind) == sdktypes.ConversationKindGroup {
		kind = domain.ConversationKindGroup
	}
	return domain.ConversationSummary{
		ConversationID:     rec.ConversationID,
		Title:              firstNonEmptyStore(rec.Title, rec.ConversationID),
		Subtitle:           rec.Subtitle,
		Kind:               kind,
		LastMessagePreview: rec.LastMessagePreview,
		LastMessageTime:    rec.LastMessageTime,
		UnreadCount:        rec.UnreadCount,
		Pinned:             rec.Pinned,
		NotNotify:          rec.NotNotify,
		ReceiveOpt:         rec.ReceiveOpt,
		PeerDeliveredSeq:   rec.PeerDeliveredSeq,
		PeerReadSeq:        rec.PeerReadSeq,
		SyncedMaxSeq:       rec.SyncedMaxSeq,
		ServerMaxSeq:       rec.ServerMaxSeq,
	}
}

func toDomainMessageItem(rec engine.MessageRecord) domain.MessageItem {
	return domain.MessageItem{
		ID:              rec.ID,
		ConversationID:  rec.ConversationID,
		Sequence:        rec.Sequence,
		ClientMsgID:     rec.ClientMsgID,
		ServerMsgID:     rec.ServerMsgID,
		SenderID:        rec.SenderID,
		SenderLabel:     firstNonEmptyStore(rec.SenderLabel, rec.SenderID),
		ContentType:     rec.ContentType,
		Content:         rec.Content,
		Self:            rec.Self,
		SendTime:        rec.SendTime,
		CreateTime:      rec.CreateTime,
		Status:          rec.Status,
		DeliveryState:   rec.DeliveryState,
		ErrorCode:       rec.ErrorCode,
		ErrorReason:     rec.ErrorReason,
		Revoked:         rec.Revoked,
		RevokedBy:       rec.RevokedBy,
		RevokedAt:       rec.RevokedAt,
		MutationVersion: rec.MutationVersion,
	}
}

func matchesViewMessage(existing, incoming domain.MessageItem) bool {
	if existing.ServerMsgID != "" && incoming.ServerMsgID != "" {
		return existing.ServerMsgID == incoming.ServerMsgID
	}
	if existing.ClientMsgID != "" && incoming.ClientMsgID != "" && existing.ClientMsgID == incoming.ClientMsgID {
		if existing.SenderID != "" && incoming.SenderID != "" {
			return existing.SenderID == incoming.SenderID
		}
		return existing.Self == incoming.Self
	}
	if existing.Sequence > 0 && incoming.Sequence > 0 && existing.Sequence == incoming.Sequence {
		return true
	}
	return viewMessageKey(existing) == viewMessageKey(incoming)
}

func mergeViewMessage(existing, incoming domain.MessageItem) domain.MessageItem {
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
	if incoming.ConversationID != "" {
		out.ConversationID = incoming.ConversationID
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
	if !preferExistingPayload && incoming.PreviewType != "" {
		out.PreviewType = incoming.PreviewType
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
		out.Content = incoming.Content
		out.RevokedBy = incoming.RevokedBy
		out.RevokedAt = incoming.RevokedAt
		out.MutationVersion = incoming.MutationVersion
	}
	return out
}

func applyWatermarksToViewItems(items []domain.MessageItem, peerDeliveredSeq, peerReadSeq int64) {
	for i := range items {
		items[i] = decorateViewItemWithWatermarks(items[i], peerDeliveredSeq, peerReadSeq)
	}
}

func decorateViewItemWithWatermarks(item domain.MessageItem, peerDeliveredSeq, peerReadSeq int64) domain.MessageItem {
	if !item.Self || item.Sequence <= 0 || item.DeliveryState == string(sdktypes.MessageDeliveryFailed) {
		return item
	}
	if peerReadSeq > 0 && item.Sequence <= peerReadSeq {
		item.DeliveryState = string(sdktypes.MessageDeliveryRead)
	} else if peerDeliveredSeq > 0 && item.Sequence <= peerDeliveredSeq &&
		item.DeliveryState != string(sdktypes.MessageDeliveryRead) {
		item.DeliveryState = string(sdktypes.MessageDeliveryDelivered)
	} else if item.DeliveryState == "sent" ||
		deliveryStateRank(item.DeliveryState) < deliveryStateRank(string(sdktypes.MessageDeliveryCommitted)) {
		item.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
	}
	return item
}

func viewMessageKey(item domain.MessageItem) string {
	if item.ServerMsgID != "" {
		return "server:" + item.ServerMsgID
	}
	if item.Sequence > 0 {
		return fmt.Sprintf("seq:%d", item.Sequence)
	}
	if item.ClientMsgID != "" {
		return "client:" + item.ClientMsgID
	}
	return "id:" + item.ID
}

func sortViewMessages(items []domain.MessageItem) {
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

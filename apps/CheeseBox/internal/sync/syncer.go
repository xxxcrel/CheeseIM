package sync

import (
	"context"
	"fmt"
	"sort"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// MessageStore 消息存储接口
type MessageStore interface {
	GetMessages(conversationID string) []sdktypes.Message
	SetMessages(conversationID string, msgs []sdktypes.Message)
}

// CoverageMessageStore 扩展覆盖区间持久化能力，供 SDK CatchUpRange 直接驱动多页补洞。
type CoverageMessageStore interface {
	MessageStore
	GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error)
	SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error
}

// Syncer 消息同步器，复用 SDK imsync.CatchUpRange 执行覆盖区间计算、多页补洞与历史加载。
type Syncer struct {
	store        MessageStore
	puller       Puller
	getMaxSeq    func(conversationID string) int64
	updateMaxSeq func(conversationID string, seq int64)
}

type RealtimeResult struct {
	ConversationID string
	Messages       []sdktypes.Message
	Repaired       bool
}

// RealtimeRecordResult 表示非阻塞本地写入实时消息后的结果与待异步补拉的 seq 缺口。
type RealtimeRecordResult struct {
	ConversationID string
	Messages       []sdktypes.Message
	GapBegin       int64
	GapEnd         int64
}

type Puller interface {
	PullMessages(ctx context.Context, ranges []sdktypes.SeqRange, limitPerConversation int64) ([]sdktypes.PulledConversationMessages, error)
}

// NewSyncer 创建同步器
func NewSyncer(store MessageStore, puller Puller, getMaxSeq func(conversationID string) int64, updateMaxSeq func(conversationID string, seq int64)) *Syncer {
	return &Syncer{
		store:        store,
		puller:       puller,
		getMaxSeq:    getMaxSeq,
		updateMaxSeq: updateMaxSeq,
	}
}

// RecordRealtime 仅执行本地消息合并与 [seq, seq] 覆盖标记，不触发网络请求，供 UI Update 循环无阻塞调用。
func (s *Syncer) RecordRealtime(conversationID string, message sdktypes.Message) RealtimeRecordResult {
	if conversationID == "" {
		conversationID = resolveConversationID(message)
	}
	if conversationID == "" {
		return RealtimeRecordResult{}
	}

	covered, supported := s.getCoveredRanges(conversationID)
	highestCovered := imsync.HighestCoveredEnd(covered)
	if !supported || highestCovered == 0 {
		// 仅当尚无显式覆盖记录但已有历史消息（兼容旧调用方直接 SetMessages）时，回退到本地已有消息最大 seq。
		if len(covered) == 0 {
			if localMax := currentMaxSeq(s.store.GetMessages(conversationID)); localMax > 0 {
				highestCovered = localMax
			}
		}
	}

	var gapBegin, gapEnd int64
	if message.Sequence > 0 && highestCovered > 0 && message.Sequence > highestCovered+1 {
		gapBegin = highestCovered + 1
		gapEnd = message.Sequence - 1
	}

	merged := mergeMessages(s.store.GetMessages(conversationID), []sdktypes.Message{message})
	s.store.SetMessages(conversationID, merged)

	if message.Sequence > 0 && supported {
		updated := imsync.MergeInterval(covered, message.Sequence, message.Sequence)
		if cs, ok := s.store.(CoverageMessageStore); ok {
			_ = cs.SaveCoveredRanges(conversationID, updated)
		}
		if s.updateMaxSeq != nil {
			if contiguous := imsync.ContiguousEndFrom(updated, 1); contiguous > 0 {
				s.updateMaxSeq(conversationID, contiguous)
			}
		}
	} else if message.Sequence > 0 && s.updateMaxSeq != nil && s.getMaxSeq != nil && message.Sequence > s.getMaxSeq(conversationID) {
		s.updateMaxSeq(conversationID, message.Sequence)
	}

	return RealtimeRecordResult{
		ConversationID: conversationID,
		Messages:       s.store.GetMessages(conversationID),
		GapBegin:       gapBegin,
		GapEnd:         gapEnd,
	}
}

// RepairGap 委托 SDK imsync.CatchUpRange 对指定缺口 [beginSeq, endSeq] 执行多页补拉与覆盖区间推进。
func (s *Syncer) RepairGap(ctx context.Context, conversationID string, beginSeq, endSeq int64) ([]sdktypes.Message, imsync.CatchUpResult, error) {
	if conversationID == "" || beginSeq <= 0 || beginSeq > endSeq {
		return s.store.GetMessages(conversationID), imsync.CatchUpResult{Completed: true}, nil
	}
	adapter := &syncerCatchUpAdapter{store: s.store}
	res, err := imsync.CatchUpRange(ctx, s.puller, adapter, conversationID, beginSeq, endSeq, imsync.DefaultCatchUpPageLimit)
	if s.updateMaxSeq != nil {
		if contiguous := imsync.ContiguousEndFrom(res.CoveredRanges, 1); contiguous > 0 {
			s.updateMaxSeq(conversationID, contiguous)
		}
	}
	if err != nil {
		return s.store.GetMessages(conversationID), res, fmt.Errorf("repair gap failed: %w", err)
	}
	return s.store.GetMessages(conversationID), res, nil
}

// HandleRealtime 处理实时消息并在存在缺口时补洞，返回合并后的当前会话消息。
func (s *Syncer) HandleRealtime(ctx context.Context, message sdktypes.Message) (RealtimeResult, error) {
	rec := s.RecordRealtime("", message)
	repaired := rec.GapBegin > 0 && rec.GapBegin <= rec.GapEnd
	if repaired {
		msgs, _, err := s.RepairGap(ctx, rec.ConversationID, rec.GapBegin, rec.GapEnd)
		if err != nil {
			return RealtimeResult{}, err
		}
		rec.Messages = msgs
	}
	return RealtimeResult{
		ConversationID: rec.ConversationID,
		Messages:       rec.Messages,
		Repaired:       repaired,
	}, nil
}

// OpenConversation 打开会话并按覆盖区间委托 SDK imsync.CatchUpRange 补齐目标窗口内全部未覆盖子区间。
func (s *Syncer) OpenConversation(ctx context.Context, conversationID string, limit int) ([]sdktypes.Message, error) {
	if limit <= 0 {
		limit = 50
	}
	covered, _ := s.getCoveredRanges(conversationID)
	localMessages := s.store.GetMessages(conversationID)
	targetMax := int64(0)
	if s.getMaxSeq != nil {
		targetMax = s.getMaxSeq(conversationID)
	}
	if highest := imsync.HighestCoveredEnd(covered); highest > targetMax {
		targetMax = highest
	}
	if localMax := currentMaxSeq(localMessages); localMax > targetMax {
		targetMax = localMax
	}

	if targetMax > 0 {
		beginSeq := targetMax - int64(limit) + 1
		if beginSeq < 1 {
			beginSeq = 1
		}
		adapter := &syncerCatchUpAdapter{store: s.store}
		res, err := imsync.CatchUpRange(ctx, s.puller, adapter, conversationID, beginSeq, targetMax, int64(limit))
		if s.updateMaxSeq != nil {
			if contiguous := imsync.ContiguousEndFrom(res.CoveredRanges, 1); contiguous > 0 {
				s.updateMaxSeq(conversationID, contiguous)
			}
		}
		if err != nil {
			return nil, fmt.Errorf("pull messages failed: %w", err)
		}
	}
	return s.store.GetMessages(conversationID), nil
}

func (s *Syncer) getCoveredRanges(conversationID string) ([]imsync.SeqInterval, bool) {
	cs, ok := s.store.(CoverageMessageStore)
	if !ok {
		return nil, false
	}
	ranges, err := cs.GetCoveredRanges(conversationID)
	if err != nil {
		return nil, true
	}
	return imsync.NormalizeIntervals(ranges), true
}

type syncerCatchUpAdapter struct {
	store MessageStore
}

func (a *syncerCatchUpAdapter) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	if cs, ok := a.store.(CoverageMessageStore); ok {
		return cs.GetCoveredRanges(conversationID)
	}
	return nil, nil
}

func (a *syncerCatchUpAdapter) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if cs, ok := a.store.(CoverageMessageStore); ok {
		return cs.SaveCoveredRanges(conversationID, ranges)
	}
	return nil
}

func (a *syncerCatchUpAdapter) UpsertPulledMessages(conversationID string, messages []sdktypes.Message) error {
	if len(messages) == 0 {
		return nil
	}
	existing := a.store.GetMessages(conversationID)
	merged := mergeMessages(existing, messages)
	a.store.SetMessages(conversationID, merged)
	return nil
}

func mergeMessages(existing []sdktypes.Message, incoming []sdktypes.Message) []sdktypes.Message {
	merged := make([]sdktypes.Message, 0, len(existing)+len(incoming))
	seen := make(map[string]struct{}, len(existing)+len(incoming))
	add := func(item sdktypes.Message) {
		key := messageKey(item)
		if _, ok := seen[key]; ok {
			return
		}
		seen[key] = struct{}{}
		merged = append(merged, item)
	}
	for _, item := range existing {
		add(item)
	}
	for _, item := range incoming {
		add(item)
	}
	sort.Slice(merged, func(i, j int) bool {
		if merged[i].Sequence == merged[j].Sequence {
			return merged[i].SendTime < merged[j].SendTime
		}
		return merged[i].Sequence < merged[j].Sequence
	})
	return merged
}

func messageKey(item sdktypes.Message) string {
	if item.ServerMsgID != "" {
		return "server:" + item.ServerMsgID
	}
	if item.Sequence > 0 {
		return fmt.Sprintf("seq:%d", item.Sequence)
	}
	return "client:" + item.ClientMsgID
}

func currentMaxSeq(items []sdktypes.Message) int64 {
	var maxSeq int64
	for _, item := range items {
		if item.Sequence > maxSeq {
			maxSeq = item.Sequence
		}
	}
	return maxSeq
}

func resolveConversationID(message sdktypes.Message) string {
	switch message.ChatType {
	case 2:
		if message.GroupID != "" {
			return "g:" + message.GroupID
		}
	case 1:
		if message.SenderID != "" && message.ReceiverID != "" {
			if message.SenderID <= message.ReceiverID {
				return "s:" + message.SenderID + ":" + message.ReceiverID
			}
			return "s:" + message.ReceiverID + ":" + message.SenderID
		}
	}
	return ""
}

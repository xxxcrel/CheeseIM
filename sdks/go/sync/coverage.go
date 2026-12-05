package imsync

import (
	"context"
	"errors"
	"fmt"
	"sort"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	// DefaultCatchUpPageLimit 单次补洞请求的默认拉取上限（不超过服务端 R12 的 200 硬上限）。
	DefaultCatchUpPageLimit int64 = 100
	// DefaultMaxCatchUpPages 单次 CatchUp 最多翻页次数，防止异常服务端导致无限循环。
	DefaultMaxCatchUpPages = 64
)

// ErrPullNoProgress 表示服务端返回未完成且未推进游标，调用方不得提前推进覆盖区间。
var ErrPullNoProgress = errors.New("imsync: pull page made no forward progress")

// SeqInterval 表示闭区间 [Start, End] 的已覆盖消息序列号范围。
type SeqInterval struct {
	Start int64 `json:"start"`
	End   int64 `json:"end"`
}

// RangePuller 抽象按 seq 区间拉取历史消息的最小传输契约。
type RangePuller interface {
	PullMessages(ctx context.Context, ranges []types.SeqRange, limitPerConversation int64) ([]types.PulledConversationMessages, error)
}

// CatchUpStore 抽象由上层注入的持久化覆盖区间与消息写入适配器。
type CatchUpStore interface {
	GetCoveredRanges(conversationID string) ([]SeqInterval, error)
	SaveCoveredRanges(conversationID string, ranges []SeqInterval) error
	UpsertPulledMessages(conversationID string, messages []types.Message) error
}

// CatchUpResult 描述一次区间补洞的真实推进结果与完成状态。
type CatchUpResult struct {
	Messages      []types.Message
	CoveredRanges []SeqInterval
	CoveredEndSeq int64
	Completed     bool
	PagesFetched  int
}

// NormalizeIntervals 过滤无效区间并按起点排序、合并重叠或相邻区间。
func NormalizeIntervals(intervals []SeqInterval) []SeqInterval {
	if len(intervals) == 0 {
		return nil
	}
	valid := make([]SeqInterval, 0, len(intervals))
	for _, iv := range intervals {
		if iv.Start <= 0 && iv.End <= 0 {
			continue
		}
		start, end := iv.Start, iv.End
		if start < 1 {
			start = 1
		}
		if end < start {
			continue
		}
		valid = append(valid, SeqInterval{Start: start, End: end})
	}
	if len(valid) == 0 {
		return nil
	}
	sort.Slice(valid, func(i, j int) bool {
		if valid[i].Start != valid[j].Start {
			return valid[i].Start < valid[j].Start
		}
		return valid[i].End < valid[j].End
	})
	merged := make([]SeqInterval, 0, len(valid))
	cur := valid[0]
	for _, next := range valid[1:] {
		if next.Start <= cur.End+1 {
			if next.End > cur.End {
				cur.End = next.End
			}
			continue
		}
		merged = append(merged, cur)
		cur = next
	}
	merged = append(merged, cur)
	return merged
}

// MergeInterval 将闭区间 [start, end] 合并入已覆盖区间集。
func MergeInterval(existing []SeqInterval, start, end int64) []SeqInterval {
	if end < start || end <= 0 {
		return NormalizeIntervals(existing)
	}
	if start < 1 {
		start = 1
	}
	next := make([]SeqInterval, 0, len(existing)+1)
	next = append(next, existing...)
	next = append(next, SeqInterval{Start: start, End: end})
	return NormalizeIntervals(next)
}

// MissingIntervals 计算目标闭区间 [beginSeq, endSeq] 中尚未被 covered 覆盖的子区间集合。
func MissingIntervals(covered []SeqInterval, beginSeq, endSeq int64) []SeqInterval {
	if endSeq <= 0 || beginSeq > endSeq {
		return nil
	}
	if beginSeq < 1 {
		beginSeq = 1
	}
	norm := NormalizeIntervals(covered)
	var missing []SeqInterval
	cursor := beginSeq
	for _, iv := range norm {
		if iv.End < cursor {
			continue
		}
		if iv.Start > endSeq {
			break
		}
		if iv.Start > cursor {
			missing = append(missing, SeqInterval{Start: cursor, End: iv.Start - 1})
		}
		if iv.End >= endSeq {
			return missing
		}
		cursor = iv.End + 1
	}
	if cursor <= endSeq {
		missing = append(missing, SeqInterval{Start: cursor, End: endSeq})
	}
	return missing
}

// HighestCoveredEnd 返回已覆盖区间集合中的最大右端点。
func HighestCoveredEnd(covered []SeqInterval) int64 {
	norm := NormalizeIntervals(covered)
	if len(norm) == 0 {
		return 0
	}
	return norm[len(norm)-1].End
}

// ContiguousEndFrom 返回从 startSeq 起连续覆盖到的最大序列号；若未覆盖 startSeq 则返回 0。
func ContiguousEndFrom(covered []SeqInterval, startSeq int64) int64 {
	if startSeq < 1 {
		startSeq = 1
	}
	for _, iv := range NormalizeIntervals(covered) {
		if iv.End < startSeq {
			continue
		}
		if iv.Start > startSeq {
			return 0
		}
		return iv.End
	}
	return 0
}

// CatchUpRange 对目标区间 [beginSeq, endSeq] 内所有未覆盖子区间执行有界多页拉取、持久化与覆盖游标推进。
// 仅在每页消息持久化成功后按服务端真实 EndSeq/Completed 推进覆盖区间，失败或未完成绝不提前推进。
func CatchUpRange(
	ctx context.Context,
	puller RangePuller,
	store CatchUpStore,
	conversationID string,
	beginSeq, endSeq, pageLimit int64,
) (CatchUpResult, error) {
	return CatchUpRangeWithBudget(ctx, puller, store, conversationID, beginSeq, endSeq, pageLimit, DefaultMaxCatchUpPages)
}

// CatchUpRangeWithBudget 支持显式限制最大翻页预算，便于慢网控制和确定性部分修复测试。
func CatchUpRangeWithBudget(
	ctx context.Context,
	puller RangePuller,
	store CatchUpStore,
	conversationID string,
	beginSeq, endSeq, pageLimit int64,
	maxPages int,
) (CatchUpResult, error) {
	if conversationID == "" {
		return CatchUpResult{}, fmt.Errorf("imsync: conversationID required")
	}
	if puller == nil {
		return CatchUpResult{}, fmt.Errorf("imsync: puller required")
	}
	if pageLimit <= 0 {
		pageLimit = DefaultCatchUpPageLimit
	}
	if maxPages <= 0 {
		maxPages = DefaultMaxCatchUpPages
	}
	var covered []SeqInterval
	if store != nil {
		var err error
		covered, err = store.GetCoveredRanges(conversationID)
		if err != nil {
			return CatchUpResult{}, err
		}
		covered = NormalizeIntervals(covered)
	}
	if endSeq <= 0 || beginSeq > endSeq {
		return CatchUpResult{
			CoveredRanges: covered,
			CoveredEndSeq: HighestCoveredEnd(covered),
			Completed:     true,
		}, nil
	}
	if beginSeq < 1 {
		beginSeq = 1
	}

	missing := MissingIntervals(covered, beginSeq, endSeq)
	if len(missing) == 0 {
		return CatchUpResult{
			CoveredRanges: covered,
			CoveredEndSeq: endSeq,
			Completed:     true,
		}, nil
	}

	result := CatchUpResult{
		CoveredRanges: covered,
		CoveredEndSeq: beginSeq - 1,
	}

	for _, gap := range missing {
		cursor := gap.Start
		for cursor <= gap.End {
			if result.PagesFetched >= maxPages {
				result.Completed = false
				return result, nil
			}
			pulledList, err := puller.PullMessages(ctx, []types.SeqRange{{
				ConversationID: conversationID,
				BeginSeq:       cursor,
				EndSeq:         gap.End,
			}}, pageLimit)
			if err != nil {
				result.Completed = false
				return result, err
			}
			result.PagesFetched++

			page, found := findPulledConversation(pulledList, conversationID)
			if !found {
				// 服务端未返回该会话条目但未报错：仅当未明确标记 incomplete 时视当前空洞区间完成。
				covered = MergeInterval(covered, cursor, gap.End)
				if store != nil {
					if err := store.SaveCoveredRanges(conversationID, covered); err != nil {
						return result, err
					}
				}
				result.CoveredRanges = covered
				result.CoveredEndSeq = gap.End
				break
			}

			if len(page.Messages) > 0 {
				if store != nil {
					if err := store.UpsertPulledMessages(conversationID, page.Messages); err != nil {
						return result, err
					}
				}
				result.Messages = append(result.Messages, page.Messages...)
			}

			maxMsgSeq := maxMessageSeq(page.Messages)
			pageEnd := page.EndSeq
			if maxMsgSeq > pageEnd {
				pageEnd = maxMsgSeq
			}
			if page.Completed {
				// 合法空洞或尾页完成时，覆盖游标推进至当前请求右边界 gap.End。
				if gap.End > pageEnd {
					pageEnd = gap.End
				}
			}

			if pageEnd < cursor {
				if page.Completed {
					pageEnd = gap.End
				} else {
					result.Completed = false
					return result, ErrPullNoProgress
				}
			}
			if pageEnd > gap.End {
				pageEnd = gap.End
			}

			covered = MergeInterval(covered, cursor, pageEnd)
			if store != nil {
				if err := store.SaveCoveredRanges(conversationID, covered); err != nil {
					return result, err
				}
			}
			result.CoveredRanges = covered
			result.CoveredEndSeq = pageEnd

			if page.Completed || pageEnd >= gap.End {
				break
			}
			cursor = pageEnd + 1
		}
	}

	result.Completed = len(MissingIntervals(covered, beginSeq, endSeq)) == 0
	return result, nil
}

func findPulledConversation(items []types.PulledConversationMessages, conversationID string) (types.PulledConversationMessages, bool) {
	for _, item := range items {
		if item.ConversationID == conversationID {
			return item, true
		}
	}
	return types.PulledConversationMessages{}, false
}

func maxMessageSeq(messages []types.Message) int64 {
	var maxSeq int64
	for _, msg := range messages {
		if msg.Sequence > maxSeq {
			maxSeq = msg.Sequence
		}
	}
	return maxSeq
}

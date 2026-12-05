package imsync

import (
	"context"
	"errors"
	"reflect"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

type memoryCatchUpStore struct {
	covered map[string][]SeqInterval
	msgs    map[string]map[int64]types.Message
	saveErr error
}

func newMemoryCatchUpStore() *memoryCatchUpStore {
	return &memoryCatchUpStore{
		covered: make(map[string][]SeqInterval),
		msgs:    make(map[string]map[int64]types.Message),
	}
}

func (s *memoryCatchUpStore) GetCoveredRanges(conversationID string) ([]SeqInterval, error) {
	return append([]SeqInterval(nil), s.covered[conversationID]...), nil
}

func (s *memoryCatchUpStore) SaveCoveredRanges(conversationID string, ranges []SeqInterval) error {
	if s.saveErr != nil {
		return s.saveErr
	}
	s.covered[conversationID] = NormalizeIntervals(ranges)
	return nil
}

func (s *memoryCatchUpStore) UpsertPulledMessages(conversationID string, messages []types.Message) error {
	if s.msgs[conversationID] == nil {
		s.msgs[conversationID] = make(map[int64]types.Message)
	}
	for _, m := range messages {
		s.msgs[conversationID][m.Sequence] = m
	}
	return nil
}

type funcPuller func(ctx context.Context, ranges []types.SeqRange, limit int64) ([]types.PulledConversationMessages, error)

func (f funcPuller) PullMessages(ctx context.Context, ranges []types.SeqRange, limit int64) ([]types.PulledConversationMessages, error) {
	return f(ctx, ranges, limit)
}

func TestCoverageIntervalAlgebra(t *testing.T) {
	merged := NormalizeIntervals([]SeqInterval{
		{Start: 10, End: 20},
		{Start: 1, End: 5},
		{Start: 6, End: 11},
		{Start: 30, End: 30},
	})
	want := []SeqInterval{{Start: 1, End: 20}, {Start: 30, End: 30}}
	if !reflect.DeepEqual(merged, want) {
		t.Fatalf("NormalizeIntervals = %+v, want %+v", merged, want)
	}

	missing := MissingIntervals([]SeqInterval{{Start: 101, End: 101}}, 1, 101)
	wantMissing := []SeqInterval{{Start: 1, End: 100}}
	if !reflect.DeepEqual(missing, wantMissing) {
		t.Fatalf("MissingIntervals = %+v, want %+v", missing, wantMissing)
	}

	if got := ContiguousEndFrom([]SeqInterval{{Start: 50, End: 101}}, 1); got != 0 {
		t.Fatalf("ContiguousEndFrom(uncovered prefix) = %d, want 0", got)
	}
	if got := ContiguousEndFrom([]SeqInterval{{Start: 1, End: 50}, {Start: 60, End: 100}}, 1); got != 50 {
		t.Fatalf("ContiguousEndFrom = %d, want 50", got)
	}
}

func TestCatchUpRangeMultiPageAndLegalSeqHoles(t *testing.T) {
	store := newMemoryCatchUpStore()
	// 模拟实时消息 seq=101 先到，仅覆盖 [101,101]，历史 1..100 仍缺失。
	_ = store.SaveCoveredRanges("s:u1:u2", []SeqInterval{{Start: 101, End: 101}})

	// 模拟分页拉取：每次最多推进 40，且 seq=50..59 是服务端合法空洞（例如撤回清理/过期删除）。
	var calls []types.SeqRange
	puller := funcPuller(func(_ context.Context, ranges []types.SeqRange, limit int64) ([]types.PulledConversationMessages, error) {
		r := ranges[0]
		calls = append(calls, r)
		pageEnd := r.BeginSeq + limit - 1
		completed := false
		if pageEnd >= r.EndSeq {
			pageEnd = r.EndSeq
			completed = true
		}
		var msgs []types.Message
		for seq := r.BeginSeq; seq <= pageEnd; seq++ {
			if seq >= 50 && seq <= 59 {
				continue // 合法 seq 空洞
			}
			msgs = append(msgs, types.Message{Sequence: seq, ServerMsgID: "m"})
		}
		return []types.PulledConversationMessages{{
			ConversationID: r.ConversationID,
			EndSeq:         pageEnd,
			Completed:      completed,
			Messages:       msgs,
		}}, nil
	})

	res, err := CatchUpRange(context.Background(), puller, store, "s:u1:u2", 1, 101, 40)
	if err != nil {
		t.Fatalf("CatchUpRange() error = %v", err)
	}
	if !res.Completed || res.PagesFetched != 3 {
		t.Fatalf("CatchUpResult = %+v, want Completed=true PagesFetched=3", res)
	}
	wantCovered := []SeqInterval{{Start: 1, End: 101}}
	if !reflect.DeepEqual(store.covered["s:u1:u2"], wantCovered) {
		t.Fatalf("covered = %+v, want %+v", store.covered["s:u1:u2"], wantCovered)
	}
	if len(store.msgs["s:u1:u2"]) != 90 {
		t.Fatalf("persisted messages = %d, want 90 (1..100 minus 10 legal holes)", len(store.msgs["s:u1:u2"]))
	}
}

func TestCatchUpRangePartialFailureDoesNotAdvanceUncoveredCursor(t *testing.T) {
	store := newMemoryCatchUpStore()
	_ = store.SaveCoveredRanges("s:u1:u2", []SeqInterval{{Start: 101, End: 101}})

	page := 0
	puller := funcPuller(func(_ context.Context, ranges []types.SeqRange, _ int64) ([]types.PulledConversationMessages, error) {
		page++
		r := ranges[0]
		if page == 1 {
			return []types.PulledConversationMessages{{
				ConversationID: r.ConversationID,
				EndSeq:         30,
				Completed:      false,
				Messages:       []types.Message{{Sequence: 1}, {Sequence: 30}},
			}}, nil
		}
		return nil, errors.New("network timeout")
	})

	res, err := CatchUpRange(context.Background(), puller, store, "s:u1:u2", 1, 101, 30)
	if err == nil {
		t.Fatal("CatchUpRange() error = nil, want network timeout")
	}
	if res.Completed {
		t.Fatal("Completed = true on failed catch-up, want false")
	}
	// 只应覆盖第一页成功落盘的 [1,30] 和已有的 [101,101]，绝不能覆盖 [31,100]。
	wantCovered := []SeqInterval{{Start: 1, End: 30}, {Start: 101, End: 101}}
	if !reflect.DeepEqual(store.covered["s:u1:u2"], wantCovered) {
		t.Fatalf("covered after partial failure = %+v, want %+v", store.covered["s:u1:u2"], wantCovered)
	}
	if missing := MissingIntervals(store.covered["s:u1:u2"], 1, 101); !reflect.DeepEqual(missing, []SeqInterval{{Start: 31, End: 100}}) {
		t.Fatalf("remaining missing = %+v, want [31..100]", missing)
	}
}

func TestCatchUpRangeNoProgressReturnsErrorWithoutAdvancing(t *testing.T) {
	store := newMemoryCatchUpStore()
	puller := funcPuller(func(_ context.Context, ranges []types.SeqRange, _ int64) ([]types.PulledConversationMessages, error) {
		return []types.PulledConversationMessages{{
			ConversationID: ranges[0].ConversationID,
			EndSeq:         0,
			Completed:      false,
		}}, nil
	})
	_, err := CatchUpRange(context.Background(), puller, store, "s:u1:u2", 1, 50, 20)
	if !errors.Is(err, ErrPullNoProgress) {
		t.Fatalf("error = %v, want ErrPullNoProgress", err)
	}
	if len(store.covered["s:u1:u2"]) != 0 {
		t.Fatalf("covered = %+v, want empty on no progress", store.covered["s:u1:u2"])
	}
}

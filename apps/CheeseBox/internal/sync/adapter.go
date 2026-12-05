package sync

import (
	"context"
	stdsync "sync"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type SDKClient interface {
	PullMessages(ctx context.Context, ranges []sdktypes.SeqRange, limitPerConversation int64) ([]sdktypes.PulledConversationMessages, error)
}

// SDKPuller SDK 拉取器适配器
type SDKPuller struct {
	client SDKClient
}

func NewSDKPuller(client SDKClient) *SDKPuller {
	return &SDKPuller{client: client}
}

func (p *SDKPuller) PullMessages(ctx context.Context, ranges []sdktypes.SeqRange, limitPerConversation int64) ([]sdktypes.PulledConversationMessages, error) {
	return p.client.PullMessages(ctx, ranges, limitPerConversation)
}

// MemoryStore 线程安全的内存消息与覆盖区间存储，可挂载可选覆盖区间持久化钩子。
type MemoryStore struct {
	mu             stdsync.RWMutex
	messagesByConv map[string][]sdktypes.Message
	coveredByConv  map[string][]imsync.SeqInterval
	onSaveCovered  func(conversationID string, ranges []imsync.SeqInterval) error
}

func NewMemoryStore() *MemoryStore {
	return &MemoryStore{
		messagesByConv: make(map[string][]sdktypes.Message),
		coveredByConv:  make(map[string][]imsync.SeqInterval),
	}
}

// SetCoveragePersistHook 绑定覆盖区间持久化回调，使同步器推进的覆盖区间同步写入本地存储。
func (s *MemoryStore) SetCoveragePersistHook(fn func(conversationID string, ranges []imsync.SeqInterval) error) {
	s.mu.Lock()
	s.onSaveCovered = fn
	s.mu.Unlock()
}

// Seed 从本地持久化历史预热内存消息与覆盖区间。
func (s *MemoryStore) Seed(conversationID string, msgs []sdktypes.Message, covered []imsync.SeqInterval) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(msgs) > 0 {
		s.messagesByConv[conversationID] = append([]sdktypes.Message(nil), msgs...)
	}
	if len(covered) > 0 {
		s.coveredByConv[conversationID] = imsync.NormalizeIntervals(covered)
	}
}

func (s *MemoryStore) GetMessages(conversationID string) []sdktypes.Message {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return append([]sdktypes.Message(nil), s.messagesByConv[conversationID]...)
}

func (s *MemoryStore) SetMessages(conversationID string, msgs []sdktypes.Message) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.messagesByConv[conversationID] = append([]sdktypes.Message(nil), msgs...)
}

func (s *MemoryStore) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return append([]imsync.SeqInterval(nil), s.coveredByConv[conversationID]...), nil
}

func (s *MemoryStore) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	norm := imsync.NormalizeIntervals(ranges)
	s.mu.Lock()
	hook := s.onSaveCovered
	s.mu.Unlock()
	if hook != nil {
		if err := hook(conversationID, norm); err != nil {
			return err
		}
	}
	s.mu.Lock()
	if len(norm) == 0 {
		delete(s.coveredByConv, conversationID)
	} else {
		s.coveredByConv[conversationID] = norm
	}
	s.mu.Unlock()
	return nil
}

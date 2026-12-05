package service

import (
	"context"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// RosterService 暴露好友、好友申请与群列表管理能力给前端。
type RosterService struct {
	rt *DeskRuntime
}

// NewRosterService 创建社交关系 Wails Service。
func NewRosterService(rt *DeskRuntime) *RosterService {
	return &RosterService{rt: rt}
}

func (s *RosterService) GetRoster() engine.RosterSnapshot {
	return s.rt.Engine().Roster()
}

func (s *RosterService) RefreshRoster() (engine.RosterSnapshot, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return s.rt.Engine().RefreshRoster(ctx)
}

func (s *RosterService) AddFriend(friendUserID, message string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().AddFriend(ctx, friendUserID, message)
}

func (s *RosterService) AcceptFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().AcceptFriendRequest(ctx, friendUserID)
}

func (s *RosterService) RejectFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().RejectFriendRequest(ctx, friendUserID)
}

func (s *RosterService) CancelFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().CancelFriendRequest(ctx, friendUserID)
}

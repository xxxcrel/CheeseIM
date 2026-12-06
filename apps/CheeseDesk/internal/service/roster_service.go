package service

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// RosterService 暴露好友、好友申请、黑名单与群组管理能力给前端。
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

// ListBlacklist 查询当前用户的黑名单 ID 列表。
func (s *RosterService) ListBlacklist() ([]string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().ListBlacklist(ctx)
}

// BlockUser 将目标用户加入黑名单。
func (s *RosterService) BlockUser(targetUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().BlockUser(ctx, targetUserID)
}

// UnblockUser 将目标用户移出黑名单。
func (s *RosterService) UnblockUser(targetUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().UnblockUser(ctx, targetUserID)
}

// CreateGroup 模拟业务后端建群并拉取最新群列表与会话。
func (s *RosterService) CreateGroup(groupName string, memberUserIDs []string) (bizauth.CreatedGroup, error) {
	userID := s.rt.Engine().Session().UserID
	if userID == "" {
		return bizauth.CreatedGroup{}, fmt.Errorf("未登录")
	}
	cfg := s.rt.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	created, err := s.rt.MockBackend().CreateGroup(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, userID, groupName, memberUserIDs)
	if err != nil {
		return bizauth.CreatedGroup{}, err
	}
	_, _ = s.rt.Engine().RefreshRoster(ctx)
	return created, nil
}

// AddGroupMembers 模拟业务后端邀请新成员入群。
func (s *RosterService) AddGroupMembers(groupID string, userIDs []string) error {
	cfg := s.rt.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := s.rt.MockBackend().AddGroupMembers(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, groupID, userIDs); err != nil {
		return err
	}
	_, _ = s.rt.Engine().RefreshRoster(ctx)
	return nil
}

// RemoveGroupMembers 模拟业务后端移除群成员。
func (s *RosterService) RemoveGroupMembers(groupID string, userIDs []string) error {
	cfg := s.rt.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := s.rt.MockBackend().RemoveGroupMembers(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, groupID, userIDs); err != nil {
		return err
	}
	_, _ = s.rt.Engine().RefreshRoster(ctx)
	return nil
}

// DismissGroup 模拟业务后端解散群组。
func (s *RosterService) DismissGroup(groupID string) error {
	gid := strings.TrimSpace(groupID)
	cfg := s.rt.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := s.rt.MockBackend().DismissGroup(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, gid); err != nil {
		return err
	}
	_ = s.rt.Engine().DeleteConversation(ctx, "g:"+gid)
	_, _ = s.rt.Engine().RefreshRoster(ctx)
	return nil
}

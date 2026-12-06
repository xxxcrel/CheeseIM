package service

import (
	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// RosterService 暴露好友、好友申请、黑名单与群组管理能力给 Wails 前端。
type RosterService struct {
	rt *DeskRuntime
}

// NewRosterService 创建社交关系 Wails Service。
func NewRosterService(rt *DeskRuntime) *RosterService {
	return &RosterService{rt: rt}
}

func (s *RosterService) GetRoster() engine.RosterSnapshot {
	return s.rt.Core().GetRoster()
}

func (s *RosterService) RefreshRoster() (engine.RosterSnapshot, error) {
	return s.rt.Core().RefreshRoster()
}

func (s *RosterService) AddFriend(friendUserID, message string) error {
	return s.rt.Core().AddFriend(friendUserID, message)
}

func (s *RosterService) AcceptFriendRequest(friendUserID string) error {
	return s.rt.Core().AcceptFriendRequest(friendUserID)
}

func (s *RosterService) RejectFriendRequest(friendUserID string) error {
	return s.rt.Core().RejectFriendRequest(friendUserID)
}

func (s *RosterService) CancelFriendRequest(friendUserID string) error {
	return s.rt.Core().CancelFriendRequest(friendUserID)
}

func (s *RosterService) ListBlacklist() ([]string, error) {
	return s.rt.Core().ListBlacklist()
}

func (s *RosterService) BlockUser(targetUserID string) error {
	return s.rt.Core().BlockUser(targetUserID)
}

func (s *RosterService) UnblockUser(targetUserID string) error {
	return s.rt.Core().UnblockUser(targetUserID)
}

func (s *RosterService) CreateGroup(groupName string, memberUserIDs []string) (bizauth.CreatedGroup, error) {
	return s.rt.Core().CreateGroup(groupName, memberUserIDs)
}

func (s *RosterService) AddGroupMembers(groupID string, userIDs []string) error {
	return s.rt.Core().AddGroupMembers(groupID, userIDs)
}

func (s *RosterService) RemoveGroupMembers(groupID string, userIDs []string) error {
	return s.rt.Core().RemoveGroupMembers(groupID, userIDs)
}

func (s *RosterService) DismissGroup(groupID string) error {
	return s.rt.Core().DismissGroup(groupID)
}

package service

import (
	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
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

func (s *RosterService) GetGroupDetail(groupID string) (sdktypes.GroupDetail, error) {
	return s.rt.Core().GetGroupDetail(groupID)
}

func (s *RosterService) ListGroupMembers(groupID string) ([]sdktypes.GroupMember, error) {
	return s.rt.Core().ListGroupMembers(groupID)
}

func (s *RosterService) UpdateGroupInfo(groupID string, input sdktypes.GroupInfoUpdateInput) (sdktypes.GroupDetail, error) {
	return s.rt.Core().UpdateGroupInfo(groupID, input)
}

func (s *RosterService) LeaveGroup(groupID string) error {
	return s.rt.Core().LeaveGroup(groupID)
}

func (s *RosterService) SetGroupMemberRole(groupID, userID string, roleLevel int) error {
	return s.rt.Core().SetGroupMemberRole(groupID, userID, roleLevel)
}

func (s *RosterService) MuteGroupMember(groupID, userID string, muteSeconds int64) error {
	return s.rt.Core().MuteGroupMember(groupID, userID, muteSeconds)
}

func (s *RosterService) TransferGroupOwner(groupID, newOwnerUserID string) error {
	return s.rt.Core().TransferGroupOwner(groupID, newOwnerUserID)
}

func (s *RosterService) UpdateMyGroupNickname(groupID, nickname string) error {
	return s.rt.Core().UpdateMyGroupNickname(groupID, nickname)
}

func (s *RosterService) RenameGroupBot(groupID, botUserID, displayName string) error {
	return s.rt.Core().RenameGroupBot(groupID, botUserID, displayName)
}

func (s *RosterService) DeleteGroupBot(groupID, botUserID string) error {
	return s.rt.Core().DeleteGroupBot(groupID, botUserID)
}

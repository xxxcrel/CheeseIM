package engine

import (
	"context"
	"fmt"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type groupProfileCapableClient interface {
	ListOnlineDevices(ctx context.Context) ([]sdktypes.OnlineDevice, error)
	GetMyProfile(ctx context.Context) (sdktypes.UserProfile, error)
	UpdateMyProfile(ctx context.Context, input sdktypes.UpdateUserProfileInput) (sdktypes.UserProfile, error)
	CreateGroup(ctx context.Context, groupName string, memberUserIDs []string) (sdktypes.GroupDetail, error)
	GetGroupDetail(ctx context.Context, groupID string) (sdktypes.GroupDetail, error)
	UpdateGroupInfo(ctx context.Context, groupID string, input sdktypes.GroupInfoUpdateInput) (sdktypes.GroupDetail, error)
	ListGroupMembers(ctx context.Context, groupID string) ([]sdktypes.GroupMember, error)
	InviteGroupMembers(ctx context.Context, groupID string, userIDs []string) error
	RemoveGroupMembers(ctx context.Context, groupID string, userIDs []string) error
	LeaveGroup(ctx context.Context, groupID string) error
	DismissGroup(ctx context.Context, groupID string) error
	UpdateGroupMemberRole(ctx context.Context, groupID, userID string, roleLevel int) error
	MuteGroupMember(ctx context.Context, groupID, userID string, muteSeconds int64) error
	TransferGroupOwner(ctx context.Context, groupID, newOwnerUserID string) error
	UpdateMyGroupNickname(ctx context.Context, groupID, nickname string) error
	UpdateGroupMemberNickname(ctx context.Context, groupID, userID, nickname string) error
	UpdateMyBotDisplayName(ctx context.Context, botUserID, displayName string) error
	DeleteMyBot(ctx context.Context, botUserID string) error
}

func (e *Engine) groupProfileClient() (groupProfileCapableClient, error) {
	if e.Session().UserID == "" {
		return nil, ErrNotLoggedIn
	}
	c, ok := e.sdk.(groupProfileCapableClient)
	if !ok {
		return nil, fmt.Errorf("engine: group/profile operations not supported by sdk client")
	}
	return c, nil
}

func (e *Engine) ListOnlineDevices(ctx context.Context) ([]sdktypes.OnlineDevice, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return nil, err
	}
	return c.ListOnlineDevices(ctx)
}

func (e *Engine) GetMyProfile(ctx context.Context) (sdktypes.UserProfile, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return sdktypes.UserProfile{}, err
	}
	return c.GetMyProfile(ctx)
}

func (e *Engine) UpdateMyProfile(ctx context.Context, input sdktypes.UpdateUserProfileInput) (sdktypes.UserProfile, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return sdktypes.UserProfile{}, err
	}
	return c.UpdateMyProfile(ctx, input)
}

func (e *Engine) CreateGroup(ctx context.Context, groupName string, memberUserIDs []string) (sdktypes.GroupDetail, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	return c.CreateGroup(ctx, groupName, memberUserIDs)
}

func (e *Engine) GetGroupDetail(ctx context.Context, groupID string) (sdktypes.GroupDetail, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	detail, err := c.GetGroupDetail(ctx, groupID)
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	e.applyGroupDisplayName(detail.GroupID, detail.GroupName)
	return detail, nil
}

func (e *Engine) UpdateGroupInfo(ctx context.Context, groupID string, input sdktypes.GroupInfoUpdateInput) (sdktypes.GroupDetail, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	detail, err := c.UpdateGroupInfo(ctx, groupID, input)
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	e.applyGroupDisplayName(detail.GroupID, detail.GroupName)
	return detail, nil
}

func (e *Engine) ListGroupMembers(ctx context.Context, groupID string) ([]sdktypes.GroupMember, error) {
	c, err := e.groupProfileClient()
	if err != nil {
		return nil, err
	}
	return c.ListGroupMembers(ctx, groupID)
}

func (e *Engine) InviteGroupMembers(ctx context.Context, groupID string, userIDs []string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.InviteGroupMembers(ctx, groupID, userIDs)
}

func (e *Engine) RemoveGroupMembers(ctx context.Context, groupID string, userIDs []string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.RemoveGroupMembers(ctx, groupID, userIDs)
}

func (e *Engine) LeaveGroup(ctx context.Context, groupID string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.LeaveGroup(ctx, groupID)
}

func (e *Engine) DismissGroup(ctx context.Context, groupID string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.DismissGroup(ctx, groupID)
}

func (e *Engine) UpdateGroupMemberRole(ctx context.Context, groupID, userID string, roleLevel int) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.UpdateGroupMemberRole(ctx, groupID, userID, roleLevel)
}

func (e *Engine) MuteGroupMember(ctx context.Context, groupID, userID string, muteSeconds int64) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.MuteGroupMember(ctx, groupID, userID, muteSeconds)
}

func (e *Engine) TransferGroupOwner(ctx context.Context, groupID, newOwnerUserID string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.TransferGroupOwner(ctx, groupID, newOwnerUserID)
}

func (e *Engine) UpdateMyGroupNickname(ctx context.Context, groupID, nickname string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.UpdateMyGroupNickname(ctx, groupID, nickname)
}

func (e *Engine) UpdateGroupMemberNickname(ctx context.Context, groupID, userID, nickname string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.UpdateGroupMemberNickname(ctx, groupID, userID, nickname)
}

func (e *Engine) UpdateMyBotDisplayName(ctx context.Context, botUserID, displayName string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.UpdateMyBotDisplayName(ctx, botUserID, displayName)
}

func (e *Engine) DeleteMyBot(ctx context.Context, botUserID string) error {
	c, err := e.groupProfileClient()
	if err != nil {
		return err
	}
	return c.DeleteMyBot(ctx, botUserID)
}

package client

import (
	"context"
	"fmt"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

func (c *Client) ListOnlineDevices(ctx context.Context) ([]types.OnlineDevice, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.ListOnlineDevices(ctx, token)
}

func (c *Client) GetMyProfile(ctx context.Context) (types.UserProfile, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.UserProfile{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.GetMyProfile(ctx, token)
}

func (c *Client) UpdateMyProfile(ctx context.Context, input types.UpdateUserProfileInput) (types.UserProfile, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.UserProfile{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateMyProfile(ctx, token, input)
}

func (c *Client) CreateGroup(ctx context.Context, groupName string, memberUserIDs []string) (types.GroupDetail, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.GroupDetail{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.CreateGroup(ctx, token, groupName, memberUserIDs)
}

func (c *Client) GetGroupDetail(ctx context.Context, groupID string) (types.GroupDetail, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.GroupDetail{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.GetGroupDetail(ctx, token, groupID)
}

func (c *Client) UpdateGroupInfo(ctx context.Context, groupID string, input types.GroupInfoUpdateInput) (types.GroupDetail, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.GroupDetail{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateGroupInfo(ctx, token, groupID, input)
}

func (c *Client) ListGroupMembers(ctx context.Context, groupID string) ([]types.GroupMember, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.ListGroupMembers(ctx, token, groupID)
}

func (c *Client) InviteGroupMembers(ctx context.Context, groupID string, userIDs []string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.InviteGroupMembers(ctx, token, groupID, userIDs)
}

func (c *Client) RemoveGroupMembers(ctx context.Context, groupID string, userIDs []string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.RemoveGroupMembers(ctx, token, groupID, userIDs)
}

func (c *Client) LeaveGroup(ctx context.Context, groupID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.LeaveGroup(ctx, token, groupID)
}

func (c *Client) DismissGroup(ctx context.Context, groupID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.DismissGroup(ctx, token, groupID)
}

func (c *Client) UpdateGroupMemberRole(ctx context.Context, groupID, userID string, roleLevel int) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateGroupMemberRole(ctx, token, groupID, userID, roleLevel)
}

func (c *Client) MuteGroupMember(ctx context.Context, groupID, userID string, muteSeconds int64) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.MuteGroupMember(ctx, token, groupID, userID, muteSeconds)
}

func (c *Client) TransferGroupOwner(ctx context.Context, groupID, newOwnerUserID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.TransferGroupOwner(ctx, token, groupID, newOwnerUserID)
}

func (c *Client) UpdateMyGroupNickname(ctx context.Context, groupID, nickname string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateMyGroupNickname(ctx, token, groupID, nickname)
}

func (c *Client) UpdateGroupMemberNickname(ctx context.Context, groupID, userID, nickname string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateGroupMemberNickname(ctx, token, groupID, userID, nickname)
}

func (c *Client) UpdateMyBotDisplayName(ctx context.Context, botUserID, displayName string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateMyBotDisplayName(ctx, token, botUserID, displayName)
}

func (c *Client) DeleteMyBot(ctx context.Context, botUserID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.DeleteMyBot(ctx, token, botUserID)
}

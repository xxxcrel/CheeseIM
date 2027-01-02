package httpapi

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
	"strings"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

// ListOnlineDevices 查询当前用户的所有在线设备列表。
func (c *Client) ListOnlineDevices(ctx context.Context, accessToken string) ([]types.OnlineDevice, error) {
	var resp []types.OnlineDevice
	if err := c.doJSON(ctx, http.MethodGet, "/api/auth/devices", accessToken, nil, &resp); err != nil {
		return nil, err
	}
	if resp == nil {
		return []types.OnlineDevice{}, nil
	}
	return resp, nil
}

// GetMyProfile 查询当前登录用户基础资料。
func (c *Client) GetMyProfile(ctx context.Context, accessToken string) (types.UserProfile, error) {
	var resp types.UserProfile
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/user/profile", accessToken, nil, &resp); err != nil {
		return types.UserProfile{}, err
	}
	return resp, nil
}

// UpdateMyProfile 更新当前登录用户昵称或头像。
func (c *Client) UpdateMyProfile(ctx context.Context, accessToken string, input types.UpdateUserProfileInput) (types.UserProfile, error) {
	var resp types.UserProfile
	if err := c.doJSON(ctx, http.MethodPut, "/api/im/user/profile", accessToken, input, &resp); err != nil {
		return types.UserProfile{}, err
	}
	return resp, nil
}

// CreateGroup 客户端自助建群（创建者自动成为群主）。
func (c *Client) CreateGroup(ctx context.Context, accessToken, groupName string, memberUserIDs []string) (types.GroupDetail, error) {
	var resp types.GroupDetail
	body := map[string]any{
		"groupName":     strings.TrimSpace(groupName),
		"memberUserIds": memberUserIDs,
	}
	if err := c.doJSON(ctx, http.MethodPost, "/api/im/groups", accessToken, body, &resp); err != nil {
		return types.GroupDetail{}, err
	}
	return resp, nil
}

// GetGroupDetail 查询群详情与当前用户在群内的角色。
func (c *Client) GetGroupDetail(ctx context.Context, accessToken, groupID string) (types.GroupDetail, error) {
	var resp types.GroupDetail
	path := fmt.Sprintf("/api/im/groups/%s", url.PathEscape(strings.TrimSpace(groupID)))
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &resp); err != nil {
		return types.GroupDetail{}, err
	}
	return resp, nil
}

// UpdateGroupInfo 更新群名称、群公告、群简介或群头像。
func (c *Client) UpdateGroupInfo(ctx context.Context, accessToken, groupID string, input types.GroupInfoUpdateInput) (types.GroupDetail, error) {
	var resp types.GroupDetail
	path := fmt.Sprintf("/api/im/groups/%s", url.PathEscape(strings.TrimSpace(groupID)))
	if err := c.doJSON(ctx, http.MethodPut, path, accessToken, input, &resp); err != nil {
		return types.GroupDetail{}, err
	}
	return resp, nil
}

// ListGroupMembers 查询群成员列表。
func (c *Client) ListGroupMembers(ctx context.Context, accessToken, groupID string) ([]types.GroupMember, error) {
	var resp []types.GroupMember
	path := fmt.Sprintf("/api/im/groups/%s/members", url.PathEscape(strings.TrimSpace(groupID)))
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &resp); err != nil {
		return nil, err
	}
	if resp == nil {
		return []types.GroupMember{}, nil
	}
	return resp, nil
}

// InviteGroupMembers 邀请新成员加入群聊。
func (c *Client) InviteGroupMembers(ctx context.Context, accessToken, groupID string, userIDs []string) error {
	path := fmt.Sprintf("/api/im/groups/%s/members", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{"userIds": userIDs}, nil)
}

// RemoveGroupMembers 按权限层级移除群成员。
func (c *Client) RemoveGroupMembers(ctx context.Context, accessToken, groupID string, userIDs []string) error {
	path := fmt.Sprintf("/api/im/groups/%s/members/remove", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{"userIds": userIDs}, nil)
}

// LeaveGroup 成员主动退群。
func (c *Client) LeaveGroup(ctx context.Context, accessToken, groupID string) error {
	path := fmt.Sprintf("/api/im/groups/%s/leave", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{}, nil)
}

// DismissGroup 群主解散群聊。
func (c *Client) DismissGroup(ctx context.Context, accessToken, groupID string) error {
	path := fmt.Sprintf("/api/im/groups/%s/dismiss", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{}, nil)
}

// UpdateGroupMemberRole 群主设置或取消管理员。
func (c *Client) UpdateGroupMemberRole(ctx context.Context, accessToken, groupID, userID string, roleLevel int) error {
	path := fmt.Sprintf("/api/im/groups/%s/members/%s/role",
		url.PathEscape(strings.TrimSpace(groupID)),
		url.PathEscape(strings.TrimSpace(userID)))
	return c.doJSON(ctx, http.MethodPut, path, accessToken, map[string]any{"roleLevel": roleLevel}, nil)
}

// MuteGroupMember 禁言或解除禁言群成员。
func (c *Client) MuteGroupMember(ctx context.Context, accessToken, groupID, userID string, muteSeconds int64) error {
	path := fmt.Sprintf("/api/im/groups/%s/members/%s/mute",
		url.PathEscape(strings.TrimSpace(groupID)),
		url.PathEscape(strings.TrimSpace(userID)))
	return c.doJSON(ctx, http.MethodPut, path, accessToken, map[string]any{"muteSeconds": muteSeconds}, nil)
}

// TransferGroupOwner 群主转让群所有权。
func (c *Client) TransferGroupOwner(ctx context.Context, accessToken, groupID, newOwnerUserID string) error {
	path := fmt.Sprintf("/api/im/groups/%s/transfer-owner", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{"newOwnerUserId": strings.TrimSpace(newOwnerUserID)}, nil)
}

// UpdateMyGroupNickname 修改本人在群内的昵称。
func (c *Client) UpdateMyGroupNickname(ctx context.Context, accessToken, groupID, nickname string) error {
	path := fmt.Sprintf("/api/im/groups/%s/me/nickname", url.PathEscape(strings.TrimSpace(groupID)))
	return c.doJSON(ctx, http.MethodPut, path, accessToken, map[string]any{"nickname": strings.TrimSpace(nickname)}, nil)
}

// UpdateGroupMemberNickname 修改指定群成员（含群 Bot/Agent）在群内的显示昵称。
func (c *Client) UpdateGroupMemberNickname(ctx context.Context, accessToken, groupID, userID, nickname string) error {
	path := fmt.Sprintf("/api/im/groups/%s/members/%s/nickname",
		url.PathEscape(strings.TrimSpace(groupID)),
		url.PathEscape(strings.TrimSpace(userID)))
	return c.doJSON(ctx, http.MethodPut, path, accessToken, map[string]any{"nickname": strings.TrimSpace(nickname)}, nil)
}

// UpdateMyBotDisplayName 更新当前用户拥有的个人 Agent/Bot 全局昵称。
func (c *Client) UpdateMyBotDisplayName(ctx context.Context, accessToken, botUserID, displayName string) error {
	path := fmt.Sprintf("/api/im/bots/%s", url.PathEscape(strings.TrimSpace(botUserID)))
	return c.doJSON(ctx, http.MethodPatch, path, accessToken, map[string]any{"displayName": strings.TrimSpace(displayName)}, nil)
}

// DeleteMyBot 永久吊销并下线当前用户拥有的个人 Agent/Bot。
func (c *Client) DeleteMyBot(ctx context.Context, accessToken, botUserID string) error {
	path := fmt.Sprintf("/api/im/bots/%s", url.PathEscape(strings.TrimSpace(botUserID)))
	return c.doJSON(ctx, http.MethodDelete, path, accessToken, nil, nil)
}

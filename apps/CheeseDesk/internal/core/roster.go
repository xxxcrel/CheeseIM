package core

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// GetRoster 返回当前好友、好友申请与群组快照。
func (r *Runtime) GetRoster() engine.RosterSnapshot {
	return r.Engine().Roster()
}

// RefreshRoster 从服务端拉取最新联系人与群组列表。
func (r *Runtime) RefreshRoster() (engine.RosterSnapshot, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return r.Engine().RefreshRoster(ctx)
}

// AddFriend 发起好友申请。
func (r *Runtime) AddFriend(friendUserID, message string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().AddFriend(ctx, friendUserID, message)
}

// AcceptFriendRequest 通过好友申请。
func (r *Runtime) AcceptFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().AcceptFriendRequest(ctx, friendUserID)
}

// RejectFriendRequest 拒绝好友申请。
func (r *Runtime) RejectFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().RejectFriendRequest(ctx, friendUserID)
}

// CancelFriendRequest 撤回发出的好友申请。
func (r *Runtime) CancelFriendRequest(friendUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().CancelFriendRequest(ctx, friendUserID)
}

// ListBlacklist 查询黑名单用户 ID 列表。
func (r *Runtime) ListBlacklist() ([]string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().ListBlacklist(ctx)
}

// BlockUser 将目标用户加入黑名单。
func (r *Runtime) BlockUser(targetUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().BlockUser(ctx, targetUserID)
}

// UnblockUser 将目标用户移出黑名单。
func (r *Runtime) UnblockUser(targetUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UnblockUser(ctx, targetUserID)
}

// CreateGroup 经用户态 C 端接口建群（创建者自动成为群主）并刷新群列表。
func (r *Runtime) CreateGroup(groupName string, memberUserIDs []string) (bizauth.CreatedGroup, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	created, err := r.Engine().CreateGroup(ctx, groupName, memberUserIDs)
	if err != nil {
		return bizauth.CreatedGroup{}, err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return bizauth.CreatedGroup{
		GroupID:     created.GroupID,
		GroupName:   created.GroupName,
		MemberCount: int(created.MemberCount),
	}, nil
}

// GetGroupDetail 查询群详情与当前用户在群内的角色。
func (r *Runtime) GetGroupDetail(groupID string) (sdktypes.GroupDetail, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().GetGroupDetail(ctx, groupID)
}

// ListGroupMembers 查询群成员列表。
func (r *Runtime) ListGroupMembers(groupID string) ([]sdktypes.GroupMember, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().ListGroupMembers(ctx, groupID)
}

// UpdateGroupInfo 更新群名称、公告、简介或头像。
func (r *Runtime) UpdateGroupInfo(groupID string, input sdktypes.GroupInfoUpdateInput) (sdktypes.GroupDetail, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	updated, err := r.Engine().UpdateGroupInfo(ctx, groupID, input)
	if err != nil {
		return sdktypes.GroupDetail{}, err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return updated, nil
}

// AddGroupMembers 经用户态 C 端接口邀请成员入群并刷新群列表。
func (r *Runtime) AddGroupMembers(groupID string, userIDs []string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.Engine().InviteGroupMembers(ctx, groupID, userIDs); err != nil {
		return err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// RemoveGroupMembers 经用户态 C 端接口按权限层级移除群成员。
func (r *Runtime) RemoveGroupMembers(groupID string, userIDs []string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.Engine().RemoveGroupMembers(ctx, groupID, userIDs); err != nil {
		return err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// LeaveGroup 成员主动退群并清理本地群会话。
func (r *Runtime) LeaveGroup(groupID string) error {
	gid := strings.TrimSpace(groupID)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.Engine().LeaveGroup(ctx, gid); err != nil {
		return err
	}
	_ = r.Engine().DeleteConversation(ctx, "g:"+gid)
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// DismissGroup 群主解散群组并移除本地群会话。
func (r *Runtime) DismissGroup(groupID string) error {
	gid := strings.TrimSpace(groupID)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.Engine().DismissGroup(ctx, gid); err != nil {
		return err
	}
	_ = r.Engine().DeleteConversation(ctx, "g:"+gid)
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// SetGroupMemberRole 群主设置或取消管理员。
func (r *Runtime) SetGroupMemberRole(groupID, userID string, roleLevel int) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateGroupMemberRole(ctx, groupID, userID, roleLevel)
}

// MuteGroupMember 禁言或解除禁言群成员。
func (r *Runtime) MuteGroupMember(groupID, userID string, muteSeconds int64) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().MuteGroupMember(ctx, groupID, userID, muteSeconds)
}

// TransferGroupOwner 群主转让群所有权。
func (r *Runtime) TransferGroupOwner(groupID, newOwnerUserID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().TransferGroupOwner(ctx, groupID, newOwnerUserID)
}

// UpdateMyGroupNickname 修改本人在群内的昵称。
func (r *Runtime) UpdateMyGroupNickname(groupID, nickname string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateMyGroupNickname(ctx, groupID, nickname)
}

// RenameGroupBot 重命名群内 Bot 或 Agent：本人托管 Bot 优先全局改名并清理群内旧昵称覆盖，其余按群管理权限修改群昵称。
func (r *Runtime) RenameGroupBot(groupID, botUserID, displayName string) error {
	name := strings.TrimSpace(displayName)
	if name == "" {
		return fmt.Errorf("displayName is required")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := r.Engine().UpdateMyBotDisplayName(ctx, botUserID, name); err == nil {
		// 同步清理可能存在的群内旧昵称覆盖（无群管权限时忽略）
		_ = r.Engine().UpdateGroupMemberNickname(ctx, groupID, botUserID, "")
		return nil
	}
	return r.Engine().UpdateGroupMemberNickname(ctx, groupID, botUserID, name)
}

// DeleteGroupBot 永久吊销本人拥有的个人 Agent/Bot，并尽力从当前群成员列表移除。
func (r *Runtime) DeleteGroupBot(groupID, botUserID string) error {
	bid := strings.TrimSpace(botUserID)
	if bid == "" {
		return fmt.Errorf("botUserId is required")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := r.Engine().DeleteMyBot(ctx, bid); err != nil {
		return err
	}
	if gid := strings.TrimSpace(groupID); gid != "" {
		_ = r.Engine().RemoveGroupMembers(ctx, gid, []string{bid})
	}
	return nil
}

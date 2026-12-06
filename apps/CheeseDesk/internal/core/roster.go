package core

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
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

// CreateGroup 经 S2S 建群并刷新群列表。
func (r *Runtime) CreateGroup(groupName string, memberUserIDs []string) (bizauth.CreatedGroup, error) {
	userID := r.Engine().Session().UserID
	if userID == "" {
		return bizauth.CreatedGroup{}, fmt.Errorf("未登录")
	}
	cfg := r.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	created, err := r.MockBackend().CreateGroup(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, userID, groupName, memberUserIDs)
	if err != nil {
		return bizauth.CreatedGroup{}, err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return created, nil
}

// AddGroupMembers 经 S2S 邀请成员入群并刷新群列表。
func (r *Runtime) AddGroupMembers(groupID string, userIDs []string) error {
	cfg := r.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.MockBackend().AddGroupMembers(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, groupID, userIDs); err != nil {
		return err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// RemoveGroupMembers 经 S2S 移除群成员并刷新群列表。
func (r *Runtime) RemoveGroupMembers(groupID string, userIDs []string) error {
	cfg := r.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.MockBackend().RemoveGroupMembers(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, groupID, userIDs); err != nil {
		return err
	}
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

// DismissGroup 经 S2S 解散群组并移除本地群会话。
func (r *Runtime) DismissGroup(groupID string) error {
	gid := strings.TrimSpace(groupID)
	cfg := r.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := r.MockBackend().DismissGroup(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, gid); err != nil {
		return err
	}
	_ = r.Engine().DeleteConversation(ctx, "g:"+gid)
	_, _ = r.Engine().RefreshRoster(ctx)
	return nil
}

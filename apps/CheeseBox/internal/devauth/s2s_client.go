package devauth

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// IssuedToken 表示通过 S2S /api/server/tokens 签发的 IM Token 摘要。
type IssuedToken struct {
	UserID   string
	Nickname string
	Token    string
	ExpireAt int64
}

// CreatedGroup 表示通过 S2S /api/server/groups 建群后的返回摘要。
type CreatedGroup struct {
	GroupID           string `json:"groupId"`
	GroupName         string `json:"groupName"`
	MembershipVersion int64  `json:"membershipVersion"`
	MemberCount       int    `json:"memberCount"`
}

// S2SClient 封装联调阶段的 CheeseIM Server-to-Server API 调用（需配置 CHEESEIM_SERVER_API_SECRET）。
// 生产客户端不得持有 X-IM-Server-Secret，应由业务后端代签 IM Token 并管理群组生命周期。
type S2SClient struct {
	httpClient *http.Client
}

// NewS2SClient 创建 S2S 联调客户端。
func NewS2SClient(httpClient *http.Client) *S2SClient {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 10 * time.Second}
	}
	return &S2SClient{httpClient: httpClient}
}

// QuickDevLogin 同步联调用户资料并向 /api/server/tokens 申请 IM Token。
func (c *S2SClient) QuickDevLogin(ctx context.Context, apiBaseURL, serverSecret, userID, nickname, deviceID, platform string) (IssuedToken, error) {
	uid := strings.TrimSpace(userID)
	if uid == "" {
		return IssuedToken{}, errors.New("user ID is required")
	}
	secret := strings.TrimSpace(serverSecret)
	if secret == "" {
		return IssuedToken{}, errors.New("CHEESEIM_SERVER_API_SECRET is not configured")
	}
	nick := strings.TrimSpace(nickname)
	if nick == "" {
		nick = uid
	}
	dev := strings.TrimSpace(deviceID)
	if dev == "" {
		dev = "cheesebox-dev"
	}
	if err := c.syncUser(ctx, apiBaseURL, secret, uid, nick); err != nil {
		return IssuedToken{}, fmt.Errorf("sync user failed: %w", err)
	}
	token, expireAt, err := c.IssueIMToken(ctx, apiBaseURL, secret, uid, dev, PlatformCode(platform))
	if err != nil {
		return IssuedToken{}, fmt.Errorf("issue IM token failed: %w", err)
	}
	return IssuedToken{
		UserID:   uid,
		Nickname: nick,
		Token:    token,
		ExpireAt: expireAt,
	}, nil
}

// IssueIMToken 调用 POST /api/server/tokens 签发无状态 HS256 IM Token。
func (c *S2SClient) IssueIMToken(ctx context.Context, apiBaseURL, serverSecret, userID, deviceID string, platformID int) (string, int64, error) {
	payload := map[string]any{
		"userId":     strings.TrimSpace(userID),
		"deviceId":   strings.TrimSpace(deviceID),
		"platformId": platformID,
	}
	var resp struct {
		Token    string `json:"token"`
		ExpireAt int64  `json:"expireAt"`
	}
	if err := c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/tokens", payload, &resp); err != nil {
		return "", 0, err
	}
	if strings.TrimSpace(resp.Token) == "" {
		return "", 0, errors.New("server returned empty IM token")
	}
	return resp.Token, resp.ExpireAt, nil
}

// CreateGroup 调用 POST /api/server/groups 创建群组并写入初始成员。
func (c *S2SClient) CreateGroup(ctx context.Context, apiBaseURL, serverSecret, creatorUserID, groupName string, memberUserIDs []string) (CreatedGroup, error) {
	name := strings.TrimSpace(groupName)
	if name == "" {
		return CreatedGroup{}, errors.New("group name is required")
	}
	if strings.TrimSpace(serverSecret) == "" {
		return CreatedGroup{}, errors.New("CHEESEIM_SERVER_API_SECRET is required for group management")
	}
	seen := make(map[string]struct{}, len(memberUserIDs)+1)
	members := make([]string, 0, len(memberUserIDs)+1)
	if creator := strings.TrimSpace(creatorUserID); creator != "" {
		seen[creator] = struct{}{}
		members = append(members, creator)
	}
	for _, raw := range memberUserIDs {
		id := strings.TrimSpace(raw)
		if id == "" {
			continue
		}
		if _, exists := seen[id]; exists {
			continue
		}
		seen[id] = struct{}{}
		members = append(members, id)
	}
	payload := map[string]any{
		"groupName":     name,
		"creatorUserId": strings.TrimSpace(creatorUserID),
		"memberUserIds": members,
	}
	var out CreatedGroup
	if err := c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/groups", payload, &out); err != nil {
		return CreatedGroup{}, err
	}
	return out, nil
}

// AddGroupMembers 调用 POST /api/server/groups/{groupId}/members 批量添加群成员。
func (c *S2SClient) AddGroupMembers(ctx context.Context, apiBaseURL, serverSecret, groupID string, userIDs []string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" || len(userIDs) == 0 {
		return errors.New("group ID and member IDs are required")
	}
	if strings.TrimSpace(serverSecret) == "" {
		return errors.New("CHEESEIM_SERVER_API_SECRET is required for group management")
	}
	return c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/groups/"+gid+"/members", map[string]any{
		"userIds": userIDs,
	}, nil)
}

// RemoveGroupMembers 调用 POST /api/server/groups/{groupId}/members/remove 批量移除群成员。
func (c *S2SClient) RemoveGroupMembers(ctx context.Context, apiBaseURL, serverSecret, groupID string, userIDs []string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" || len(userIDs) == 0 {
		return errors.New("group ID and member IDs are required")
	}
	if strings.TrimSpace(serverSecret) == "" {
		return errors.New("CHEESEIM_SERVER_API_SECRET is required for group management")
	}
	return c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/groups/"+gid+"/members/remove", map[string]any{
		"userIds": userIDs,
	}, nil)
}

// DismissGroup 调用 POST /api/server/groups/{groupId}/dismiss 解散群组。
func (c *S2SClient) DismissGroup(ctx context.Context, apiBaseURL, serverSecret, groupID string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" {
		return errors.New("group ID is required")
	}
	if strings.TrimSpace(serverSecret) == "" {
		return errors.New("CHEESEIM_SERVER_API_SECRET is required for group management")
	}
	return c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/groups/"+gid+"/dismiss", map[string]any{}, nil)
}

func (c *S2SClient) syncUser(ctx context.Context, apiBaseURL, serverSecret, userID, nickname string) error {
	payload := []map[string]any{
		{
			"userId":   userID,
			"nickname": nickname,
		},
	}
	return c.postJSON(ctx, apiBaseURL, serverSecret, "/api/server/users/sync", payload, nil)
}

func (c *S2SClient) postJSON(ctx context.Context, apiBaseURL, serverSecret, path string, body any, out any) error {
	raw, err := json.Marshal(body)
	if err != nil {
		return err
	}
	endpoint := strings.TrimRight(strings.TrimSpace(apiBaseURL), "/") + path
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-IM-Server-Secret", strings.TrimSpace(serverSecret))

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	if resp.StatusCode >= http.StatusBadRequest {
		return fmt.Errorf("HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(respBytes)))
	}
	if out != nil && len(respBytes) > 0 {
		if err := json.Unmarshal(respBytes, out); err != nil {
			return fmt.Errorf("decode response failed: %w", err)
		}
	}
	return nil
}

// PlatformCode 将平台名称转换为 CheeseIM PlatformType 数值码（cli=8）。
func PlatformCode(platform string) int {
	switch strings.ToLower(strings.TrimSpace(platform)) {
	case "ios":
		return 1
	case "android":
		return 2
	case "windows":
		return 3
	case "osx", "mac", "macos":
		return 4
	case "web":
		return 5
	case "miniweb", "mini_web":
		return 6
	case "linux":
		return 7
	case "cli":
		return 8
	default:
		return 8
	}
}

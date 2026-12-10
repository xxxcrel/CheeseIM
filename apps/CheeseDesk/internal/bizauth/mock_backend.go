package bizauth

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
	"unicode"
)

// LoginResult 表示业务侧认证并向 CheeseIM 申请 IM Token 后的返回结果。
type LoginResult struct {
	UserID   string
	Phone    string
	Nickname string
	IMToken  string
	ExpireAt int64
}

// CreatedGroup 表示通过 S2S 接口创建群组后的返回摘要。
type CreatedGroup struct {
	GroupID           string `json:"groupId"`
	GroupName         string `json:"groupName"`
	MembershipVersion int64  `json:"membershipVersion"`
	MemberCount       int    `json:"memberCount"`
}

// MockBackend 在 CheeseDesk 进程内模拟业务系统后端逻辑（手机号+后6位默认密码校验 -> 调 CheeseIM S2S 接口同步用户并签发 IM Token）。
// 生产接入时应将此实现替换为对真实业务后端 HTTP 接口的调用，客户端本身不持有 X-IM-Server-Secret。
type MockBackend struct {
	httpClient *http.Client
}

// NewMockBackend 创建进程内模拟业务后端。
func NewMockBackend(httpClient *http.Client) *MockBackend {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 10 * time.Second}
	}
	return &MockBackend{httpClient: httpClient}
}

// LoginWithPhone 模拟业务后端登录：校验手机号及默认密码（手机号后 6 位），幂等同步用户资料到 CheeseIM 并申请 IM Token。
func (m *MockBackend) LoginWithPhone(ctx context.Context, imAPIBaseURL, serverAPISecret, phone, password, deviceID, platform string) (LoginResult, error) {
	p := strings.TrimSpace(phone)
	pwd := strings.TrimSpace(password)
	if err := validatePhoneAndPassword(p, pwd); err != nil {
		return LoginResult{}, err
	}
	if strings.TrimSpace(serverAPISecret) == "" {
		return LoginResult{}, errors.New("未配置 CheeseIM S2S Secret（CHEESEIM_SERVER_API_SECRET）")
	}
	if strings.TrimSpace(deviceID) == "" {
		deviceID = "desk-default"
	}

	userID := p
	defaultNickname := "用户" + p[len(p)-4:]
	pid := platformCode(platform)

	if err := m.syncIMUser(ctx, imAPIBaseURL, serverAPISecret, userID, defaultNickname, true); err != nil {
		return LoginResult{}, fmt.Errorf("同步 IM 用户资料失败: %w", err)
	}
	token, expireAt, resolvedNickname, err := m.issueIMTokenWithProfile(ctx, imAPIBaseURL, serverAPISecret, userID, deviceID, pid)
	if err != nil {
		return LoginResult{}, fmt.Errorf("向 CheeseIM 申请 IM Token 失败: %w", err)
	}
	nickname := strings.TrimSpace(resolvedNickname)
	if nickname == "" {
		nickname = defaultNickname
	}
	return LoginResult{
		UserID:   userID,
		Phone:    p,
		Nickname: nickname,
		IMToken:  token,
		ExpireAt: expireAt,
	}, nil
}

// IssueIMToken 调用 CheeseIM S2S 接口 POST /api/server/tokens 签发新 IM Token，供首次登录与重连续期复用。
func (m *MockBackend) IssueIMToken(ctx context.Context, imAPIBaseURL, serverAPISecret, userID, deviceID string, platformID int) (string, int64, error) {
	token, expireAt, _, err := m.issueIMTokenWithProfile(ctx, imAPIBaseURL, serverAPISecret, userID, deviceID, platformID)
	return token, expireAt, err
}

func (m *MockBackend) issueIMTokenWithProfile(ctx context.Context, imAPIBaseURL, serverAPISecret, userID, deviceID string, platformID int) (string, int64, string, error) {
	payload := map[string]any{
		"userId":     userID,
		"deviceId":   deviceID,
		"platformId": platformID,
	}
	var resp struct {
		Token    string `json:"token"`
		ExpireAt int64  `json:"expireAt"`
		Nickname string `json:"nickname"`
	}
	if err := m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/tokens", payload, &resp); err != nil {
		return "", 0, "", err
	}
	if strings.TrimSpace(resp.Token) == "" {
		return "", 0, "", errors.New("CheeseIM 返回空 token")
	}
	return resp.Token, resp.ExpireAt, strings.TrimSpace(resp.Nickname), nil
}

// PlatformCode 将客户端平台名转换为 CheeseIM PlatformType 数值码。
func PlatformCode(platform string) int {
	return platformCode(platform)
}

// UpdateUserNickname 模拟业务侧修改用户昵称并同步到 CheeseIM。
func (m *MockBackend) UpdateUserNickname(ctx context.Context, imAPIBaseURL, serverAPISecret, userID, nickname string) error {
	if strings.TrimSpace(userID) == "" || strings.TrimSpace(nickname) == "" {
		return errors.New("用户 ID 与昵称不能为空")
	}
	return m.syncIMUser(ctx, imAPIBaseURL, serverAPISecret, strings.TrimSpace(userID), strings.TrimSpace(nickname), false)
}

// CreateGroup 模拟业务后端建群：调用 POST /api/server/groups 建群并自动写入初始成员与群会话。
func (m *MockBackend) CreateGroup(ctx context.Context, imAPIBaseURL, serverAPISecret, creatorUserID, groupName string, memberUserIDs []string) (CreatedGroup, error) {
	name := strings.TrimSpace(groupName)
	if name == "" {
		return CreatedGroup{}, errors.New("群名称不能为空")
	}
	seen := map[string]struct{}{}
	members := make([]string, 0, len(memberUserIDs)+1)
	if creator := strings.TrimSpace(creatorUserID); creator != "" {
		seen[creator] = struct{}{}
		members = append(members, creator)
	}
	for _, id := range memberUserIDs {
		clean := strings.TrimSpace(id)
		if clean == "" {
			continue
		}
		if _, ok := seen[clean]; ok {
			continue
		}
		seen[clean] = struct{}{}
		members = append(members, clean)
	}
	payload := map[string]any{
		"groupName":     name,
		"creatorUserId": strings.TrimSpace(creatorUserID),
		"memberUserIds": members,
	}
	var resp CreatedGroup
	if err := m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/groups", payload, &resp); err != nil {
		return CreatedGroup{}, err
	}
	return resp, nil
}

// AddGroupMembers 模拟业务后端向群组批量邀请成员。
func (m *MockBackend) AddGroupMembers(ctx context.Context, imAPIBaseURL, serverAPISecret, groupID string, userIDs []string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" || len(userIDs) == 0 {
		return errors.New("群 ID 与成员列表不能为空")
	}
	return m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/groups/"+gid+"/members", map[string]any{
		"userIds": userIDs,
	}, nil)
}

// RemoveGroupMembers 模拟业务后端批量移除群成员。
func (m *MockBackend) RemoveGroupMembers(ctx context.Context, imAPIBaseURL, serverAPISecret, groupID string, userIDs []string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" || len(userIDs) == 0 {
		return errors.New("群 ID 与成员列表不能为空")
	}
	return m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/groups/"+gid+"/members/remove", map[string]any{
		"userIds": userIDs,
	}, nil)
}

// DismissGroup 模拟业务后端解散群组。
func (m *MockBackend) DismissGroup(ctx context.Context, imAPIBaseURL, serverAPISecret, groupID string) error {
	gid := strings.TrimSpace(groupID)
	if gid == "" {
		return errors.New("群 ID 不能为空")
	}
	return m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/groups/"+gid+"/dismiss", map[string]any{}, nil)
}

func (m *MockBackend) syncIMUser(ctx context.Context, imAPIBaseURL, serverAPISecret, userID, nickname string, createOnly bool) error {
	item := map[string]any{
		"userId":   userID,
		"nickname": nickname,
	}
	if createOnly {
		item["createOnly"] = true
	}
	payload := []map[string]any{item}
	return m.callServerAPI(ctx, imAPIBaseURL, serverAPISecret, "/api/server/users/sync", payload, nil)
}

func (m *MockBackend) callServerAPI(ctx context.Context, imAPIBaseURL, serverAPISecret, path string, body any, out any) error {
	raw, err := json.Marshal(body)
	if err != nil {
		return err
	}
	endpoint := strings.TrimRight(strings.TrimSpace(imAPIBaseURL), "/") + path
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-IM-Server-Secret", serverAPISecret)

	resp, err := m.httpClient.Do(req)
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
	if out != nil {
		if err := json.Unmarshal(respBytes, out); err != nil {
			return fmt.Errorf("解析响应失败: %w", err)
		}
	}
	return nil
}

func validatePhoneAndPassword(phone, password string) error {
	if len(phone) < 6 || len(phone) > 20 {
		return errors.New("请输入 6~20 位纯数字手机号")
	}
	for _, r := range phone {
		if !unicode.IsDigit(r) {
			return errors.New("手机号仅允许数字")
		}
	}
	if password != phone[len(phone)-6:] {
		return errors.New("密码错误（Demo 默认密码为手机号后 6 位）")
	}
	return nil
}

func platformCode(platform string) int {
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
		return 4
	}
}

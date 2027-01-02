package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	"github.com/cheeseim/cheeseim-go-sdk/types"
	"google.golang.org/protobuf/encoding/protojson"
)

const maxPlatformErrorBodyBytes = 64 * 1024

var (
	// ErrEmptyErrorResponse 表示 HTTP 失败响应体为空，无法提取结构化错误码。
	ErrEmptyErrorResponse = errors.New("httpapi: empty error response")
	// ErrInvalidErrorResponse 表示 HTTP 失败响应非标准 JSON 错误体（如网关 HTML 错误页或零码）。
	ErrInvalidErrorResponse = errors.New("httpapi: invalid error response")
	// ErrInsecureRedirect 表示重定向降级为非 HTTPS 或非 HTTP(S) 协议。
	ErrInsecureRedirect = errors.New("httpapi: insecure redirect blocked")
	// ErrDisallowedRedirectHost 表示重定向目标主机不在允许列表中。
	ErrDisallowedRedirectHost = errors.New("httpapi: redirect host not allowed")
)

// UnexpectedStatusError 表示无法按平台标准 JSON 错误体解析的 HTTP 失败响应。
// 错误文本绝不携带原始响应体字节，防止把代理 HTML 或内部异常泄露给上层。
type UnexpectedStatusError struct {
	StatusCode int
	RequestID  string
	RetryAfter int
	Err        error
}

func (e *UnexpectedStatusError) Error() string {
	if e.RequestID != "" {
		return fmt.Sprintf("httpapi: unexpected status %d (requestId=%s): %v", e.StatusCode, e.RequestID, e.Err)
	}
	return fmt.Sprintf("httpapi: unexpected status %d: %v", e.StatusCode, e.Err)
}

func (e *UnexpectedStatusError) Unwrap() error {
	return e.Err
}

type Client struct {
	baseURL              string
	baseHost             string
	httpClient           *http.Client
	redirectMu           sync.RWMutex
	allowedRedirectHosts map[string]struct{}
}

func New(baseURL string, timeout time.Duration) *Client {
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	trimmed := strings.TrimRight(baseURL, "/")
	baseHost := ""
	if parsed, err := url.Parse(trimmed); err == nil {
		baseHost = strings.ToLower(parsed.Host)
	}
	c := &Client{
		baseURL:  trimmed,
		baseHost: baseHost,
	}
	c.httpClient = &http.Client{
		Timeout:       timeout,
		CheckRedirect: c.checkRedirect,
	}
	return c
}

// SetAllowedRedirectHosts 配置除 baseURL 与初始请求主机外允许重定向的额外主机（host 或 host:port）。
func (c *Client) SetAllowedRedirectHosts(hosts ...string) {
	allowed := make(map[string]struct{}, len(hosts))
	for _, h := range hosts {
		norm := strings.ToLower(strings.TrimSpace(h))
		if norm != "" {
			allowed[norm] = struct{}{}
		}
	}
	c.redirectMu.Lock()
	c.allowedRedirectHosts = allowed
	c.redirectMu.Unlock()
}

func (c *Client) isRedirectHostAllowed(targetHost, initialHost string) bool {
	norm := strings.ToLower(strings.TrimSpace(targetHost))
	if norm == "" {
		return false
	}
	if c.baseHost != "" && norm == c.baseHost {
		return true
	}
	if initialHost != "" && norm == strings.ToLower(strings.TrimSpace(initialHost)) {
		return true
	}
	c.redirectMu.RLock()
	_, ok := c.allowedRedirectHosts[norm]
	c.redirectMu.RUnlock()
	return ok
}

func (c *Client) checkRedirect(req *http.Request, via []*http.Request) error {
	if len(via) >= 10 {
		return errors.New("httpapi: stopped after 10 redirects")
	}
	if req.URL == nil || len(via) == 0 || via[0].URL == nil {
		req.Header.Del("Authorization")
		return ErrInsecureRedirect
	}
	prev := via[len(via)-1]
	targetScheme := strings.ToLower(req.URL.Scheme)
	if targetScheme != "https" && targetScheme != "http" {
		req.Header.Del("Authorization")
		return fmt.Errorf("%w: scheme %q", ErrInsecureRedirect, req.URL.Scheme)
	}
	// 初始请求或上一跳为 HTTPS 时禁止降级为非 HTTPS。
	if (strings.EqualFold(via[0].URL.Scheme, "https") || (prev.URL != nil && strings.EqualFold(prev.URL.Scheme, "https"))) &&
		targetScheme != "https" {
		req.Header.Del("Authorization")
		return fmt.Errorf("%w: downgrade from https to %s", ErrInsecureRedirect, targetScheme)
	}
	// 跨主机重定向绝不透传 Authorization 头。
	if !strings.EqualFold(req.URL.Host, prev.URL.Host) {
		req.Header.Del("Authorization")
	}
	if !c.isRedirectHostAllowed(req.URL.Host, via[0].URL.Host) {
		req.Header.Del("Authorization")
		return fmt.Errorf("%w: %s", ErrDisallowedRedirectHost, req.URL.Host)
	}
	return nil
}

// Logout 主动吊销当前 IM Token 并踢下线。
func (c *Client) Logout(ctx context.Context, imToken string) error {
	return c.doJSON(ctx, http.MethodPost, "/api/auth/logout", imToken, map[string]any{}, nil)
}

// KickoffDevice 踢下线指定设备。
func (c *Client) KickoffDevice(ctx context.Context, imToken, deviceID string) error {
	path := "/api/auth/devices/" + url.PathEscape(strings.TrimSpace(deviceID)) + "/kickoff"
	return c.doJSON(ctx, http.MethodPost, path, imToken, map[string]any{}, nil)
}

// KickoffAll 强制当前用户全端下线并推进撤销水位。
func (c *Client) KickoffAll(ctx context.Context, imToken, userID string) error {
	path := "/api/auth/kickoff-all/" + url.PathEscape(strings.TrimSpace(userID))
	return c.doJSON(ctx, http.MethodPost, path, imToken, map[string]any{}, nil)
}

// SetConversationSettings 更新会话置顶、接收选项（0=正常/1=屏蔽/2=勿扰）或草稿。
func (c *Client) SetConversationSettings(ctx context.Context, imToken string, req types.ConversationSettingsUpdate) error {
	body := map[string]any{
		"conversationId":   req.ConversationID,
		"conversationType": req.ConversationType,
		"targetId":         req.TargetID,
	}
	if req.ReceiveOpt != nil {
		body["recvMsgOpt"] = *req.ReceiveOpt
	}
	if req.Pinned != nil {
		body["pinned"] = *req.Pinned
	}
	if req.DraftText != nil {
		body["draftText"] = *req.DraftText
	}
	return c.doJSON(ctx, http.MethodPut, "/api/im/conversations", imToken, body, nil)
}

// ListBlacklist 查询当前用户黑名单列表。
func (c *Client) ListBlacklist(ctx context.Context, imToken string) ([]string, error) {
	var response []string
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/blacklist", imToken, nil, &response); err != nil {
		return nil, err
	}
	if response == nil {
		return []string{}, nil
	}
	return response, nil
}

// BlockUser 将目标用户加入黑名单。
func (c *Client) BlockUser(ctx context.Context, imToken, targetUserID string) error {
	return c.doJSON(ctx, http.MethodPost, "/api/im/blacklist", imToken, map[string]string{
		"targetUserId": strings.TrimSpace(targetUserID),
	}, nil)
}

// UnblockUser 将目标用户移出黑名单。
func (c *Client) UnblockUser(ctx context.Context, imToken, targetUserID string) error {
	path := "/api/im/blacklist/" + url.PathEscape(strings.TrimSpace(targetUserID))
	return c.doJSON(ctx, http.MethodDelete, path, imToken, nil, nil)
}

// GetUserSettings 查询用户全局消息接收设置。
func (c *Client) GetUserSettings(ctx context.Context, imToken string) (types.UserSettings, error) {
	var response types.UserSettings
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/user/settings", imToken, nil, &response); err != nil {
		return types.UserSettings{}, err
	}
	return response, nil
}

// UpdateUserSettings 更新用户全局消息接收设置。
func (c *Client) UpdateUserSettings(ctx context.Context, imToken string, receiveOpt int) error {
	return c.doJSON(ctx, http.MethodPut, "/api/im/user/settings", imToken, map[string]int{
		"receiveOpt": receiveOpt,
	}, nil)
}

var protoJSONUnmarshal = protojson.UnmarshalOptions{DiscardUnknown: true}

type friendAvatarExtra struct {
	AvatarURL string `json:"avatarUrl"`
}

func (c *Client) ListFriends(ctx context.Context, accessToken string) ([]types.Friend, error) {
	var response []json.RawMessage
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/friends", accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.Friend, 0, len(response))
	for _, raw := range response {
		item := &pb.ProtoFriend{}
		if err := protoJSONUnmarshal.Unmarshal(raw, item); err != nil {
			return nil, fmt.Errorf("decode friend: %w", err)
		}
		var extra friendAvatarExtra
		_ = json.Unmarshal(raw, &extra)
		items = append(items, types.Friend{
			UserID:      item.GetFriendId(),
			DisplayName: item.GetRemark(),
			AvatarURL:   extra.AvatarURL,
		})
	}
	return items, nil
}

func (c *Client) ListConversations(ctx context.Context, accessToken string) ([]types.Conversation, error) {
	var response []json.RawMessage
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/conversations", accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.Conversation, 0, len(response))
	for _, raw := range response {
		item := &pb.ProtoConversation{}
		if err := protoJSONUnmarshal.Unmarshal(raw, item); err != nil {
			return nil, fmt.Errorf("decode conversation: %w", err)
		}
		items = append(items, toConversation(item))
	}
	return items, nil
}

func (c *Client) ListGroups(ctx context.Context, accessToken string) ([]types.Group, error) {
	var response []json.RawMessage
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/groups", accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.Group, 0, len(response))
	for _, raw := range response {
		item := &pb.ProtoGroupSummary{}
		if err := protoJSONUnmarshal.Unmarshal(raw, item); err != nil {
			return nil, fmt.Errorf("decode group: %w", err)
		}
		items = append(items, types.Group{GroupID: item.GetGroupId(), GroupName: item.GetGroupName(), AvatarURL: item.GetAvatarUrl()})
	}
	return items, nil
}

func (c *Client) GetConversationMaxSeqs(ctx context.Context, accessToken string) ([]types.ReadSnapshot, error) {
	var response []struct {
		ConversationID string `json:"conversationId"`
		MaxSeq         int64  `json:"maxSeq"`
	}
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/conversations/max-seqs", accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.ReadSnapshot, 0, len(response))
	for _, item := range response {
		items = append(items, types.ReadSnapshot{
			ConversationID: item.ConversationID,
			MaxSeq:         item.MaxSeq,
		})
	}
	return items, nil
}

// GetConversationMaxSeqsPage 分页查询会话最大序列号，对应 GET /api/im/conversations/max-seqs/page。
func (c *Client) GetConversationMaxSeqsPage(ctx context.Context, accessToken string, conversationIDs []string, cursor string, limit int) (types.ReadSnapshotPage, error) {
	values := url.Values{}
	for _, id := range conversationIDs {
		if trimmed := strings.TrimSpace(id); trimmed != "" {
			values.Add("conversationIds", trimmed)
		}
	}
	if cursor != "" {
		values.Set("cursor", cursor)
	}
	if limit > 0 {
		values.Set("limit", strconv.Itoa(limit))
	}
	path := "/api/im/conversations/max-seqs/page"
	if encoded := values.Encode(); encoded != "" {
		path += "?" + encoded
	}
	var response struct {
		Items []struct {
			ConversationID string `json:"conversationId"`
			MaxSeq         int64  `json:"maxSeq"`
		} `json:"items"`
		NextCursor string `json:"nextCursor"`
		HasMore    bool   `json:"hasMore"`
	}
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
		return types.ReadSnapshotPage{}, err
	}
	items := make([]types.ReadSnapshot, 0, len(response.Items))
	for _, item := range response.Items {
		items = append(items, types.ReadSnapshot{
			ConversationID: item.ConversationID,
			MaxSeq:         item.MaxSeq,
		})
	}
	return types.ReadSnapshotPage{
		Items:      items,
		NextCursor: response.NextCursor,
		HasMore:    response.HasMore,
	}, nil
}

type readSnapshotDTO struct {
	ConversationID   string `json:"conversationId"`
	ReadSeq          int64  `json:"readSeq"`
	MaxSeq           int64  `json:"maxSeq"`
	UnreadCount      int64  `json:"unreadCount"`
	PeerDeliveredSeq int64  `json:"peerDeliveredSeq"`
	PeerReadSeq      int64  `json:"peerReadSeq"`
}

func (c *Client) GetConversationReadSnapshots(ctx context.Context, accessToken string) ([]types.ReadSnapshot, error) {
	var response []readSnapshotDTO
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/conversations/read-snapshots", accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.ReadSnapshot, 0, len(response))
	for _, item := range response {
		items = append(items, types.ReadSnapshot(item))
	}
	return items, nil
}

func (c *Client) GetConversationReadSnapshotsPage(ctx context.Context, accessToken, cursor string, limit int) (types.ReadSnapshotPage, error) {
	values := url.Values{}
	if cursor != "" {
		values.Set("cursor", cursor)
	}
	if limit > 0 {
		values.Set("limit", strconv.Itoa(limit))
	}
	path := "/api/im/conversations/read-snapshots/page"
	if encoded := values.Encode(); encoded != "" {
		path += "?" + encoded
	}
	var response struct {
		Items      []readSnapshotDTO `json:"items"`
		NextCursor string            `json:"nextCursor"`
		HasMore    bool              `json:"hasMore"`
	}
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
		return types.ReadSnapshotPage{}, err
	}
	items := make([]types.ReadSnapshot, 0, len(response.Items))
	for _, item := range response.Items {
		items = append(items, types.ReadSnapshot(item))
	}
	return types.ReadSnapshotPage{
		Items:      items,
		NextCursor: response.NextCursor,
		HasMore:    response.HasMore,
	}, nil
}

func (c *Client) SyncConversations(ctx context.Context, accessToken string, cursor types.ConversationSyncCursor) (types.ConversationSyncResult, error) {
	values := url.Values{}
	values.Set("versionId", cursor.VersionID)
	values.Set("version", fmt.Sprintf("%d", cursor.Version))
	values.Set("idHash", fmt.Sprintf("%d", cursor.IDHash))
	path := "/api/im/conversations/sync/incremental?" + values.Encode()
	var raw json.RawMessage
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &raw); err != nil {
		return types.ConversationSyncResult{}, err
	}
	response := &pb.ProtoConversationSyncResult{}
	if err := protoJSONUnmarshal.Unmarshal(raw, response); err != nil {
		return types.ConversationSyncResult{}, fmt.Errorf("decode conversation sync: %w", err)
	}
	result := types.ConversationSyncResult{
		ConversationSyncCursor: types.ConversationSyncCursor{
			VersionID: response.GetVersionId(),
			Version:   response.GetVersion(),
			IDHash:    response.GetIdHash(),
		},
		Full:   response.GetFull(),
		Delete: response.GetDelete(),
	}
	for _, item := range response.GetInsert() {
		result.Insert = append(result.Insert, toConversation(item))
	}
	for _, item := range response.GetUpdate() {
		result.Update = append(result.Update, toConversation(item))
	}
	return result, nil
}

func (c *Client) DeleteConversation(ctx context.Context, accessToken, conversationID string) error {
	path := "/api/im/conversations/" + url.PathEscape(conversationID)
	return c.doJSON(ctx, http.MethodDelete, path, accessToken, nil, nil)
}

func (c *Client) PullMessages(ctx context.Context, accessToken string, ranges []types.SeqRange, limitPerConversation int64) ([]types.PulledConversationMessages, error) {
	body := map[string]any{
		"limitPerConversation": limitPerConversation,
	}
	rangeItems := make([]map[string]any, 0, len(ranges))
	for _, item := range ranges {
		rangeItems = append(rangeItems, map[string]any{
			"conversationId": item.ConversationID,
			"beginSeq":       item.BeginSeq,
			"endSeq":         item.EndSeq,
		})
	}
	body["ranges"] = rangeItems
	var response struct {
		Conversations []struct {
			ConversationID string `json:"conversationId"`
			EndSeq         int64  `json:"endSeq"`
			Completed      bool   `json:"completed"`
			Messages       []struct {
				Sequence    int64             `json:"seq"`
				ClientMsgID string            `json:"clientMsgId"`
				ServerMsgID string            `json:"serverMsgId"`
				SenderID    string            `json:"senderId"`
				SenderName  string            `json:"senderNickName"`
				ReceiverID  string            `json:"receiverId"`
				GroupID     string            `json:"groupId"`
				ContentType int32             `json:"contentType"`
				ChatType    int32             `json:"chatType"`
				Content     []byte            `json:"content"`
				SendTime    int64             `json:"sendTime"`
				CreateTime  int64             `json:"createTime"`
				Status      int32             `json:"status"`
				Platform    int32             `json:"platformType"`
				UniqueID    string            `json:"uniqueId"`
				Source      int32             `json:"source"`
				Attributes  map[string]string `json:"attributes"`
			} `json:"messages"`
		} `json:"conversations"`
	}
	if err := c.doJSON(ctx, http.MethodPost, "/api/im/conversations/sync/pull", accessToken, body, &response); err != nil {
		return nil, err
	}
	items := make([]types.PulledConversationMessages, 0, len(response.Conversations))
	for _, conv := range response.Conversations {
		messages := make([]types.Message, 0, len(conv.Messages))
		for _, msg := range conv.Messages {
			messages = append(messages, types.Message{
				Sequence:    msg.Sequence,
				ClientMsgID: msg.ClientMsgID,
				ServerMsgID: msg.ServerMsgID,
				SenderID:    msg.SenderID,
				SenderName:  msg.SenderName,
				ReceiverID:  msg.ReceiverID,
				GroupID:     msg.GroupID,
				ContentType: msg.ContentType,
				ChatType:    msg.ChatType,
				Content:     msg.Content,
				SendTime:    msg.SendTime,
				CreateTime:  msg.CreateTime,
				Status:      msg.Status,
				Platform:    msg.Platform,
				UniqueID:    msg.UniqueID,
				Source:      msg.Source,
				Attributes:  msg.Attributes,
			})
		}
		items = append(items, types.PulledConversationMessages{
			ConversationID: conv.ConversationID,
			EndSeq:         conv.EndSeq,
			Completed:      conv.Completed,
			Messages:       messages,
		})
	}
	return items, nil
}

func (c *Client) AckReadSeq(ctx context.Context, accessToken, conversationID string, readSeq int64) error {
	path := fmt.Sprintf("/api/im/conversations/%s/read-seq", conversationID)
	return c.doJSON(ctx, http.MethodPut, path, accessToken, map[string]any{
		"readSeq": readSeq,
	}, nil)
}

// SyncConversationMutations 按逐会话游标增量拉取持久化消息 mutation（撤回）记录。
func (c *Client) SyncConversationMutations(
	ctx context.Context,
	accessToken string,
	conversationID string,
	cursor types.MessageMutationSyncCursor,
	limit int,
) (types.MessageMutationSyncResult, error) {
	if limit <= 0 {
		limit = 100
	}
	values := url.Values{}
	values.Set("afterCreatedAt", strconv.FormatInt(cursor.AfterCreatedAt, 10))
	if cursor.AfterMutationID != "" {
		values.Set("afterMutationId", cursor.AfterMutationID)
	}
	values.Set("limit", strconv.Itoa(limit))
	path := fmt.Sprintf("/api/im/conversations/%s/mutations?%s", url.PathEscape(conversationID), values.Encode())
	var response types.MessageMutationSyncResult
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
		return types.MessageMutationSyncResult{}, err
	}
	if response.Mutations == nil {
		response.Mutations = []types.MessageMutation{}
	}
	return response, nil
}

// CheckPendingSendStatus 按会话批量核对停留在 broker_accepted 状态的本地 pending 发送结果。
func (c *Client) CheckPendingSendStatus(
	ctx context.Context,
	accessToken string,
	conversationID string,
	clientMsgIDs []string,
) (types.PendingSendStatusResponse, error) {
	path := fmt.Sprintf("/api/im/conversations/%s/send-status", url.PathEscape(conversationID))
	var response types.PendingSendStatusResponse
	if err := c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{
		"clientMsgIds": clientMsgIDs,
	}, &response); err != nil {
		return types.PendingSendStatusResponse{}, err
	}
	if response.Items == nil {
		response.Items = []types.PendingSendStatusItem{}
	}
	return response, nil
}

func (c *Client) AddFriend(ctx context.Context, accessToken, friendUserID, message string) error {
	body, err := protojson.Marshal(&pb.ProtoSendFriendRequestCommand{FriendUserId: friendUserID, RequestMessage: message})
	if err != nil {
		return fmt.Errorf("encode friend request: %w", err)
	}
	return c.doJSON(ctx, http.MethodPost, "/api/im/friends/requests", accessToken, json.RawMessage(body), nil)
}

func (c *Client) ListIncomingFriendRequests(ctx context.Context, accessToken string) ([]types.FriendRequest, error) {
	return c.listFriendRequests(ctx, accessToken, "/api/im/friends/requests/incoming")
}

func (c *Client) ListOutgoingFriendRequests(ctx context.Context, accessToken string) ([]types.FriendRequest, error) {
	return c.listFriendRequests(ctx, accessToken, "/api/im/friends/requests/outgoing")
}

func (c *Client) AcceptFriendRequest(ctx context.Context, accessToken, friendUserID string) error {
	return c.handleFriendRequest(ctx, accessToken, "/api/im/friends/requests/accept", friendUserID)
}

func (c *Client) RejectFriendRequest(ctx context.Context, accessToken, friendUserID string) error {
	return c.handleFriendRequest(ctx, accessToken, "/api/im/friends/requests/reject", friendUserID)
}

func (c *Client) CancelFriendRequest(ctx context.Context, accessToken, friendUserID string) error {
	return c.handleFriendRequest(ctx, accessToken, "/api/im/friends/requests/cancel", friendUserID)
}

func (c *Client) listFriendRequests(ctx context.Context, accessToken, path string) ([]types.FriendRequest, error) {
	var response []json.RawMessage
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
		return nil, err
	}
	items := make([]types.FriendRequest, 0, len(response))
	for _, raw := range response {
		item := &pb.ProtoFriendRequest{}
		if err := protoJSONUnmarshal.Unmarshal(raw, item); err != nil {
			return nil, fmt.Errorf("decode friend request: %w", err)
		}
		items = append(items, types.FriendRequest{
			FromUserID: item.GetFromUserId(), ToUserID: item.GetToUserId(), RequestMessage: item.GetReqMsg(),
			Status: types.FriendRequestStatus(item.GetHandleResult()), HandleMessage: item.GetHandleMsg(),
			HandlerUserID: item.GetHandlerUserId(), HandleTime: item.GetHandleTime(), Extra: item.GetEx(),
			CreateTime: item.GetCreateTime(), UpdatedAt: item.GetUpdatedAt(),
		})
	}
	return items, nil
}

func (c *Client) handleFriendRequest(ctx context.Context, accessToken, path, friendUserID string) error {
	if strings.TrimSpace(friendUserID) == "" {
		return fmt.Errorf("friendUserID required")
	}
	body, err := protojson.Marshal(&pb.ProtoHandleFriendRequestCommand{FriendUserId: friendUserID})
	if err != nil {
		return fmt.Errorf("encode friend request action: %w", err)
	}
	return c.doJSON(ctx, http.MethodPost, path, accessToken, json.RawMessage(body), nil)
}

func (c *Client) doJSON(ctx context.Context, method, path, accessToken string, requestBody any, responseBody any) error {
	return c.doJSONWithHeaders(ctx, method, path, accessToken, nil, requestBody, responseBody)
}

func (c *Client) doJSONWithHeaders(
	ctx context.Context,
	method string,
	path string,
	accessToken string,
	extraHeaders map[string]string,
	requestBody any,
	responseBody any,
) error {
	var bodyReader *bytes.Reader
	if requestBody == nil {
		bodyReader = bytes.NewReader(nil)
	} else {
		payload, err := json.Marshal(requestBody)
		if err != nil {
			return fmt.Errorf("marshal request: %w", err)
		}
		bodyReader = bytes.NewReader(payload)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bodyReader)
	if err != nil {
		return fmt.Errorf("new request: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")
	if accessToken != "" {
		req.Header.Set("Authorization", "Bearer "+accessToken)
	}
	for k, v := range extraHeaders {
		req.Header.Set(k, v)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("http request: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode >= http.StatusBadRequest {
		return parsePlatformErrorResponse(resp)
	}
	if responseBody == nil {
		return nil
	}
	if err := json.NewDecoder(resp.Body).Decode(responseBody); err != nil {
		return fmt.Errorf("decode response: %w", err)
	}
	return nil
}

func parsePlatformErrorResponse(resp *http.Response) error {
	headerReqID := strings.TrimSpace(resp.Header.Get("X-Request-Id"))
	retryAfter := parseRetryAfterSeconds(resp.Header.Get("Retry-After"))
	limited := io.LimitReader(resp.Body, maxPlatformErrorBodyBytes+1)
	raw, readErr := io.ReadAll(limited)
	_, _ = io.Copy(io.Discard, resp.Body)
	if readErr != nil {
		return &UnexpectedStatusError{
			StatusCode: resp.StatusCode,
			RequestID:  headerReqID,
			RetryAfter: retryAfter,
			Err:        fmt.Errorf("%w: %v", ErrInvalidErrorResponse, readErr),
		}
	}
	if len(raw) > maxPlatformErrorBodyBytes {
		return &UnexpectedStatusError{
			StatusCode: resp.StatusCode,
			RequestID:  headerReqID,
			RetryAfter: retryAfter,
			Err:        fmt.Errorf("%w: body exceeds size limit", ErrInvalidErrorResponse),
		}
	}
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return &UnexpectedStatusError{
			StatusCode: resp.StatusCode,
			RequestID:  headerReqID,
			RetryAfter: retryAfter,
			Err:        ErrEmptyErrorResponse,
		}
	}
	var payload struct {
		Code        *int               `json:"code"`
		Message     string             `json:"message"`
		RequestID   string             `json:"requestId"`
		FieldErrors []types.FieldError `json:"fieldErrors"`
	}
	if err := json.Unmarshal(trimmed, &payload); err != nil || payload.Code == nil || *payload.Code == 0 {
		return &UnexpectedStatusError{
			StatusCode: resp.StatusCode,
			RequestID:  headerReqID,
			RetryAfter: retryAfter,
			Err:        ErrInvalidErrorResponse,
		}
	}
	reqID := strings.TrimSpace(payload.RequestID)
	if reqID == "" {
		reqID = headerReqID
	}
	imErr := types.NewIMError(*payload.Code, payload.Message, reqID, resp.StatusCode)
	imErr.RetryAfter = retryAfter
	imErr.FieldErrors = payload.FieldErrors
	return imErr
}

func parseRetryAfterSeconds(raw string) int {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return 0
	}
	secs, err := strconv.Atoi(trimmed)
	if err != nil || secs <= 0 {
		return 0
	}
	return secs
}

func parseConversationKind(kind string) types.ConversationKind {
	switch strings.ToLower(kind) {
	case "group":
		return types.ConversationKindGroup
	default:
		return types.ConversationKindDirect
	}
}

func toConversation(item *pb.ProtoConversation) types.Conversation {
	return types.Conversation{
		OwnerUserID:        item.GetOwnerUserId(),
		ConversationID:     item.GetConversationId(),
		ConversationType:   int(item.GetConversationType()),
		TargetID:           item.GetTargetId(),
		ReceiveOpt:         int(item.GetReceiveOpt()),
		UnreadCount:        int(item.GetUnreadCount()),
		Pinned:             item.GetPinned(),
		AttachedInfo:       item.GetAttachedInfo(),
		GroupAtType:        int(item.GetGroupAtType()),
		AutoCleanup:        item.GetAutoCleanup(),
		CleanupCycle:       item.GetCleanupCycle(),
		LatestCleanupTime:  item.GetLatestCleanupTime(),
		CreatedAt:          item.GetCreatedAt(),
		UpdatedAt:          item.GetUpdatedAt(),
		Kind:               parseConversationKind(item.GetKind()),
		Title:              item.GetTitle(),
		Subtitle:           item.GetSubtitle(),
		LastMessagePreview: item.GetLastMessagePreview(),
		LastMessageTime:    item.GetLastMessageTime(),
		Notification:       item.GetNotification(),
	}
}

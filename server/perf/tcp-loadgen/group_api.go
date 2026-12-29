package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

type groupAPIClient struct {
	baseURL      string
	serverSecret string
	httpClient   *http.Client
}

func newGroupAPIClient(baseURL, serverSecret string) *groupAPIClient {
	return &groupAPIClient{
		baseURL:      strings.TrimRight(strings.TrimSpace(baseURL), "/"),
		serverSecret: strings.TrimSpace(serverSecret),
		httpClient:   &http.Client{Timeout: 30 * time.Second},
	}
}

// ProvisionGroup 通过 /api/server/groups 创建压测群并分批补齐超过初始批大小的成员。
func (c *groupAPIClient) ProvisionGroup(ctx context.Context, groupID string, groupType int, memberIDs []string) error {
	if c == nil || c.baseURL == "" {
		return fmt.Errorf("api-base is required to provision group %s", groupID)
	}
	if len(memberIDs) == 0 {
		return fmt.Errorf("group %s requires at least 1 member", groupID)
	}
	// /api/server/groups 单次最多接受 2000 人；为控制单事务体积，首批建群 500 人，其余按 500 人分页追加。
	initialCap := 500
	if len(memberIDs) < initialCap {
		initialCap = len(memberIDs)
	}
	createBody := map[string]any{
		"groupId":       groupID,
		"groupName":     "Perf-" + groupID,
		"creatorUserId": memberIDs[0],
		"groupType":     groupType,
		"memberUserIds": memberIDs[:initialCap],
	}
	if err := c.doJSON(ctx, http.MethodPost, "/api/server/groups", createBody, "", true, nil); err != nil {
		return fmt.Errorf("create group %s: %w", groupID, err)
	}
	for offset := initialCap; offset < len(memberIDs); offset += 500 {
		end := offset + 500
		if end > len(memberIDs) {
			end = len(memberIDs)
		}
		addBody := map[string]any{
			"userIds": memberIDs[offset:end],
		}
		path := fmt.Sprintf("/api/server/groups/%s/members", groupID)
		if err := c.doJSON(ctx, http.MethodPost, path, addBody, "", true, nil); err != nil {
			return fmt.Errorf("add group members %s [%d:%d]: %w", groupID, offset, end, err)
		}
	}
	return nil
}

// DismissGroup 解散压测群，供收尾清理使用。
func (c *groupAPIClient) DismissGroup(ctx context.Context, groupID string) error {
	if c == nil || c.baseURL == "" || groupID == "" {
		return nil
	}
	path := fmt.Sprintf("/api/server/groups/%s/dismiss", groupID)
	return c.doJSON(ctx, http.MethodPost, path, map[string]any{}, "", true, nil)
}

type maxSeqItem struct {
	ConversationID string `json:"conversationId"`
	MaxSeq         int64  `json:"maxSeq"`
}

type pullResponse struct {
	Conversations []struct {
		ConversationID string `json:"conversationId"`
		EndSeq         int64  `json:"endSeq"`
		Completed      bool   `json:"completed"`
		Messages       []struct {
			Seq         int64  `json:"seq"`
			ServerMsgID string `json:"serverMsgId"`
		} `json:"messages"`
	} `json:"conversations"`
}

// VerifySuperGroupPull 验证采样成员能经 GET /max-seqs 发现超级群水位并经 POST /sync/pull 拉取尾部窗口。
func (c *groupAPIClient) VerifySuperGroupPull(
	ctx context.Context,
	token string,
	convID string,
	expectedMinMaxSeq int64,
	tailWindow int64,
) (int64, int, int64, time.Duration, error) {
	started := time.Now()
	var items []maxSeqItem
	if err := c.doJSON(ctx, http.MethodGet, "/api/im/conversations/max-seqs", nil, token, false, &items); err != nil {
		return 0, 0, 0, time.Since(started), fmt.Errorf("get max-seqs: %w", err)
	}
	var discoveredMax int64
	for _, it := range items {
		if it.ConversationID == convID {
			discoveredMax = it.MaxSeq
			break
		}
	}
	if discoveredMax < expectedMinMaxSeq {
		return discoveredMax, 0, 0, time.Since(started), fmt.Errorf(
			"discovered maxSeq=%d < expected=%d for %s", discoveredMax, expectedMinMaxSeq, convID)
	}
	beginSeq := int64(1)
	if tailWindow > 0 && discoveredMax > tailWindow {
		beginSeq = discoveredMax - tailWindow + 1
	}
	reqBody := map[string]any{
		"ranges": []map[string]any{
			{
				"conversationId": convID,
				"beginSeq":       beginSeq,
				"endSeq":         discoveredMax,
			},
		},
		"limitPerConversation": 200,
	}
	var pullResp pullResponse
	if err := c.doJSON(ctx, http.MethodPost, "/api/im/conversations/sync/pull", reqBody, token, false, &pullResp); err != nil {
		return discoveredMax, 0, 0, time.Since(started), fmt.Errorf("sync pull: %w", err)
	}
	pulled := 0
	var maxPulledSeq int64
	for _, conv := range pullResp.Conversations {
		if conv.ConversationID != convID {
			continue
		}
		pulled = len(conv.Messages)
		for _, m := range conv.Messages {
			if m.Seq > maxPulledSeq {
				maxPulledSeq = m.Seq
			}
		}
	}
	if expectedMinMaxSeq > 0 && maxPulledSeq < expectedMinMaxSeq {
		return discoveredMax, pulled, maxPulledSeq, time.Since(started), fmt.Errorf(
			"pulled maxSeq=%d < expected=%d (count=%d)", maxPulledSeq, expectedMinMaxSeq, pulled)
	}
	return discoveredMax, pulled, maxPulledSeq, time.Since(started), nil
}

// ExecuteReconnectSync 执行重连后的标准 HTTP 同步链路（/sync/incremental + /max-seqs），返回状态码与耗时。
func (c *groupAPIClient) ExecuteReconnectSync(ctx context.Context, token string) (int, time.Duration, error) {
	started := time.Now()
	if code, err := c.doJSONWithStatus(ctx, http.MethodGet, "/api/im/conversations/sync/incremental?version=0&idHash=0", nil, token, false, nil); err != nil {
		return code, time.Since(started), fmt.Errorf("sync/incremental: %w", err)
	}
	if code, err := c.doJSONWithStatus(ctx, http.MethodGet, "/api/im/conversations/max-seqs", nil, token, false, nil); err != nil {
		return code, time.Since(started), fmt.Errorf("max-seqs: %w", err)
	}
	return http.StatusOK, time.Since(started), nil
}

func (c *groupAPIClient) doJSON(
	ctx context.Context,
	method string,
	path string,
	body any,
	bearerToken string,
	useServerSecret bool,
	out any,
) error {
	_, err := c.doJSONWithStatus(ctx, method, path, body, bearerToken, useServerSecret, out)
	return err
}

func (c *groupAPIClient) doJSONWithStatus(
	ctx context.Context,
	method string,
	path string,
	body any,
	bearerToken string,
	useServerSecret bool,
	out any,
) (int, error) {
	var bodyReader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return 0, err
		}
		bodyReader = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bodyReader)
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	if bearerToken != "" {
		req.Header.Set("Authorization", "Bearer "+bearerToken)
	}
	if useServerSecret && c.serverSecret != "" {
		req.Header.Set("X-IM-Server-Secret", c.serverSecret)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	rawResp, err := io.ReadAll(resp.Body)
	if err != nil {
		return resp.StatusCode, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return resp.StatusCode, fmt.Errorf("HTTP %d on %s %s: %s", resp.StatusCode, method, path, strings.TrimSpace(string(rawResp)))
	}
	if out != nil && len(bytes.TrimSpace(rawResp)) > 0 {
		return resp.StatusCode, json.Unmarshal(rawResp, out)
	}
	return resp.StatusCode, nil
}

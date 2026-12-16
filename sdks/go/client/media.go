package client

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	attrAttachmentToken         = "attachmentToken"
	mediaDownloadBatchLimit     = 50
	mediaDownloadRefreshMargin  = 30 * time.Second
)

// UploadMedia 上传媒体对象（自动适配 PUT / Multipart 直传），返回完成结果与短期 attachmentToken。
func (c *Client) UploadMedia(ctx context.Context, input types.MediaUploadInput) (types.MediaCompleteUploadResult, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.MediaCompleteUploadResult{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UploadMedia(ctx, token, input)
}

// GetMediaObject 查询媒体元信息及衍生版本列表。
func (c *Client) GetMediaObject(ctx context.Context, mediaID string) (types.MediaObjectInfo, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.MediaObjectInfo{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.GetMediaObject(ctx, token, mediaID)
}

// DeleteMedia 删除当前用户上传的媒体对象。
func (c *Client) DeleteMedia(ctx context.Context, mediaID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	c.invalidateMediaCache(mediaID)
	return c.httpClient.DeleteMedia(ctx, token, mediaID)
}

// GetMediaDownloadGrant 获取单条短期下载授权，内置安全 TTL 缓存（到期前 30s 自动刷新）。
func (c *Client) GetMediaDownloadGrant(
	ctx context.Context,
	mediaID string,
	variant types.MediaVariantType,
) (types.MediaDownloadGrant, error) {
	id := strings.TrimSpace(mediaID)
	if id == "" {
		return types.MediaDownloadGrant{}, fmt.Errorf("mediaID required")
	}
	if cached, ok := c.lookupMediaCache(id, variant); ok {
		return cached, nil
	}
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.MediaDownloadGrant{}, fmt.Errorf("sdk client not initialized")
	}
	grant, err := c.httpClient.CreateMediaDownloadGrant(ctx, token, id, variant)
	if err != nil {
		return types.MediaDownloadGrant{}, err
	}
	if grant.Allowed && grant.DownloadURL != "" {
		c.storeMediaCache(id, variant, grant)
	}
	return grant, nil
}

// GetMediaDownloadGrants 批量获取短期下载授权：先命中本地 TTL 缓存，仅对未命中项按 50 条分批请求服务端。
func (c *Client) GetMediaDownloadGrants(
	ctx context.Context,
	mediaIDs []string,
	variant types.MediaVariantType,
) ([]types.MediaDownloadGrant, error) {
	if len(mediaIDs) == 0 {
		return []types.MediaDownloadGrant{}, nil
	}
	token := c.accessTokenSnapshot()
	if token == "" {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	resolved := make(map[string]types.MediaDownloadGrant, len(mediaIDs))
	missing := make([]string, 0, len(mediaIDs))
	seenMissing := make(map[string]struct{}, len(mediaIDs))

	for _, raw := range mediaIDs {
		id := strings.TrimSpace(raw)
		if id == "" {
			continue
		}
		if cached, ok := c.lookupMediaCache(id, variant); ok {
			resolved[id] = cached
			continue
		}
		if _, dup := seenMissing[id]; !dup {
			seenMissing[id] = struct{}{}
			missing = append(missing, id)
		}
	}

	for start := 0; start < len(missing); start += mediaDownloadBatchLimit {
		end := start + mediaDownloadBatchLimit
		if end > len(missing) {
			end = len(missing)
		}
		grants, err := c.httpClient.CreateMediaDownloadGrants(ctx, token, missing[start:end], variant)
		if err != nil {
			return nil, err
		}
		for _, g := range grants {
			resolved[g.MediaID] = g
			if g.Allowed && g.DownloadURL != "" {
				c.storeMediaCache(g.MediaID, variant, g)
			}
		}
	}

	out := make([]types.MediaDownloadGrant, 0, len(mediaIDs))
	for _, raw := range mediaIDs {
		id := strings.TrimSpace(raw)
		if g, ok := resolved[id]; ok {
			out = append(out, g)
		}
	}
	return out, nil
}

// SendMedia 先完成媒体上传并获取短期 attachmentToken，再经 Binary Protobuf 长连接发送富媒体消息。
func (c *Client) SendMedia(
	ctx context.Context,
	requestID string,
	conversationID string,
	input types.MediaUploadInput,
) (types.Message, error) {
	contentType := input.MediaType.ContentType()
	if contentType == 0 {
		return types.Message{}, fmt.Errorf("unsupported chat mediaType: %s", input.MediaType)
	}
	completed, err := c.UploadMedia(ctx, input)
	if err != nil {
		return types.Message{}, err
	}
	payload := types.AttachmentPayload{
		AttachmentID: completed.Media.MediaID,
		FileName:     completed.Media.FileName,
		MimeType:     completed.Media.MimeType,
		FileSize:     completed.Media.FileSize,
		Width:        completed.Media.Width,
		Height:       completed.Media.Height,
		DurationMs:   completed.Media.DurationMs,
		SHA256:       completed.Media.Checksum,
	}
	return c.SendAttachment(requestID, conversationID, contentType, payload, completed.AttachmentToken)
}

// SendAttachment 使用已完成上传的附件元信息与短期 attachmentToken 发送富媒体聊天消息。
func (c *Client) SendAttachment(
	requestID string,
	conversationID string,
	contentType int32,
	payload types.AttachmentPayload,
	attachmentToken string,
) (types.Message, error) {
	if strings.TrimSpace(payload.AttachmentID) == "" {
		return types.Message{}, fmt.Errorf("attachmentId required")
	}
	if strings.TrimSpace(attachmentToken) == "" {
		return types.Message{}, fmt.Errorf("attachmentToken required")
	}
	currentUser := c.CurrentUserID()
	receiverID, groupID, chatType, err := resolveChatTarget(conversationID, currentUser)
	if err != nil {
		return types.Message{}, err
	}
	rawPayload, err := json.Marshal(payload)
	if err != nil {
		return types.Message{}, fmt.Errorf("marshal attachment payload: %w", err)
	}
	nowMs := time.Now().UnixMilli()
	message := &pb.ProtoMessage{
		ClientMsgId: requestID,
		ReceiverId:  receiverID,
		GroupId:     groupID,
		Content:     rawPayload,
		ContentType: contentType,
		ChatType:    chatType,
		SendTime:    nowMs,
		Attributes: map[string]string{
			attrAttachmentToken: strings.TrimSpace(attachmentToken),
		},
	}
	if err := c.tcpClient.SendChatMessage(requestID, message); err != nil {
		return types.Message{}, err
	}
	return types.Message{
		ClientMsgID: requestID,
		SenderID:    currentUser,
		ReceiverID:  receiverID,
		GroupID:     groupID,
		ChatType:    chatType,
		ContentType: contentType,
		Content:     rawPayload,
		SendTime:    nowMs,
	}, nil
}

func mediaCacheKey(mediaID string, variant types.MediaVariantType) string {
	v := strings.TrimSpace(string(variant))
	if v == "" {
		v = string(types.MediaVariantOriginal)
	}
	return mediaID + "|" + v
}

func (c *Client) lookupMediaCache(mediaID string, variant types.MediaVariantType) (types.MediaDownloadGrant, bool) {
	c.mediaCacheMu.RLock()
	defer c.mediaCacheMu.RUnlock()
	if c.mediaURLCache == nil {
		return types.MediaDownloadGrant{}, false
	}
	grant, ok := c.mediaURLCache[mediaCacheKey(mediaID, variant)]
	if !ok {
		return types.MediaDownloadGrant{}, false
	}
	if grant.ExpiresAtMs > 0 && time.Now().Add(mediaDownloadRefreshMargin).UnixMilli() >= grant.ExpiresAtMs {
		return types.MediaDownloadGrant{}, false
	}
	return grant, true
}

func (c *Client) storeMediaCache(mediaID string, variant types.MediaVariantType, grant types.MediaDownloadGrant) {
	c.mediaCacheMu.Lock()
	defer c.mediaCacheMu.Unlock()
	if c.mediaURLCache == nil {
		c.mediaURLCache = make(map[string]types.MediaDownloadGrant)
	}
	c.mediaURLCache[mediaCacheKey(mediaID, variant)] = grant
}

func (c *Client) invalidateMediaCache(mediaID string) {
	id := strings.TrimSpace(mediaID)
	if id == "" {
		return
	}
	c.mediaCacheMu.Lock()
	defer c.mediaCacheMu.Unlock()
	for key := range c.mediaURLCache {
		if strings.HasPrefix(key, id+"|") {
			delete(c.mediaURLCache, key)
		}
	}
}

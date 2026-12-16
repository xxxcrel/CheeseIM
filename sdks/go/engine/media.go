package engine

import (
	"context"
	"fmt"
	"mime"
	"net/http"
	"os"
	"path/filepath"
	"strings"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type mediaCapableClient interface {
	UploadMedia(ctx context.Context, input sdktypes.MediaUploadInput) (sdktypes.MediaCompleteUploadResult, error)
	SendMedia(ctx context.Context, requestID, conversationID string, input sdktypes.MediaUploadInput) (sdktypes.Message, error)
	GetMediaObject(ctx context.Context, mediaID string) (sdktypes.MediaObjectInfo, error)
	GetMediaDownloadGrant(ctx context.Context, mediaID string, variant sdktypes.MediaVariantType) (sdktypes.MediaDownloadGrant, error)
	GetMediaDownloadGrants(ctx context.Context, mediaIDs []string, variant sdktypes.MediaVariantType) ([]sdktypes.MediaDownloadGrant, error)
	DeleteMedia(ctx context.Context, mediaID string) error
}

// UploadMedia 直接上传媒体（如用户头像、预上传图片/文件）并返回完成元信息。
func (e *Engine) UploadMedia(ctx context.Context, input sdktypes.MediaUploadInput) (sdktypes.MediaCompleteUploadResult, error) {
	mc, ok := e.sdk.(mediaCapableClient)
	if !ok {
		return sdktypes.MediaCompleteUploadResult{}, fmt.Errorf("engine: media upload not supported by sdk client")
	}
	if e.Session().UserID == "" {
		return sdktypes.MediaCompleteUploadResult{}, ErrNotLoggedIn
	}
	return mc.UploadMedia(ctx, input)
}

// SendMedia 上传并发送富媒体消息，按与 SendText 一致的本地落盘与事件广播流程更新会话视图。
func (e *Engine) SendMedia(ctx context.Context, conversationID string, input sdktypes.MediaUploadInput) (MessageRecord, error) {
	if conversationID == "" || len(input.Data) == 0 {
		return MessageRecord{}, fmt.Errorf("%w: conversationID and non-empty media data required", ErrInvalidArgument)
	}
	mc, ok := e.sdk.(mediaCapableClient)
	if !ok {
		return MessageRecord{}, fmt.Errorf("engine: media send not supported by sdk client")
	}
	st := e.Store()
	if st == nil {
		return MessageRecord{}, ErrStoreUnavailable
	}
	userID := e.Session().UserID
	if userID == "" {
		return MessageRecord{}, ErrNotLoggedIn
	}
	requestID := e.nextOpID("m")
	sent, err := mc.SendMedia(ctx, requestID, conversationID, input)
	if err != nil {
		return MessageRecord{}, err
	}
	record := e.toMessageRecord(conversationID, sent, userID)
	record.Self = true
	record.DeliveryState = string(sdktypes.MessageDeliverySending)
	saved, err := st.UpsertMessages(conversationID, []MessageRecord{record})
	if err != nil {
		return MessageRecord{}, err
	}
	if len(saved) > 0 {
		record = saved[0]
	}
	conv := e.touchConversationPreview(st, conversationID, record, false)
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: []MessageRecord{record}})
	e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
	_ = e.SendTyping(conversationID, sdktypes.TypingActionStop)
	return record, nil
}

// SendMediaFile 从本地文件路径读取并发送图片或普通文件；未指定 mediaType 时根据 MIME 自动判定 IMAGE / FILE。
func (e *Engine) SendMediaFile(ctx context.Context, conversationID, filePath string, mediaType sdktypes.MediaType) (MessageRecord, error) {
	cleaned := strings.TrimSpace(filePath)
	if cleaned == "" {
		return MessageRecord{}, fmt.Errorf("%w: filePath required", ErrInvalidArgument)
	}
	data, err := os.ReadFile(cleaned)
	if err != nil {
		return MessageRecord{}, fmt.Errorf("read media file: %w", err)
	}
	fileName := filepath.Base(cleaned)
	mimeType := mime.TypeByExtension(strings.ToLower(filepath.Ext(fileName)))
	if mimeType == "" {
		mimeType = http.DetectContentType(data)
	}
	resolvedType := mediaType
	if resolvedType == "" {
		if strings.HasPrefix(strings.ToLower(mimeType), "image/") {
			resolvedType = sdktypes.MediaTypeImage
		} else if strings.HasPrefix(strings.ToLower(mimeType), "audio/") {
			resolvedType = sdktypes.MediaTypeVoice
		} else if strings.HasPrefix(strings.ToLower(mimeType), "video/") {
			resolvedType = sdktypes.MediaTypeVideo
		} else {
			resolvedType = sdktypes.MediaTypeFile
		}
	}
	return e.SendMedia(ctx, conversationID, sdktypes.MediaUploadInput{
		MediaType: resolvedType,
		FileName:  fileName,
		MimeType:  mimeType,
		Data:      data,
	})
}

// GetMediaDownloadGrant 获取单条媒体短期下载授权（带 SDK 内置 TTL 缓存）。
func (e *Engine) GetMediaDownloadGrant(
	ctx context.Context,
	mediaID string,
	variant sdktypes.MediaVariantType,
) (sdktypes.MediaDownloadGrant, error) {
	mc, ok := e.sdk.(mediaCapableClient)
	if !ok {
		return sdktypes.MediaDownloadGrant{}, fmt.Errorf("engine: media download not supported by sdk client")
	}
	return mc.GetMediaDownloadGrant(ctx, mediaID, variant)
}

// GetMediaDownloadGrants 批量获取媒体短期下载授权。
func (e *Engine) GetMediaDownloadGrants(
	ctx context.Context,
	mediaIDs []string,
	variant sdktypes.MediaVariantType,
) ([]sdktypes.MediaDownloadGrant, error) {
	mc, ok := e.sdk.(mediaCapableClient)
	if !ok {
		return nil, fmt.Errorf("engine: media download not supported by sdk client")
	}
	return mc.GetMediaDownloadGrants(ctx, mediaIDs, variant)
}

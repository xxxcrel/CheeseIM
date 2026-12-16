package types

import (
	"encoding/json"
	"strings"
)

const (
	ContentTypeText  int32 = 101
	ContentTypeImage int32 = 102
	ContentTypeVoice int32 = 103
	ContentTypeVideo int32 = 104
	ContentTypeFile  int32 = 105
)

// MediaType 对应服务端 com.cheeseocean.im.common.api.media.MediaType。
type MediaType string

const (
	MediaTypeImage  MediaType = "IMAGE"
	MediaTypeVoice  MediaType = "VOICE"
	MediaTypeVideo  MediaType = "VIDEO"
	MediaTypeFile   MediaType = "FILE"
	MediaTypeAvatar MediaType = "AVATAR"
)

// ContentType 返回媒体类型对应的 IM 消息 ContentType 编码；头像不属于聊天消息返回 0。
func (m MediaType) ContentType() int32 {
	switch MediaType(strings.ToUpper(strings.TrimSpace(string(m)))) {
	case MediaTypeImage:
		return ContentTypeImage
	case MediaTypeVoice:
		return ContentTypeVoice
	case MediaTypeVideo:
		return ContentTypeVideo
	case MediaTypeFile:
		return ContentTypeFile
	default:
		return 0
	}
}

// MediaVariantType 对应服务端衍生版本类型（original / thumbnail / video_cover）。
type MediaVariantType string

const (
	MediaVariantOriginal   MediaVariantType = "original"
	MediaVariantThumbnail  MediaVariantType = "thumbnail"
	MediaVariantVideoCover MediaVariantType = "video_cover"
)

// MediaCreateUploadRequest 对应 POST /api/im/media/uploads 请求体。
type MediaCreateUploadRequest struct {
	MediaType  string `json:"mediaType"`
	FileName   string `json:"fileName,omitempty"`
	MimeType   string `json:"mimeType,omitempty"`
	FileSize   int64  `json:"fileSize"`
	Checksum   string `json:"checksum,omitempty"`
	Width      *int   `json:"width,omitempty"`
	Height     *int   `json:"height,omitempty"`
	DurationMs *int   `json:"durationMs,omitempty"`
}

// MediaUploadPlan 对应 POST /api/im/media/uploads 响应体。
type MediaUploadPlan struct {
	MediaID     string            `json:"mediaId"`
	UploadID    string            `json:"uploadId"`
	UploadMode  string            `json:"uploadMode"`
	UploadURL   string            `json:"uploadUrl"`
	HTTPMethod  string            `json:"httpMethod"`
	Headers     map[string]string `json:"headers"`
	PartSize    int64             `json:"partSize"`
	TotalParts  int               `json:"totalParts"`
	ExpiresAtMs int64             `json:"expiresAtMs"`
}

// MediaUploadPartGrant 对应分片上传授权条目。
type MediaUploadPartGrant struct {
	PartNumber  int               `json:"partNumber"`
	UploadURL   string            `json:"uploadUrl"`
	HTTPMethod  string            `json:"httpMethod"`
	Headers     map[string]string `json:"headers"`
	ExpiresAtMs int64             `json:"expiresAtMs"`
}

// MediaCompletedPart 对应完成 Multipart 上传时提交的分片确认项。
type MediaCompletedPart struct {
	PartNumber int    `json:"partNumber"`
	ETag       string `json:"etag"`
}

// MediaVariantInfo 对应媒体对象的可用衍生版本信息。
type MediaVariantInfo struct {
	VariantID   string `json:"variantId"`
	VariantType string `json:"variantType"`
	MimeType    string `json:"mimeType"`
	FileSize    int64  `json:"fileSize"`
	Width       *int   `json:"width,omitempty"`
	Height      *int   `json:"height,omitempty"`
	Status      string `json:"status"`
}

// MediaObjectInfo 对应媒体对象对外元信息。
type MediaObjectInfo struct {
	MediaID    string             `json:"mediaId"`
	OwnerID    string             `json:"ownerId"`
	MediaType  string             `json:"mediaType"`
	FileName   string             `json:"fileName"`
	MimeType   string             `json:"mimeType"`
	FileSize   int64              `json:"fileSize"`
	Checksum   string             `json:"checksum,omitempty"`
	Width      *int               `json:"width,omitempty"`
	Height     *int               `json:"height,omitempty"`
	DurationMs *int               `json:"durationMs,omitempty"`
	Status     string             `json:"status"`
	CreatedAt  int64              `json:"createdAt"`
	UpdatedAt  int64              `json:"updatedAt"`
	Variants   []MediaVariantInfo `json:"variants,omitempty"`
}

// MediaCompleteUploadResult 对应 POST /api/im/media/uploads/{uploadId}/complete 响应体。
type MediaCompleteUploadResult struct {
	Media                      MediaObjectInfo `json:"media"`
	AttachmentToken            string          `json:"attachmentToken,omitempty"`
	AttachmentTokenExpiresAtMs int64           `json:"attachmentTokenExpiresAtMs,omitempty"`
}

// MediaDownloadGrant 对应单条/批量媒体短期下载授权结果。
type MediaDownloadGrant struct {
	MediaID      string            `json:"mediaId"`
	Allowed      bool              `json:"allowed"`
	ErrorCode    *int              `json:"errorCode,omitempty"`
	ErrorMessage string            `json:"errorMessage,omitempty"`
	DownloadURL  string            `json:"downloadUrl,omitempty"`
	Headers      map[string]string `json:"headers,omitempty"`
	ExpiresAtMs  int64             `json:"expiresAtMs,omitempty"`
}

// MediaUploadInput 是客户端高阶媒体上传接口的统一入参。
type MediaUploadInput struct {
	MediaType  MediaType
	FileName   string
	MimeType   string
	Data       []byte
	Width      *int
	Height     *int
	DurationMs *int
}

// AttachmentPayload 是富媒体消息体 JSON 契约（与服务端 MediaContentPreviewUtil 严格一致）。
type AttachmentPayload struct {
	AttachmentID      string `json:"attachmentId"`
	FileName          string `json:"fileName,omitempty"`
	MimeType          string `json:"mimeType,omitempty"`
	FileSize          int64  `json:"fileSize,omitempty"`
	Width             *int   `json:"width,omitempty"`
	Height            *int   `json:"height,omitempty"`
	DurationMs        *int   `json:"durationMs,omitempty"`
	SHA256            string `json:"sha256,omitempty"`
	ThumbAttachmentID string `json:"thumbAttachmentId,omitempty"`
}

// FormatMediaPreview 将富媒体消息渲染为会话列表友好摘要，避免暴露原始 JSON。
func FormatMediaPreview(contentType int32, rawContent string) string {
	switch contentType {
	case ContentTypeImage:
		return "[图片]"
	case ContentTypeVoice:
		return "[语音]"
	case ContentTypeVideo:
		return "[视频]"
	case ContentTypeFile:
		var payload AttachmentPayload
		if err := json.Unmarshal([]byte(rawContent), &payload); err == nil {
			name := strings.TrimSpace(payload.FileName)
			if name != "" {
				return "[文件] " + name
			}
		}
		return "[文件]"
	default:
		return rawContent
	}
}

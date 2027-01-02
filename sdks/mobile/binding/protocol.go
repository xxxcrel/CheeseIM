package binding

import (
	"encoding/json"
	"errors"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// ProtocolVersion 是跨桥 JSON 信封的当前协议版本。
const ProtocolVersion = 1

// CoalesceWindowMs 是同会话消息变更事件的合并窗口（ms）。
const CoalesceWindowMs = 25

// DefaultQueueCapacity 是单个绑定句柄的默认有界请求队列容量。
const DefaultQueueCapacity = 64

var (
	// ErrInvalidHandle 表示句柄不存在或已关闭。
	ErrInvalidHandle = errors.New("binding: invalid or closed handle")
	// ErrQueueFull 表示有界请求队列已满，调用方应退避或取消。
	ErrQueueFull = errors.New("binding: request queue full")
	// ErrClosed 表示句柄正在关闭或已关闭，不再受理新请求。
	ErrClosed = errors.New("binding: session closed")
	// ErrInvalidRequest 表示请求信封缺少必要字段或版本不受支持。
	ErrInvalidRequest = errors.New("binding: invalid request envelope")
	// ErrUnsupportedOperation 表示未知操作名。
	ErrUnsupportedOperation = errors.New("binding: unsupported operation")
	// ErrStaleEpoch 表示请求携带的 sessionEpoch 低于当前代际。
	ErrStaleEpoch = errors.New("binding: stale session epoch")
	// ErrNotOpened 表示尚未通过 open_local 解锁账号库。
	ErrNotOpened = errors.New("binding: local store not opened")
)

// 支持的跨桥操作名。
const (
	OpOpenLocal     = "open_local"
	OpConnect       = "connect"
	OpResume        = "resume"
	OpConversations = "conversations"
	OpMessages      = "messages"
	OpEnqueueText   = "enqueue_text"
	OpMarkRead      = "mark_read"
	OpLogout        = "logout"
	OpGetDraft      = "get_draft"
	OpSetDraft      = "set_draft"
)

// 跨桥事件类型。
const (
	EventRequestResult       = "request_result"
	EventMessagesChanged     = "messages_changed"
	EventConversationUpdated = "conversation_updated"
	EventForceLogout         = "force_logout"
	EventAuthError           = "auth_error"
	EventResyncRequired      = "resync_required"
	EventSessionState        = "session_state"
)

// Config 描述 Start 接收的绑定配置。
type Config struct {
	BaseDir       string `json:"baseDir"`
	QueueCapacity int    `json:"queueCapacity,omitempty"`
	CoalesceMs    int    `json:"coalesceMs,omitempty"`
}

// RequestEnvelope 是原生层通过 Submit 提交的统一请求信封。
type RequestEnvelope struct {
	Version      int             `json:"version"`
	SessionEpoch int64           `json:"sessionEpoch"`
	RequestID    string          `json:"requestID"`
	Operation    string          `json:"operation"`
	Payload      json.RawMessage `json:"payload,omitempty"`
}

// ErrorPayload 跨桥保留 IMError 的结构化错误语义。
type ErrorPayload struct {
	Code       int    `json:"code"`
	Action     string `json:"action"`
	Message    string `json:"message"`
	RequestID  string `json:"requestID,omitempty"`
	RetryAfter int    `json:"retryAfter,omitempty"`
	HTTPStatus int    `json:"httpStatus,omitempty"`
}

// EventEnvelope 是 Go Core 经 EventSink.OnEvent 推送给原生层的统一事件信封。
type EventEnvelope struct {
	Version        int             `json:"version"`
	Type           string          `json:"type"`
	SessionEpoch   int64           `json:"sessionEpoch"`
	Revision       int64           `json:"revision"`
	RequestID      string          `json:"requestID,omitempty"`
	ConversationID string          `json:"conversationID,omitempty"`
	AffectedIDs    []string        `json:"affectedIDs,omitempty"`
	OK             bool            `json:"ok,omitempty"`
	Cancelled      bool            `json:"cancelled,omitempty"`
	Error          *ErrorPayload   `json:"error,omitempty"`
	Payload        json.RawMessage `json:"payload,omitempty"`
}

// isHighPriorityEvent 标识不可合并、不可丢弃的高优先级事件。
func isHighPriorityEvent(eventType string) bool {
	switch eventType {
	case EventForceLogout, EventAuthError, EventRequestResult:
		return true
	default:
		return false
	}
}

func errorToPayload(requestID string, err error) *ErrorPayload {
	if err == nil {
		return nil
	}
	var imErr *sdktypes.IMError
	if errors.As(err, &imErr) {
		return &ErrorPayload{
			Code:       imErr.Code,
			Action:     string(imErr.Action),
			Message:    imErr.Message,
			RequestID:  requestID,
			RetryAfter: imErr.RetryAfter,
			HTTPStatus: imErr.HTTPStatus,
		}
	}
	return &ErrorPayload{
		Code:      -1,
		Action:    string(sdktypes.ErrorActionUnknown),
		Message:   err.Error(),
		RequestID: requestID,
	}
}

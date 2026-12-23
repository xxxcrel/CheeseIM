package core

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"strings"

	"github.com/cheeseim/cheeseim-go-sdk/transport/httpapi"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

// BridgeError 描述从 Go Core 传向 UI 壳（Wails / IPC）的结构化错误元数据，保留数字码与 requestId。
type BridgeError struct {
	Code       int    `json:"code,omitempty"`
	ErrorName  string `json:"errorName,omitempty"`
	RequestID  string `json:"requestId,omitempty"`
	HTTPStatus int    `json:"httpStatus,omitempty"`
	Kind       string `json:"kind,omitempty"`
	Message    string `json:"message,omitempty"`
}

func isSyntheticSDKMessage(message string, code, httpStatus int) bool {
	trimmed := strings.TrimSpace(message)
	if trimmed == "" {
		return true
	}
	if httpStatus > 0 && trimmed == "HTTP "+strings.TrimSpace(strings.TrimPrefix(trimmed, "HTTP ")) && strings.HasPrefix(trimmed, "HTTP ") {
		return true
	}
	if code > 0 && strings.HasPrefix(trimmed, "Protocol error (") {
		return true
	}
	return false
}

func isNetworkLikeError(err error) bool {
	if err == nil {
		return false
	}
	var netErr net.Error
	if errors.As(err, &netErr) {
		return true
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "connection refused") ||
		strings.Contains(msg, "dial tcp") ||
		strings.Contains(msg, "i/o timeout") ||
		strings.Contains(msg, "broken pipe") ||
		strings.Contains(msg, "connection reset") ||
		strings.Contains(msg, "no such host") ||
		strings.Contains(msg, "network is unreachable") ||
		strings.Contains(msg, "not connected")
}

// ExtractBridgeError 从 Go SDK 错误中提取可跨进程/跨 WebView 传递的结构化错误字段。
func ExtractBridgeError(err error) BridgeError {
	if err == nil {
		return BridgeError{Kind: "unknown"}
	}

	var imErr *sdktypes.IMError
	if errors.As(err, &imErr) {
		msg := strings.TrimSpace(imErr.Message)
		if isSyntheticSDKMessage(msg, imErr.Code, imErr.HTTPStatus) {
			msg = ""
		}
		return BridgeError{
			Code:       imErr.Code,
			ErrorName:  imErr.Name,
			RequestID:  imErr.RequestID,
			HTTPStatus: imErr.HTTPStatus,
			Kind:       "platform",
			Message:    msg,
		}
	}

	var statusErr *httpapi.UnexpectedStatusError
	if errors.As(err, &statusErr) {
		return BridgeError{
			Code:       0,
			RequestID:  statusErr.RequestID,
			HTTPStatus: statusErr.StatusCode,
			Kind:       "non_json",
		}
	}

	if isNetworkLikeError(err) {
		return BridgeError{
			Kind: "network",
		}
	}

	return BridgeError{
		Kind:    "unknown",
		Message: strings.TrimSpace(err.Error()),
	}
}

// MarshalBridgeError 将 Go 错误序列化为 Wails v3 MarshalError 所需的 JSON 字节切片。
func MarshalBridgeError(err error) []byte {
	if err == nil {
		return nil
	}
	raw, marshalErr := json.Marshal(ExtractBridgeError(err))
	if marshalErr != nil {
		return nil
	}
	return raw
}

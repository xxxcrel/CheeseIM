package types

//go:generate node ../../../scripts/generate-error-catalog.mjs

import (
	"fmt"
	"strings"
)

// FieldError 描述 HTTP 参数校验失败时返回的单个字段级错误。
type FieldError struct {
	Field string `json:"field"`
	Code  string `json:"code"`
}

// IMError 表示来自服务端长连接或 HTTP 平台接口的结构化业务错误。
// 可通过 errors.As(err, &imErr) 提取，并通过 Err / Unwrap 保持底层 sentinel 错误语义。
type IMError struct {
	Code        int          `json:"code"`
	Name        string       `json:"name,omitempty"`
	Action      ErrorAction  `json:"action"`
	Message     string       `json:"message,omitempty"`
	RequestID   string       `json:"requestId,omitempty"`
	HTTPStatus  int          `json:"httpStatus,omitempty"`
	RetryAfter  int          `json:"retryAfter,omitempty"`
	FieldErrors []FieldError `json:"fieldErrors,omitempty"`
	Err         error        `json:"-"`
}

// NewIMError 按公共错误契约构造结构化 IMError；未知数字码保留原值并将 Action 置为 ErrorActionUnknown。
func NewIMError(code int, message, requestID string, httpStatus int) *IMError {
	spec, ok := LookupErrorSpec(code)
	name := ""
	action := ErrorActionUnknown
	if ok {
		name = spec.Name
		action = spec.Action
	}
	return &IMError{
		Code:       code,
		Name:       name,
		Action:     action,
		Message:    message,
		RequestID:  requestID,
		HTTPStatus: httpStatus,
	}
}

// Error 返回不包含底层敏感负载或原始字节的稳定诊断文本。
func (e *IMError) Error() string {
	if e == nil {
		return "<nil>"
	}
	var b strings.Builder
	fmt.Fprintf(&b, "im error code=%d", e.Code)
	if e.Name != "" {
		fmt.Fprintf(&b, " name=%s", e.Name)
	}
	action := e.Action
	if action == "" {
		action = ErrorActionUnknown
	}
	fmt.Fprintf(&b, " action=%s", action)
	if e.HTTPStatus > 0 {
		fmt.Fprintf(&b, " httpStatus=%d", e.HTTPStatus)
	}
	if e.RequestID != "" {
		fmt.Fprintf(&b, " requestId=%s", e.RequestID)
	}
	if e.Message != "" {
		fmt.Fprintf(&b, ": %s", e.Message)
	}
	return b.String()
}

// Unwrap 返回被包装的底层错误以支持 errors.Is 语义。
func (e *IMError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Err
}

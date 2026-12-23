package ui

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strings"

	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheeseim-go-sdk/transport/httpapi"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	fallbackGenericError = "Operation failed. Please try again."
	fallbackUnknownError = "Request failed. Please verify the result and try again."
	fallbackNetworkError = "Network connection is unavailable. Please check your network and try again."
	fallbackProxyError   = "Service gateway returned an unexpected response. Please try again later."
)

func sanitizeTrustedSDKMessage(message string, code, httpStatus int) string {
	trimmed := strings.TrimSpace(message)
	if trimmed == "" {
		return ""
	}
	if httpStatus > 0 && trimmed == fmt.Sprintf("HTTP %d", httpStatus) {
		return ""
	}
	if code > 0 && trimmed == fmt.Sprintf("Protocol error (%d)", code) {
		return ""
	}
	return trimmed
}

func isBoxNetworkError(err error) bool {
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

// ExtractErrorMeta 从 Go SDK 错误中提取结构化错误元数据，保留数字码与 requestId。
func ExtractErrorMeta(err error) domain.ErrorMeta {
	if err == nil {
		return domain.ErrorMeta{Kind: "unknown"}
	}

	var imErr *sdktypes.IMError
	if errors.As(err, &imErr) {
		return domain.ErrorMeta{
			Code:           imErr.Code,
			ErrorName:      imErr.Name,
			RequestID:      imErr.RequestID,
			HTTPStatus:     imErr.HTTPStatus,
			Kind:           "platform",
			TrustedMessage: sanitizeTrustedSDKMessage(imErr.Message, imErr.Code, imErr.HTTPStatus),
		}
	}

	var statusErr *httpapi.UnexpectedStatusError
	if errors.As(err, &statusErr) {
		return domain.ErrorMeta{
			RequestID:  statusErr.RequestID,
			HTTPStatus: statusErr.StatusCode,
			Kind:       "non_json",
		}
	}

	if isBoxNetworkError(err) {
		return domain.ErrorMeta{
			Kind: "network",
		}
	}

	return domain.ErrorMeta{
		Kind:           "unknown",
		TrustedMessage: strings.TrimSpace(err.Error()),
	}
}

func lookupErrorTableValue(tables map[LocaleName]map[string]string, locale LocaleName, key string) (string, bool) {
	if tables == nil || key == "" {
		return "", false
	}
	if tbl, ok := tables[locale]; ok {
		if val := strings.TrimSpace(tbl[key]); val != "" {
			return val, true
		}
	}
	return "", false
}

func resolveLocalGenericError(locale LocaleName, meta domain.ErrorMeta, tables map[LocaleName]map[string]string) string {
	genericKey := "GENERIC_ERROR"
	switch {
	case meta.Kind == "network":
		genericKey = "NETWORK_ERROR"
	case meta.Kind == "non_json":
		genericKey = "PROXY_ERROR"
	case meta.Code > 0:
		genericKey = "UNKNOWN"
	}

	if val, ok := lookupErrorTableValue(tables, locale, genericKey); ok {
		return val
	}
	if val, ok := lookupErrorTableValue(tables, LocaleEnUS, genericKey); ok {
		return val
	}
	if val, ok := lookupErrorTableValue(tables, locale, "GENERIC_ERROR"); ok {
		return val
	}
	if val, ok := lookupErrorTableValue(tables, LocaleEnUS, "GENERIC_ERROR"); ok {
		return val
	}
	switch genericKey {
	case "NETWORK_ERROR":
		return fallbackNetworkError
	case "PROXY_ERROR":
		return fallbackProxyError
	case "UNKNOWN":
		return fallbackUnknownError
	default:
		return fallbackGenericError
	}
}

// ResolveErrorMessage 严格按「当前语言 → en-US → 可信平台安全提示 → 本地通用错误」顺序解析展示文案。
func ResolveErrorMessage(locale LocaleName, meta domain.ErrorMeta, customTables ...map[LocaleName]map[string]string) string {
	tables := errorI18nCatalog
	if len(customTables) > 0 && customTables[0] != nil {
		tables = customTables[0]
	}

	key := ""
	switch meta.Kind {
	case "network":
		key = "NETWORK_ERROR"
	case "non_json":
		key = "PROXY_ERROR"
	default:
		if meta.ErrorKey != "" {
			key = meta.ErrorKey
		} else if meta.Code > 0 {
			if mapped, ok := errorCodeKeyByCode[meta.Code]; ok {
				key = mapped
			} else if meta.ErrorName != "" {
				key = meta.ErrorName
			}
		} else if meta.ErrorName != "" {
			key = meta.ErrorName
		}
	}

	if val, ok := lookupErrorTableValue(tables, locale, key); ok {
		return val
	}
	if val, ok := lookupErrorTableValue(tables, LocaleEnUS, key); ok {
		return val
	}
	if msg := strings.TrimSpace(meta.TrustedMessage); msg != "" {
		return msg
	}
	return resolveLocalGenericError(locale, meta, tables)
}

// FormatErrorDisplay 格式化面向 TUI 的错误展示文本，保留未知数字码、HTTP 状态与 requestId。
func FormatErrorDisplay(locale LocaleName, meta domain.ErrorMeta, customTables ...map[LocaleName]map[string]string) string {
	msg := ResolveErrorMessage(locale, meta, customTables...)
	var metaParts []string
	_, hasKnownCode := errorCodeKeyByCode[meta.Code]
	if meta.Code > 0 && !hasKnownCode {
		metaParts = append(metaParts, fmt.Sprintf("code=%d", meta.Code))
	}
	if meta.Kind == "non_json" && meta.HTTPStatus >= 400 {
		metaParts = append(metaParts, fmt.Sprintf("HTTP %d", meta.HTTPStatus))
	}
	if meta.RequestID != "" {
		metaParts = append(metaParts, fmt.Sprintf("requestId=%s", meta.RequestID))
	}
	if len(metaParts) == 0 {
		return msg
	}
	return fmt.Sprintf("%s (%s)", msg, strings.Join(metaParts, ", "))
}

var previewI18nCatalog = map[LocaleName]map[string]string{
	LocaleEnUS: {
		"SYSTEM":      "System notification",
		"REVOKE_SELF": "You recalled a message",
		"REVOKE_PEER": "Recalled a message",
		"IMAGE":       "[Image]",
		"VOICE":       "[Voice]",
		"VIDEO":       "[Video]",
		"FILE":        "[File]",
		"LOCATION":    "[Location]",
	},
	LocaleZhCN: {
		"SYSTEM":      "系统通知",
		"REVOKE_SELF": "你撤回了一条消息",
		"REVOKE_PEER": "对方撤回了一条消息",
		"IMAGE":       "[图片]",
		"VOICE":       "[语音]",
		"VIDEO":       "[视频]",
		"FILE":        "[文件]",
		"LOCATION":    "[位置]",
	},
}

// ResolvePreviewText 按结构化 MessagePreviewType 渲染多语言预览文案；
// 对于 FILE 类型保留服务端附带的文件名，仅本地化前缀。
func ResolvePreviewText(locale LocaleName, previewType string, isSelf bool, fallbackText string) string {
	rawType := strings.ToUpper(strings.TrimSpace(previewType))
	fallback := strings.TrimSpace(fallbackText)
	if rawType == "" || rawType == "TEXT" {
		return fallback
	}
	if locale != LocaleZhCN && locale != LocaleEnUS {
		locale = LocaleEnUS
	}

	if rawType == "REVOKE" {
		key := "REVOKE_PEER"
		if isSelf {
			key = "REVOKE_SELF"
		}
		if val, ok := lookupErrorTableValue(previewI18nCatalog, locale, key); ok {
			return val
		}
		if val, ok := lookupErrorTableValue(previewI18nCatalog, LocaleEnUS, key); ok {
			return val
		}
		return fallback
	}

	if rawType == "FILE" {
		fileLabel, ok := lookupErrorTableValue(previewI18nCatalog, locale, "FILE")
		if !ok {
			fileLabel = "[File]"
		}
		for _, prefix := range []string{"[File]", "[文件]"} {
			if strings.HasPrefix(fallback, prefix) {
				rest := strings.TrimSpace(strings.TrimPrefix(fallback, prefix))
				if rest != "" {
					return fileLabel + " " + rest
				}
			}
		}
		return fileLabel
	}

	if val, ok := lookupErrorTableValue(previewI18nCatalog, locale, rawType); ok {
		return val
	}
	if val, ok := lookupErrorTableValue(previewI18nCatalog, LocaleEnUS, rawType); ok {
		return val
	}
	return fallback
}

func resolveConversationPreview(conv domain.ConversationSummary, locale LocaleName, selfUserID string) string {
	fallback := strings.TrimSpace(conv.LastMessagePreview)
	if strings.TrimSpace(conv.LastMessagePreviewType) == "" {
		return fallback
	}
	isSelf := false
	if strings.TrimSpace(conv.LastMessageSenderID) != "" {
		isSelf = selfUserID != "" && conv.LastMessageSenderID == selfUserID
	} else {
		isSelf = fallback == "你撤回了一条消息" || fallback == "You recalled a message"
	}
	return ResolvePreviewText(locale, conv.LastMessagePreviewType, isSelf, fallback)
}

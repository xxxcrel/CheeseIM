package ui

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"

	tea "github.com/charmbracelet/bubbletea"
	"github.com/cheeseim/cheesebox/internal/config"
	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheesebox/internal/store"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	"github.com/cheeseim/cheeseim-go-sdk/transport/httpapi"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestErrorI18nCatalogMatchesContractAndFallbackOrder(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "contracts", "errors", "error-codes.json"))
	if err != nil {
		t.Fatalf("read contract error-codes.json: %v", err)
	}
	var specs []struct {
		Code int    `json:"code"`
		Name string `json:"name"`
	}
	if err := json.Unmarshal(raw, &specs); err != nil {
		t.Fatalf("unmarshal error-codes.json: %v", err)
	}
	if len(specs) != 36 {
		t.Fatalf("contract specs len = %d, want 36", len(specs))
	}

	for _, spec := range specs {
		if got := errorCodeKeyByCode[spec.Code]; got != spec.Name {
			t.Fatalf("errorCodeKeyByCode[%d] = %q, want %q", spec.Code, got, spec.Name)
		}
		if strings.TrimSpace(errorI18nCatalog[LocaleZhCN][spec.Name]) == "" {
			t.Fatalf("missing zh-CN translation for %s", spec.Name)
		}
		if strings.TrimSpace(errorI18nCatalog[LocaleEnUS][spec.Name]) == "" {
			t.Fatalf("missing en-US translation for %s", spec.Name)
		}
	}

	custom := map[LocaleName]map[string]string{
		LocaleZhCN: {
			"GENERIC_ERROR": "本地通用错误",
			"ONLY_ZH":       "仅中文",
		},
		LocaleEnUS: {
			"GENERIC_ERROR": "Local generic error",
			"ONLY_EN":       "English fallback",
		},
	}

	if got := ResolveErrorMessage(LocaleZhCN, domain.ErrorMeta{ErrorKey: "ONLY_ZH", TrustedMessage: "safe"}, custom); got != "仅中文" {
		t.Fatalf("current locale step failed: got %q", got)
	}
	if got := ResolveErrorMessage(LocaleZhCN, domain.ErrorMeta{ErrorKey: "ONLY_EN", TrustedMessage: "safe"}, custom); got != "English fallback" {
		t.Fatalf("en-US fallback step failed: got %q", got)
	}
	if got := ResolveErrorMessage(LocaleZhCN, domain.ErrorMeta{ErrorKey: "MISSING_BOTH", TrustedMessage: "safe"}, custom); got != "safe" {
		t.Fatalf("trusted message fallback step failed: got %q", got)
	}
	if got := ResolveErrorMessage(LocaleZhCN, domain.ErrorMeta{ErrorKey: "MISSING_BOTH"}, custom); got != "本地通用错误" {
		t.Fatalf("local generic fallback step failed: got %q", got)
	}
}

func TestExtractAndFormatErrorMeta(t *testing.T) {
	imErr := sdktypes.NewIMError(sdktypes.ErrorCodeMsgSendFailed, "Message could not be sent.", "req-1004", 0)
	meta := ExtractErrorMeta(imErr)
	if meta.Code != 1004 || meta.RequestID != "req-1004" {
		t.Fatalf("ExtractErrorMeta(imErr) = %+v", meta)
	}
	zh := FormatErrorDisplay(LocaleZhCN, meta)
	en := FormatErrorDisplay(LocaleEnUS, meta)
	if !strings.Contains(zh, "消息发送失败") || !strings.Contains(zh, "requestId=req-1004") {
		t.Fatalf("zh display = %q", zh)
	}
	if !strings.Contains(en, "Message could not be sent.") || !strings.Contains(en, "requestId=req-1004") {
		t.Fatalf("en display = %q", en)
	}

	unknownErr := sdktypes.NewIMError(9999, "Protocol error (9999)", "req-9999", 502)
	unknownMeta := ExtractErrorMeta(unknownErr)
	if unknownDisplay := FormatErrorDisplay(LocaleZhCN, unknownMeta); !strings.Contains(unknownDisplay, "code=9999") || !strings.Contains(unknownDisplay, "requestId=req-9999") {
		t.Fatalf("unknown display = %q", unknownDisplay)
	}

	proxyErr := &httpapi.UnexpectedStatusError{StatusCode: 502, RequestID: "gw-502", Err: httpapi.ErrInvalidErrorResponse}
	proxyMeta := ExtractErrorMeta(proxyErr)
	if proxyDisplay := FormatErrorDisplay(LocaleEnUS, proxyMeta); !strings.Contains(proxyDisplay, "HTTP 502") || !strings.Contains(proxyDisplay, "unexpected response") {
		t.Fatalf("proxy display = %q", proxyDisplay)
	}

	netErr := &net.OpError{Op: "dial", Net: "tcp", Err: errors.New("connection refused")}
	netMeta := ExtractErrorMeta(netErr)
	if netDisplay := FormatErrorDisplay(LocaleZhCN, netMeta); !strings.Contains(netDisplay, "网络连接不可用") {
		t.Fatalf("network display = %q", netDisplay)
	}
	if netDisplayEn := FormatErrorDisplay(LocaleEnUS, netMeta); !strings.Contains(netDisplayEn, "Network connection is unavailable") {
		t.Fatalf("network en display = %q", netDisplayEn)
	}

	_ = context.DeadlineExceeded
}

func TestRootModelLocaleSwitchRerendersErrorWithoutReconnect(t *testing.T) {
	dir := t.TempDir()
	withUserStoreFactory(t, func(userID string) (engine.Store, error) {
		return store.NewJSONEngineStoreForUser(dir, userID)
	})

	client := newFakeSDKClient("user-1")
	model := NewRootModel(config.RuntimeConfig{DeviceID: "dev-1"}, client)
	defer model.engine.Logout()

	// 1. 登录态之前收到 IMError，Ctrl+L 切换中英文直接重渲染而不重连
	updated, _ := model.Update(loginErrorMsg{
		err: sdktypes.NewIMError(sdktypes.ErrorCodeAuthenticationFailed, "Authentication failed.", "auth-1009", 401),
	})
	model = updated.(RootModel)
	if !strings.Contains(model.login.View(), "身份认证失败") {
		t.Fatalf("login view zh = %q", model.login.View())
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyCtrlL})
	model = updated.(RootModel)
	if model.locale != LocaleEnUS {
		t.Fatalf("locale = %q, want en-US", model.locale)
	}
	if !strings.Contains(model.login.View(), "Authentication failed.") {
		t.Fatalf("login view en = %q", model.login.View())
	}

	// 2. 登录后应用内错误，Ctrl+L 切换语言直接重渲染 Toast
	model.appStore.SetCurrentUserID("user-1")
	model.appStore.SetConnectionStatus(domain.ConnectionStatusConnected)
	updated, _ = model.Update(appErrorMsg{
		err: sdktypes.NewIMError(sdktypes.ErrorCodeServiceMaintenance, "Maintenance", "send-1901", 0),
	})
	model = updated.(RootModel)
	if !strings.Contains(model.appStore.Toast.Message, "Service is temporarily under maintenance.") {
		t.Fatalf("toast en = %q", model.appStore.Toast.Message)
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyCtrlL})
	model = updated.(RootModel)
	if model.locale != LocaleZhCN {
		t.Fatalf("locale = %q, want zh-CN", model.locale)
	}
	if !strings.Contains(model.appStore.Toast.Message, "维护只读") {
		t.Fatalf("toast zh after toggle = %q", model.appStore.Toast.Message)
	}
}

func TestPreviewI18nCatalogAndAppModelLocaleSwitch(t *testing.T) {
	cases := []struct {
		previewType string
		isSelf      bool
		fallback    string
		wantZh      string
		wantEn      string
	}{
		{"SYSTEM", false, "", "系统通知", "System notification"},
		{"REVOKE", true, "", "你撤回了一条消息", "You recalled a message"},
		{"REVOKE", false, "", "对方撤回了一条消息", "Recalled a message"},
		{"IMAGE", false, "", "[图片]", "[Image]"},
		{"VOICE", false, "", "[语音]", "[Voice]"},
		{"VIDEO", false, "", "[视频]", "[Video]"},
		{"FILE", false, "[File] report.pdf", "[文件] report.pdf", "[File] report.pdf"},
		{"FILE", false, "[文件] design.zip", "[文件] design.zip", "[File] design.zip"},
		{"LOCATION", false, "", "[位置]", "[Location]"},
	}

	for _, tc := range cases {
		if gotZh := ResolvePreviewText(LocaleZhCN, tc.previewType, tc.isSelf, tc.fallback); gotZh != tc.wantZh {
			t.Fatalf("ResolvePreviewText(zh-CN, %q, isSelf=%v) = %q, want %q", tc.previewType, tc.isSelf, gotZh, tc.wantZh)
		}
		if gotEn := ResolvePreviewText(LocaleEnUS, tc.previewType, tc.isSelf, tc.fallback); gotEn != tc.wantEn {
			t.Fatalf("ResolvePreviewText(en-US, %q, isSelf=%v) = %q, want %q", tc.previewType, tc.isSelf, gotEn, tc.wantEn)
		}
	}

	appStore := store.New()
	appStore.SetCurrentUserID("u100")
	appStore.SetActiveConversation("s:u100:u200")
	appStore.UpsertConversation(domain.ConversationSummary{
		ConversationID:         "s:u100:u200",
		Title:                  "Bob",
		LastMessagePreview:     "[文件] spec.pdf",
		LastMessagePreviewType: "FILE",
		LastMessageSenderID:    "u200",
		LastMessageTime:        1700000100000,
	})
	appStore.SetMessages("s:u100:u200", []domain.MessageItem{
		{ID: "m1", SenderID: "u100", Content: "", PreviewType: "REVOKE", Revoked: true, Self: true, SendTime: 1700000000000},
		{ID: "m2", SenderID: "u200", Content: "", PreviewType: "SYSTEM", Self: false, SendTime: 1700000060000},
	})

	model := NewAppModel(appStore, config.RuntimeConfig{})

	listZh := model.conversationsListView(defaultTheme(), 32, 10)
	chatZh := model.chatView(defaultTheme(), 70, 20)
	if !strings.Contains(listZh, "[文件] spec.pdf") {
		t.Fatalf("zh conv list missing file preview:\n%s", listZh)
	}
	if !strings.Contains(chatZh, "你撤回了一条消息") || !strings.Contains(chatZh, "系统通知") {
		t.Fatalf("zh chat view missing preview text:\n%s", chatZh)
	}

	model.locale = LocaleEnUS
	listEn := model.conversationsListView(defaultTheme(), 32, 10)
	chatEn := model.chatView(defaultTheme(), 70, 20)
	if !strings.Contains(listEn, "[File] spec.pdf") {
		t.Fatalf("en conv list missing file preview:\n%s", listEn)
	}
	if !strings.Contains(chatEn, "You recalled a message") || !strings.Contains(chatEn, "System notification") {
		t.Fatalf("en chat view missing preview text:\n%s", chatEn)
	}
}

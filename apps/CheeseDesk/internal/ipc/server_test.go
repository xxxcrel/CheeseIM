package ipc

import (
	"bufio"
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/core"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestServerPingDefaultsPreferencesAndUnknownMethod(t *testing.T) {
	dir := t.TempDir()
	// macOS sockaddr_un.sun_path 上限 104 字节，测试套接字放在短路径下。
	sockDir, err := os.MkdirTemp("/tmp", "cdipc-")
	if err != nil {
		t.Fatalf("MkdirTemp failed: %v", err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(sockDir) })
	sock := filepath.Join(sockDir, "core.sock")

	cfg := config.Load()
	cfg.DataDir = dir
	cfg.APIBaseURL = "http://127.0.0.1:18079"
	cfg.TCPAddr = "127.0.0.1:5148"

	rt := core.New(cfg)
	defer rt.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	srv := NewServer(rt, sock, cancel)
	if err := srv.Listen(); err != nil {
		t.Fatalf("Listen failed: %v", err)
	}
	defer srv.Close()

	go func() {
		_ = srv.Serve(ctx)
	}()

	conn, err := net.DialTimeout("unix", sock, 2*time.Second)
	if err != nil {
		t.Fatalf("Dial unix failed: %v", err)
	}
	defer conn.Close()

	reader := bufio.NewReader(conn)
	call := func(id uint64, method string, params any) map[string]any {
		t.Helper()
		req := map[string]any{"id": id, "method": method}
		if params != nil {
			req["params"] = params
		}
		b, err := json.Marshal(req)
		if err != nil {
			t.Fatalf("marshal req: %v", err)
		}
		if _, err := conn.Write(append(b, '\n')); err != nil {
			t.Fatalf("write req: %v", err)
		}
		_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		line, err := reader.ReadBytes('\n')
		if err != nil {
			t.Fatalf("read resp: %v", err)
		}
		var out map[string]any
		if err := json.Unmarshal(line, &out); err != nil {
			t.Fatalf("unmarshal resp: %v", err)
		}
		return out
	}

	// 1. system.ping
	ping := call(1, "system.ping", nil)
	res, _ := ping["result"].(map[string]any)
	if res["pong"] != true {
		t.Fatalf("unexpected ping response: %#v", ping)
	}

	// 2. auth.getDefaults
	defaults := call(2, "auth.getDefaults", nil)
	defMap, _ := defaults["result"].(map[string]any)
	if defMap["apiBaseUrl"] != "http://127.0.0.1:18079" || defMap["tcpAddr"] != "127.0.0.1:5148" {
		t.Fatalf("unexpected defaults: %#v", defaults)
	}

	// 3. settings.savePreferences + settings.getPreferences
	saved := call(3, "settings.savePreferences", map[string]any{
		"theme":                "dark",
		"locale":               "en-US",
		"density":              "compact",
		"fontSize":             "lg",
		"sendKey":              "mod_enter",
		"desktopNotifications": true,
		"soundEnabled":         false,
	})
	savedMap, _ := saved["result"].(map[string]any)
	if savedMap["theme"] != "dark" || savedMap["locale"] != "en-US" || savedMap["density"] != "compact" || savedMap["fontSize"] != "lg" {
		t.Fatalf("unexpected saved preferences: %#v", saved)
	}

	// 4. unknown method
	unknown := call(4, "no.such.method", nil)
	errMap, _ := unknown["error"].(map[string]any)
	if errMap["code"] != "method_not_found" {
		t.Fatalf("expected method_not_found, got %#v", unknown)
	}

	// 5. 空切片与零值结果必须序列化为合法 JSON，不得被 omitempty 吞掉
	rawEmptySlice, err := encodeResult([]string(nil))
	if err != nil || string(rawEmptySlice) != "[]" {
		t.Fatalf("expected nil slice to encode as [], got %q err=%v", string(rawEmptySlice), err)
	}
	rawZeroInt, err := encodeResult(0)
	if err != nil || string(rawZeroInt) != "0" {
		t.Fatalf("expected 0 to encode as 0, got %q err=%v", string(rawZeroInt), err)
	}
	respBytes, err := json.Marshal(Response{ID: 99, Result: rawEmptySlice})
	if err != nil || string(respBytes) != `{"id":99,"result":[]}` {
		t.Fatalf("expected result field preserved for empty slice, got %s err=%v", string(respBytes), err)
	}

	// 6. RPCError 透传结构化数字错误码与 requestId
	bridgeErr := core.ExtractBridgeError(sdktypes.NewIMError(sdktypes.ErrorCodeRateLimited, "too many", "ipc-req-1006", 429))
	rpcErr := RPCError{
		Code:       "chat_error",
		ErrorCode:  bridgeErr.Code,
		ErrorName:  bridgeErr.ErrorName,
		RequestID:  bridgeErr.RequestID,
		HTTPStatus: bridgeErr.HTTPStatus,
		Kind:       bridgeErr.Kind,
		Message:    bridgeErr.Message,
	}
	if rpcErr.ErrorCode != 1006 || rpcErr.RequestID != "ipc-req-1006" || rpcErr.HTTPStatus != 429 {
		t.Fatalf("unexpected RPCError metadata: %+v", rpcErr)
	}
}

package tcpim

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	"github.com/cheeseim/cheeseim-go-sdk/types"
	gproto "google.golang.org/protobuf/proto"
)

type wireErrorFixture struct {
	Name      string `json:"name"`
	Code      int    `json:"code"`
	ErrorName string `json:"errorName"`
	Action    string `json:"action"`
	RequestID string `json:"requestId"`
	Message   string `json:"message"`
	TCPFile   string `json:"tcpFile"`
	TCPBase64 string `json:"tcpBase64"`
}

func loadWireErrorFixtures(t *testing.T) []wireErrorFixture {
	t.Helper()
	path := filepath.Join("..", "..", "..", "..", "contracts", "errors", "fixtures", "wire-error-samples.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read wire fixtures: %v", err)
	}
	var fixtures []wireErrorFixture
	if err := json.Unmarshal(raw, &fixtures); err != nil {
		t.Fatalf("unmarshal wire fixtures: %v", err)
	}
	if len(fixtures) == 0 {
		t.Fatal("expected non-empty wire fixtures")
	}
	return fixtures
}

func TestTCPDecodesCrossLanguageErrorFixtures(t *testing.T) {
	fixturesDir := filepath.Join("..", "..", "..", "..", "contracts", "errors", "fixtures")
	fixtures := loadWireErrorFixtures(t)

	for _, fx := range fixtures {
		t.Run(fx.Name, func(t *testing.T) {
			rawBytes, err := base64.StdEncoding.DecodeString(fx.TCPBase64)
			if err != nil {
				t.Fatalf("decode tcpBase64: %v", err)
			}
			if fx.TCPFile != "" {
				fileBytes, ferr := os.ReadFile(filepath.Join(fixturesDir, fx.TCPFile))
				if ferr != nil {
					t.Fatalf("read %s: %v", fx.TCPFile, ferr)
				}
				if string(fileBytes) != string(rawBytes) {
					t.Fatalf("fixture file %s bytes differ from tcpBase64", fx.TCPFile)
				}
			}

			frame, err := DecodeFrame(rawBytes)
			if err != nil {
				t.Fatalf("DecodeFrame() error = %v", err)
			}
			if frame.CommandType != CommandError {
				t.Fatalf("CommandType = %d, want %d", frame.CommandType, CommandError)
			}
			decodedErr := DecodeCommandError(frame.RequestID, frame.Payload)
			var imErr *types.IMError
			if !errors.As(decodedErr, &imErr) {
				t.Fatalf("expected *types.IMError, got %T (%v)", decodedErr, decodedErr)
			}
			if imErr.Code != fx.Code || imErr.Name != fx.ErrorName || string(imErr.Action) != fx.Action ||
				imErr.RequestID != fx.RequestID || imErr.Message != fx.Message {
				t.Fatalf("imErr = %+v, want code=%d name=%s action=%s requestId=%q message=%q",
					imErr, fx.Code, fx.ErrorName, fx.Action, fx.RequestID, fx.Message)
			}

			// 通过 readLoop 验证端到端帧解包与 Event.RequestID 透传。
			clientConn, serverConn := net.Pipe()
			client := NewClient(nil, time.Hour)
			done := make(chan struct{})
			go func() {
				client.readLoop(clientConn)
				close(done)
			}()
			if _, werr := serverConn.Write(rawBytes); werr != nil {
				t.Fatalf("write fixture frame: %v", werr)
			}
			ev := waitEvent(t, client.Events())
			_ = serverConn.Close()
			<-done
			_ = client.Close()

			if ev.Kind != EventError || ev.RequestID != fx.RequestID {
				t.Fatalf("event = %#v, want EventError with requestId=%q", ev, fx.RequestID)
			}
			var evErr *types.IMError
			if !errors.As(ev.Err, &evErr) || evErr.Code != fx.Code || string(evErr.Action) != fx.Action {
				t.Fatalf("ev.Err = %v, want code=%d action=%s", ev.Err, fx.Code, fx.Action)
			}
		})
	}
}

func TestTCPAuthAndCommandActionInvariantAcrossMutatedMessages(t *testing.T) {
	mutatedTexts := []string{"", "Service temporarily read only", "无关中文提示：包含禁言字样"}
	cases := []struct {
		code   int
		action types.ErrorAction
		name   string
	}{
		{code: types.ErrorCodeServiceMaintenance, action: types.ErrorActionBackoff, name: "SERVICE_MAINTENANCE"},
		{code: types.ErrorCodeMsgSendFailed, action: types.ErrorActionReject, name: "MSG_SEND_FAILED"},
		{code: types.ErrorCodeNodeDraining, action: types.ErrorActionReconnect, name: "NODE_DRAINING"},
		{code: types.ErrorCodeRateLimited, action: types.ErrorActionBackoff, name: "RATE_LIMITED"},
	}

	for _, tc := range cases {
		for _, text := range mutatedTexts {
			payload := mustMarshal(t, &pb.ProtoErrorResponse{Code: int32(tc.code), Message: text})
			clientConn, serverConn := net.Pipe()
			client := NewClient(pipeDialer(clientConn), time.Hour)
			go func() {
				frame := mustReadFrame(t, serverConn)
				writeFrame(t, serverConn, CommandError, frame.RequestID, payload)
				_ = serverConn.Close()
			}()

			_, err := client.Connect(context.Background(), "ignored", "tok-1")
			var imErr *types.IMError
			if !errors.As(err, &imErr) {
				t.Fatalf("Connect() err = %v, want *types.IMError", err)
			}
			if imErr.Code != tc.code || imErr.Action != tc.action || imErr.Name != tc.name || imErr.RequestID != "auth" {
				t.Fatalf("text=%q -> imErr = %+v, want code=%d action=%s name=%s", text, imErr, tc.code, tc.action, tc.name)
			}
			_ = client.Close()
		}
	}
}

func TestTCPHandlesTruncatedEmptyCorruptAndUnknownErrorsSafely(t *testing.T) {
	t.Run("truncated frame", func(t *testing.T) {
		fixturesDir := filepath.Join("..", "..", "..", "..", "contracts", "errors", "fixtures")
		raw, err := os.ReadFile(filepath.Join(fixturesDir, "tcp-error-90.bin"))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := DecodeFrame(raw[:len(raw)-5]); !errors.Is(err, ErrTruncatedFrame) {
			t.Fatalf("DecodeFrame(truncated) = %v, want ErrTruncatedFrame", err)
		}
		clientConn, serverConn := net.Pipe()
		client := NewClient(nil, time.Hour)
		go func() {
			client.readLoop(clientConn)
		}()
		_, _ = serverConn.Write(raw[:len(raw)-3])
		_ = serverConn.Close()
		ev := waitEvent(t, client.Events())
		if ev.Kind != EventError || !errors.Is(ev.Err, io.ErrUnexpectedEOF) {
			t.Fatalf("event = %#v, want EventError(ErrUnexpectedEOF)", ev)
		}
		_ = client.Close()
	})

	t.Run("empty and corrupted error payload do not leak raw bytes", func(t *testing.T) {
		if err := DecodeCommandError("r-empty", nil); !errors.Is(err, ErrInvalidErrorPayload) {
			t.Fatalf("empty payload err = %v, want ErrInvalidErrorPayload", err)
		}
		badPayload := []byte{0xff, 0xff, 0xfe, 'R', 'A', 'W', 'B', 'Y', 'T', 'E', 'S'}
		err := DecodeCommandError("r-corrupt", badPayload)
		if !errors.Is(err, ErrInvalidErrorPayload) {
			t.Fatalf("corrupted payload err = %v, want ErrInvalidErrorPayload", err)
		}
		if strings.Contains(err.Error(), "RAWBYTES") {
			t.Fatalf("error message leaked raw bytes: %q", err.Error())
		}
		zeroPayload := mustMarshal(t, &pb.ProtoErrorResponse{Code: 0, Message: "should fail"})
		if err := DecodeCommandError("r-zero", zeroPayload); !errors.Is(err, ErrInvalidErrorPayload) {
			t.Fatalf("zero code err = %v, want ErrInvalidErrorPayload", err)
		}
	})

	t.Run("unknown numeric error code keeps number and sets UNKNOWN action", func(t *testing.T) {
		payload, err := gproto.Marshal(&pb.ProtoErrorResponse{Code: 9876, Message: "custom future code"})
		if err != nil {
			t.Fatal(err)
		}
		decoded := DecodeCommandError("req-9876", payload)
		var imErr *types.IMError
		if !errors.As(decoded, &imErr) {
			t.Fatalf("expected *types.IMError, got %T", decoded)
		}
		if imErr.Code != 9876 || imErr.Name != "" || imErr.Action != types.ErrorActionUnknown || imErr.RequestID != "req-9876" {
			t.Fatalf("imErr = %+v", imErr)
		}
	})
}

package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

type httpErrorFixture struct {
	Name           string            `json:"name"`
	HTTPStatus     int               `json:"httpStatus"`
	Headers        map[string]string `json:"headers"`
	Body           json.RawMessage   `json:"body"`
	BodyJSON       string            `json:"bodyJson"`
	ExpectedCode   int               `json:"expectedCode"`
	ExpectedName   string            `json:"expectedName"`
	ExpectedAction string            `json:"expectedAction"`
}

func loadHTTPErrorFixtures(t *testing.T) []httpErrorFixture {
	t.Helper()
	path := filepath.Join("..", "..", "..", "..", "contracts", "errors", "fixtures", "http-error-samples.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read http fixtures: %v", err)
	}
	var fixtures []httpErrorFixture
	if err := json.Unmarshal(raw, &fixtures); err != nil {
		t.Fatalf("unmarshal http fixtures: %v", err)
	}
	if len(fixtures) == 0 {
		t.Fatal("expected non-empty http fixtures")
	}
	return fixtures
}

func TestHTTPDecodesCrossLanguageErrorFixturesAcrossClientAndMedia(t *testing.T) {
	fixtures := loadHTTPErrorFixtures(t)
	for _, fx := range fixtures {
		t.Run(fx.Name, func(t *testing.T) {
			makeClient := func() *Client {
				client := New("https://example.invalid", time.Second)
				client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
					hdr := make(http.Header)
					for k, v := range fx.Headers {
						hdr.Set(k, v)
					}
					return &http.Response{
						StatusCode: fx.HTTPStatus,
						Header:     hdr,
						Body:       io.NopCloser(strings.NewReader(fx.BodyJSON)),
					}, nil
				})
				return client
			}

			// client.go 路径
			err1 := makeClient().Logout(context.Background(), "tok-1")
			// media.go 路径（通过 CreateMediaUpload 调用 doJSONWithHeaders）
			_, err2 := makeClient().CreateMediaUpload(context.Background(), "tok-1", "idem-1", types.MediaCreateUploadRequest{
				MediaType: "IMAGE", FileName: "a.png", MimeType: "image/png", FileSize: 10,
			})

			for label, err := range map[string]error{"client.go": err1, "media.go": err2} {
				var imErr *types.IMError
				if !errors.As(err, &imErr) {
					t.Fatalf("[%s] expected *types.IMError, got %T (%v)", label, err, err)
				}
				if imErr.Code != fx.ExpectedCode || imErr.Name != fx.ExpectedName ||
					string(imErr.Action) != fx.ExpectedAction || imErr.HTTPStatus != fx.HTTPStatus {
					t.Fatalf("[%s] imErr = %+v, want code=%d name=%s action=%s status=%d",
						label, imErr, fx.ExpectedCode, fx.ExpectedName, fx.ExpectedAction, fx.HTTPStatus)
				}
				if wantReqID := fx.Headers["X-Request-Id"]; wantReqID != "" && imErr.RequestID != wantReqID {
					t.Fatalf("[%s] RequestID = %q, want %q", label, imErr.RequestID, wantReqID)
				}
				if fx.Name == "rate_limited" && imErr.RetryAfter != 60 {
					t.Fatalf("[%s] RetryAfter = %d, want 60", label, imErr.RetryAfter)
				}
				if fx.Name == "validation_invalid_param" {
					if len(imErr.FieldErrors) != 1 || imErr.FieldErrors[0].Field != "groupId" || imErr.FieldErrors[0].Code != "REQUIRED" {
						t.Fatalf("[%s] FieldErrors = %+v", label, imErr.FieldErrors)
					}
				}
			}
		})
	}
}

func TestHTTPErrorActionInvariantAcrossMutatedMessagesAndEdgeCases(t *testing.T) {
	t.Run("mutated message text does not change action", func(t *testing.T) {
		for _, msg := range []string{"", "Rate limit exceeded", "无关中文含禁言提示"} {
			body, _ := json.Marshal(map[string]any{
				"code":      1901,
				"message":   msg,
				"requestId": "req-mut-1",
			})
			client := New("https://example.invalid", time.Second)
			client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
				return &http.Response{
					StatusCode: http.StatusServiceUnavailable,
					Header:     make(http.Header),
					Body:       io.NopCloser(bytes.NewReader(body)),
				}, nil
			})
			err := client.Logout(context.Background(), "tok")
			var imErr *types.IMError
			if !errors.As(err, &imErr) {
				t.Fatalf("expected *types.IMError, got %v", err)
			}
			if imErr.Action != types.ErrorActionBackoff || imErr.Name != "SERVICE_MAINTENANCE" {
				t.Fatalf("msg=%q -> imErr = %+v", msg, imErr)
			}
		}
	})

	t.Run("empty body and HTML proxy error do not leak raw bytes", func(t *testing.T) {
		for _, tc := range []struct {
			name    string
			status  int
			body    string
			wantErr error
		}{
			{name: "empty", status: 502, body: "", wantErr: ErrEmptyErrorResponse},
			{name: "html proxy", status: 502, body: "<html><body>502 Bad Gateway SECRET_PROXY</body></html>", wantErr: ErrInvalidErrorResponse},
			{name: "zero code json", status: 500, body: `{"code":0,"message":"RAW_LEAK"}`, wantErr: ErrInvalidErrorResponse},
		} {
			t.Run(tc.name, func(t *testing.T) {
				client := New("https://example.invalid", time.Second)
				client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
					hdr := make(http.Header)
					hdr.Set("X-Request-Id", "proxy-req-1")
					return &http.Response{
						StatusCode: tc.status,
						Header:     hdr,
						Body:       io.NopCloser(strings.NewReader(tc.body)),
					}, nil
				})
				err := client.Logout(context.Background(), "tok")
				if !errors.Is(err, tc.wantErr) {
					t.Fatalf("err = %v, want errors.Is(_, %v)", err, tc.wantErr)
				}
				var imErr *types.IMError
				if errors.As(err, &imErr) {
					t.Fatalf("did not expect *types.IMError for non-platform body, got %+v", imErr)
				}
				if strings.Contains(err.Error(), "SECRET_PROXY") || strings.Contains(err.Error(), "RAW_LEAK") || strings.Contains(err.Error(), "<html>") {
					t.Fatalf("error leaked raw response body: %q", err.Error())
				}
			})
		}
	})

	t.Run("unknown numeric code retains code and UNKNOWN action", func(t *testing.T) {
		client := New("https://example.invalid", time.Second)
		client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			hdr := make(http.Header)
			hdr.Set("X-Request-Id", "hdr-9999")
			return &http.Response{
				StatusCode: http.StatusBadGateway,
				Header:     hdr,
				Body:       io.NopCloser(strings.NewReader(`{"code":9999,"message":"unrecognized"}`)),
			}, nil
		})
		err := client.Logout(context.Background(), "tok")
		var imErr *types.IMError
		if !errors.As(err, &imErr) {
			t.Fatalf("expected *types.IMError, got %v", err)
		}
		if imErr.Code != 9999 || imErr.Name != "" || imErr.Action != types.ErrorActionUnknown || imErr.RequestID != "hdr-9999" {
			t.Fatalf("imErr = %+v", imErr)
		}
	})

	t.Run("signed storage upload handles error independently", func(t *testing.T) {
		client := New("https://example.invalid", time.Second)
		client.httpClient.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{
				StatusCode: http.StatusForbidden,
				Header:     make(http.Header),
				Body:       io.NopCloser(strings.NewReader(`<Error><Code>AccessDenied</Code></Error>`)),
			}, nil
		})
		_, err := client.UploadToSignedURL(context.Background(), http.MethodPut, "https://oss.example.invalid/obj", nil, []byte("abc"))
		if err == nil {
			t.Fatal("expected upload error")
		}
		var imErr *types.IMError
		if errors.As(err, &imErr) {
			t.Fatalf("signed upload should not parse as platform IMError: %+v", imErr)
		}
		if strings.Contains(err.Error(), "AccessDenied") {
			t.Fatalf("signed upload error should not expose raw XML body: %q", err.Error())
		}
	})
}

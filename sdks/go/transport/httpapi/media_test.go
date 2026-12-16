package httpapi

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestUploadMediaSinglePutAndDownloadVariant(t *testing.T) {
	var mu sync.Mutex
	var uploadedBytes []byte
	var gotIdempotencyKey string
	var gotDownloadVariant string

	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/api/im/media/uploads":
			if r.Header.Get("Authorization") != "Bearer tok-1" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			mu.Lock()
			gotIdempotencyKey = r.Header.Get("Idempotency-Key")
			mu.Unlock()
			_ = json.NewEncoder(w).Encode(types.MediaUploadPlan{
				MediaID:     "med_put_1",
				UploadID:    "upl_put_1",
				UploadMode:  "PUT",
				UploadURL:   "/api/im/media/local-transfer/signed-put-token",
				HTTPMethod:  "PUT",
				Headers:     map[string]string{"Content-Type": "image/png"},
				ExpiresAtMs: time.Now().Add(5 * time.Minute).UnixMilli(),
			})
		case r.Method == http.MethodPut && r.URL.Path == "/api/im/media/local-transfer/signed-put-token":
			if r.Header.Get("Authorization") != "" {
				t.Errorf("signed upload must not send IM Authorization header")
			}
			body, _ := io.ReadAll(r.Body)
			mu.Lock()
			uploadedBytes = body
			mu.Unlock()
			w.Header().Set("ETag", "\"etag-put-1\"")
			w.WriteHeader(http.StatusOK)
		case r.Method == http.MethodPost && r.URL.Path == "/api/im/media/uploads/upl_put_1/complete":
			_ = json.NewEncoder(w).Encode(types.MediaCompleteUploadResult{
				Media: types.MediaObjectInfo{
					MediaID:   "med_put_1",
					MediaType: "IMAGE",
					FileName:  "photo.png",
					MimeType:  "image/png",
					FileSize:  int64(len(uploadedBytes)),
					Status:    "AVAILABLE",
				},
				AttachmentToken:            "att-tok-123",
				AttachmentTokenExpiresAtMs: time.Now().Add(10 * time.Minute).UnixMilli(),
			})
		case r.Method == http.MethodGet && r.URL.Path == "/api/im/media/med_put_1/download":
			mu.Lock()
			gotDownloadVariant = r.URL.Query().Get("variant")
			mu.Unlock()
			_ = json.NewEncoder(w).Encode(types.MediaDownloadGrant{
				MediaID:     "med_put_1",
				Allowed:     true,
				DownloadURL: "/api/im/media/local-transfer/signed-get-thumb",
				ExpiresAtMs: time.Now().Add(10 * time.Minute).UnixMilli(),
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	cli := New(srv.URL, 5*time.Second)
	payload := []byte("\x89PNG\r\n\x1a\nhello-image")
	completed, err := cli.UploadMedia(context.Background(), "tok-1", types.MediaUploadInput{
		MediaType: types.MediaTypeImage,
		FileName:  "photo.png",
		MimeType:  "image/png",
		Data:      payload,
	})
	if err != nil {
		t.Fatalf("UploadMedia PUT failed: %v", err)
	}
	if completed.Media.MediaID != "med_put_1" || completed.AttachmentToken != "att-tok-123" {
		t.Fatalf("unexpected complete result: %+v", completed)
	}
	if !bytes.Equal(uploadedBytes, payload) {
		t.Fatalf("uploaded bytes mismatch")
	}
	if gotIdempotencyKey == "" {
		t.Fatalf("expected Idempotency-Key header on createUpload")
	}

	grant, err := cli.CreateMediaDownloadGrant(context.Background(), "tok-1", "med_put_1", types.MediaVariantThumbnail)
	if err != nil {
		t.Fatalf("CreateMediaDownloadGrant failed: %v", err)
	}
	if gotDownloadVariant != "thumbnail" {
		t.Fatalf("expected variant=thumbnail query param, got %q", gotDownloadVariant)
	}
	if !strings.HasPrefix(grant.DownloadURL, srv.URL+"/api/im/media/local-transfer/") {
		t.Fatalf("expected resolved absolute download URL, got %q", grant.DownloadURL)
	}
}

func TestUploadMediaMultipartAndPreviewFormatting(t *testing.T) {
	var mu sync.Mutex
	partsData := map[string][]byte{}
	var completedParts []types.MediaCompletedPart

	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/api/im/media/uploads":
			_ = json.NewEncoder(w).Encode(types.MediaUploadPlan{
				MediaID:     "med_mp_1",
				UploadID:    "upl_mp_1",
				UploadMode:  "MULTIPART",
				PartSize:    8,
				TotalParts:  3,
				ExpiresAtMs: time.Now().Add(5 * time.Minute).UnixMilli(),
			})
		case r.Method == http.MethodPost && r.URL.Path == "/api/im/media/uploads/upl_mp_1/parts":
			var req struct {
				PartNumbers []int `json:"partNumbers"`
			}
			_ = json.NewDecoder(r.Body).Decode(&req)
			grants := make([]types.MediaUploadPartGrant, 0, len(req.PartNumbers))
			for _, num := range req.PartNumbers {
				grants = append(grants, types.MediaUploadPartGrant{
					PartNumber: num,
					UploadURL:  srv.URL + "/upload-part/" + string(rune('0'+num)),
					HTTPMethod: "PUT",
				})
			}
			_ = json.NewEncoder(w).Encode(grants)
		case r.Method == http.MethodPut && strings.HasPrefix(r.URL.Path, "/upload-part/"):
			body, _ := io.ReadAll(r.Body)
			partKey := strings.TrimPrefix(r.URL.Path, "/upload-part/")
			mu.Lock()
			partsData[partKey] = body
			mu.Unlock()
			w.Header().Set("ETag", "\"etag-"+partKey+"\"")
			w.WriteHeader(http.StatusOK)
		case r.Method == http.MethodPost && r.URL.Path == "/api/im/media/uploads/upl_mp_1/complete":
			var req struct {
				Parts []types.MediaCompletedPart `json:"parts"`
			}
			_ = json.NewDecoder(r.Body).Decode(&req)
			completedParts = req.Parts
			_ = json.NewEncoder(w).Encode(types.MediaCompleteUploadResult{
				Media: types.MediaObjectInfo{
					MediaID:   "med_mp_1",
					MediaType: "FILE",
					FileName:  "report.pdf",
					MimeType:  "application/pdf",
					FileSize:  20,
					Status:    "AVAILABLE",
				},
				AttachmentToken: "att-mp-tok",
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	cli := New(srv.URL, 5*time.Second)
	raw := []byte("01234567abcdefghWXYZ")
	res, err := cli.UploadMedia(context.Background(), "tok-1", types.MediaUploadInput{
		MediaType: types.MediaTypeFile,
		FileName:  "report.pdf",
		MimeType:  "application/pdf",
		Data:      raw,
	})
	if err != nil {
		t.Fatalf("UploadMedia MULTIPART failed: %v", err)
	}
	if res.Media.MediaID != "med_mp_1" || len(completedParts) != 3 {
		t.Fatalf("unexpected multipart completion: res=%+v parts=%+v", res, completedParts)
	}
	if string(partsData["1"]) != "01234567" || string(partsData["2"]) != "abcdefgh" || string(partsData["3"]) != "WXYZ" {
		t.Fatalf("unexpected uploaded chunks: %+v", partsData)
	}

	if got := types.FormatMediaPreview(types.ContentTypeImage, `{"attachmentId":"med_1"}`); got != "[图片]" {
		t.Fatalf("unexpected image preview: %q", got)
	}
	if got := types.FormatMediaPreview(types.ContentTypeFile, `{"attachmentId":"med_2","fileName":"report.pdf"}`); got != "[文件] report.pdf" {
		t.Fatalf("unexpected file preview: %q", got)
	}
}

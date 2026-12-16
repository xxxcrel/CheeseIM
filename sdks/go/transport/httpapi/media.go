package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"

	"github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	mediaPartGrantBatchSize = 20
	mediaMaxUploadWorkers   = 4
)

// CreateMediaUpload 创建媒体上传会话并返回直传或分片上传计划。
func (c *Client) CreateMediaUpload(
	ctx context.Context,
	accessToken string,
	idempotencyKey string,
	req types.MediaCreateUploadRequest,
) (types.MediaUploadPlan, error) {
	headers := map[string]string{}
	if strings.TrimSpace(idempotencyKey) != "" {
		headers["Idempotency-Key"] = strings.TrimSpace(idempotencyKey)
	}
	var resp types.MediaUploadPlan
	if err := c.doJSONWithHeaders(ctx, http.MethodPost, "/api/im/media/uploads", accessToken, headers, req, &resp); err != nil {
		return types.MediaUploadPlan{}, err
	}
	return resp, nil
}

// CreateMediaUploadPartGrants 按需批量申请指定分片号的上传授权（单批上限 20）。
func (c *Client) CreateMediaUploadPartGrants(
	ctx context.Context,
	accessToken string,
	uploadID string,
	partNumbers []int,
) ([]types.MediaUploadPartGrant, error) {
	path := "/api/im/media/uploads/" + url.PathEscape(strings.TrimSpace(uploadID)) + "/parts"
	var resp []types.MediaUploadPartGrant
	if err := c.doJSON(ctx, http.MethodPost, path, accessToken, map[string]any{
		"partNumbers": partNumbers,
	}, &resp); err != nil {
		return nil, err
	}
	return resp, nil
}

// CompleteMediaUpload 幂等完成媒体上传，返回可用媒体信息与短期 attachmentToken。
func (c *Client) CompleteMediaUpload(
	ctx context.Context,
	accessToken string,
	uploadID string,
	parts []types.MediaCompletedPart,
) (types.MediaCompleteUploadResult, error) {
	path := "/api/im/media/uploads/" + url.PathEscape(strings.TrimSpace(uploadID)) + "/complete"
	var body any
	if len(parts) > 0 {
		body = map[string]any{"parts": parts}
	} else {
		body = map[string]any{}
	}
	var resp types.MediaCompleteUploadResult
	if err := c.doJSON(ctx, http.MethodPost, path, accessToken, body, &resp); err != nil {
		return types.MediaCompleteUploadResult{}, err
	}
	return resp, nil
}

// AbortMediaUpload 取消未完成的媒体上传会话。
func (c *Client) AbortMediaUpload(ctx context.Context, accessToken, uploadID string) error {
	path := "/api/im/media/uploads/" + url.PathEscape(strings.TrimSpace(uploadID))
	return c.doJSON(ctx, http.MethodDelete, path, accessToken, nil, nil)
}

// GetMediaObject 查询媒体基础元信息及已就绪衍生版本。
func (c *Client) GetMediaObject(ctx context.Context, accessToken, mediaID string) (types.MediaObjectInfo, error) {
	path := "/api/im/media/" + url.PathEscape(strings.TrimSpace(mediaID))
	var resp types.MediaObjectInfo
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &resp); err != nil {
		return types.MediaObjectInfo{}, err
	}
	return resp, nil
}

// CreateMediaDownloadGrant 获取单条短期下载授权（可选 variant，如 thumbnail）。
func (c *Client) CreateMediaDownloadGrant(
	ctx context.Context,
	accessToken string,
	mediaID string,
	variant types.MediaVariantType,
) (types.MediaDownloadGrant, error) {
	path := "/api/im/media/" + url.PathEscape(strings.TrimSpace(mediaID)) + "/download"
	if v := strings.TrimSpace(string(variant)); v != "" && v != string(types.MediaVariantOriginal) {
		path += "?variant=" + url.QueryEscape(v)
	}
	var resp types.MediaDownloadGrant
	if err := c.doJSON(ctx, http.MethodGet, path, accessToken, nil, &resp); err != nil {
		return types.MediaDownloadGrant{}, err
	}
	resp.DownloadURL = c.ResolveURL(resp.DownloadURL)
	return resp, nil
}

// CreateMediaDownloadGrants 批量获取短期下载授权（单次上限 50）。
func (c *Client) CreateMediaDownloadGrants(
	ctx context.Context,
	accessToken string,
	mediaIDs []string,
	variant types.MediaVariantType,
) ([]types.MediaDownloadGrant, error) {
	body := map[string]any{"mediaIds": mediaIDs}
	if v := strings.TrimSpace(string(variant)); v != "" && v != string(types.MediaVariantOriginal) {
		body["variant"] = v
	}
	var resp []types.MediaDownloadGrant
	if err := c.doJSON(ctx, http.MethodPost, "/api/im/media/download-urls", accessToken, body, &resp); err != nil {
		return nil, err
	}
	for i := range resp {
		if resp[i].DownloadURL != "" {
			resp[i].DownloadURL = c.ResolveURL(resp[i].DownloadURL)
		}
	}
	return resp, nil
}

// DeleteMedia 删除上传者本人的媒体对象。
func (c *Client) DeleteMedia(ctx context.Context, accessToken, mediaID string) error {
	path := "/api/im/media/" + url.PathEscape(strings.TrimSpace(mediaID))
	return c.doJSON(ctx, http.MethodDelete, path, accessToken, nil, nil)
}

// UploadMedia 执行完整媒体上传闭环：申请上传计划 -> 直传对象存储（PUT 或并发 Multipart） -> 完成校验。
func (c *Client) UploadMedia(
	ctx context.Context,
	accessToken string,
	input types.MediaUploadInput,
) (types.MediaCompleteUploadResult, error) {
	if len(input.Data) == 0 {
		return types.MediaCompleteUploadResult{}, fmt.Errorf("media upload data must not be empty")
	}
	if strings.TrimSpace(string(input.MediaType)) == "" {
		return types.MediaCompleteUploadResult{}, fmt.Errorf("mediaType required")
	}
	mimeType := strings.TrimSpace(input.MimeType)
	if mimeType == "" {
		mimeType = http.DetectContentType(input.Data)
	}
	sum := sha256.Sum256(input.Data)
	checksum := hex.EncodeToString(sum[:])

	plan, err := c.CreateMediaUpload(ctx, accessToken, randomIdempotencyKey(), types.MediaCreateUploadRequest{
		MediaType:  string(input.MediaType),
		FileName:   input.FileName,
		MimeType:   mimeType,
		FileSize:   int64(len(input.Data)),
		Checksum:   checksum,
		Width:      input.Width,
		Height:     input.Height,
		DurationMs: input.DurationMs,
	})
	if err != nil {
		return types.MediaCompleteUploadResult{}, err
	}

	var completedParts []types.MediaCompletedPart
	if strings.EqualFold(plan.UploadMode, "MULTIPART") {
		completedParts, err = c.uploadMultipart(ctx, accessToken, plan, input.Data)
	} else {
		_, err = c.UploadToSignedURL(ctx, plan.HTTPMethod, plan.UploadURL, plan.Headers, input.Data)
	}
	if err != nil {
		_ = c.AbortMediaUpload(context.Background(), accessToken, plan.UploadID)
		return types.MediaCompleteUploadResult{}, err
	}

	return c.CompleteMediaUpload(ctx, accessToken, plan.UploadID, completedParts)
}

// UploadToSignedURL 向对象存储短期签名地址直传字节内容，不携带 IM Authorization 令牌。
func (c *Client) UploadToSignedURL(
	ctx context.Context,
	method string,
	rawURL string,
	headers map[string]string,
	data []byte,
) (string, error) {
	targetURL := c.ResolveURL(rawURL)
	httpMethod := strings.TrimSpace(method)
	if httpMethod == "" {
		httpMethod = http.MethodPut
	}
	req, err := http.NewRequestWithContext(ctx, httpMethod, targetURL, bytes.NewReader(data))
	if err != nil {
		return "", fmt.Errorf("new signed upload request: %w", err)
	}
	req.ContentLength = int64(len(data))
	for k, v := range headers {
		if strings.EqualFold(k, "Host") || strings.EqualFold(k, "Content-Length") {
			continue
		}
		req.Header.Set(k, v)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("signed upload request failed: %w", err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode >= http.StatusBadRequest {
		return "", fmt.Errorf("signed upload returned status %d", resp.StatusCode)
	}
	etag := strings.Trim(strings.TrimSpace(resp.Header.Get("ETag")), "\"")
	return etag, nil
}

// ResolveURL 将相对路径（如本地开发 provider 返回的 /api/im/media/local-transfer/{token}）解析为完整地址。
func (c *Client) ResolveURL(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || strings.HasPrefix(trimmed, "http://") || strings.HasPrefix(trimmed, "https://") {
		return trimmed
	}
	if strings.HasPrefix(trimmed, "/") {
		return c.baseURL + trimmed
	}
	return c.baseURL + "/" + trimmed
}

func (c *Client) uploadMultipart(
	ctx context.Context,
	accessToken string,
	plan types.MediaUploadPlan,
	data []byte,
) ([]types.MediaCompletedPart, error) {
	if plan.PartSize <= 0 || plan.TotalParts <= 0 {
		return nil, fmt.Errorf("invalid multipart upload plan: partSize=%d totalParts=%d", plan.PartSize, plan.TotalParts)
	}
	results := make([]types.MediaCompletedPart, 0, plan.TotalParts)
	// 按每批 20 片滚动申请签名并并发上传，避免大文件提前签发的分片 URL 过期。
	for start := 1; start <= plan.TotalParts; start += mediaPartGrantBatchSize {
		end := start + mediaPartGrantBatchSize - 1
		if end > plan.TotalParts {
			end = plan.TotalParts
		}
		nums := make([]int, 0, end-start+1)
		for n := start; n <= end; n++ {
			nums = append(nums, n)
		}
		grants, err := c.CreateMediaUploadPartGrants(ctx, accessToken, plan.UploadID, nums)
		if err != nil {
			return nil, err
		}

		batchResults := make([]types.MediaCompletedPart, len(grants))
		sem := make(chan struct{}, mediaMaxUploadWorkers)
		var wg sync.WaitGroup
		var errMu sync.Mutex
		var firstErr error

		for idx, grant := range grants {
			offset := int64(grant.PartNumber-1) * plan.PartSize
			if offset >= int64(len(data)) {
				return nil, fmt.Errorf("part %d offset exceeds payload size", grant.PartNumber)
			}
			chunkEnd := offset + plan.PartSize
			if chunkEnd > int64(len(data)) {
				chunkEnd = int64(len(data))
			}
			chunk := data[offset:chunkEnd]

			wg.Add(1)
			sem <- struct{}{}
			go func(i int, g types.MediaUploadPartGrant, payload []byte) {
				defer wg.Done()
				defer func() { <-sem }()
				etag, err := c.UploadToSignedURL(ctx, g.HTTPMethod, g.UploadURL, g.Headers, payload)
				if err != nil {
					errMu.Lock()
					if firstErr == nil {
						firstErr = err
					}
					errMu.Unlock()
					return
				}
				batchResults[i] = types.MediaCompletedPart{
					PartNumber: g.PartNumber,
					ETag:       etag,
				}
			}(idx, grant, chunk)
		}
		wg.Wait()
		if firstErr != nil {
			return nil, firstErr
		}
		results = append(results, batchResults...)
	}
	return results, nil
}

func (c *Client) doJSONWithHeaders(
	ctx context.Context,
	method string,
	path string,
	accessToken string,
	extraHeaders map[string]string,
	requestBody any,
	responseBody any,
) error {
	var bodyReader *bytes.Reader
	if requestBody == nil {
		bodyReader = bytes.NewReader(nil)
	} else {
		payload, err := json.Marshal(requestBody)
		if err != nil {
			return fmt.Errorf("marshal request: %w", err)
		}
		bodyReader = bytes.NewReader(payload)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bodyReader)
	if err != nil {
		return fmt.Errorf("new request: %w", err)
	}
	req.Header.Set("Content-Type", "application/json")
	if accessToken != "" {
		req.Header.Set("Authorization", "Bearer "+accessToken)
	}
	for k, v := range extraHeaders {
		req.Header.Set(k, v)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("http request: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode >= http.StatusBadRequest {
		return fmt.Errorf("unexpected status: %d", resp.StatusCode)
	}
	if responseBody == nil {
		return nil
	}
	if err := json.NewDecoder(resp.Body).Decode(responseBody); err != nil {
		return fmt.Errorf("decode response: %w", err)
	}
	return nil
}

func randomIdempotencyKey() string {
	var buf [16]byte
	_, _ = rand.Read(buf[:])
	return "med-" + hex.EncodeToString(buf[:])
}

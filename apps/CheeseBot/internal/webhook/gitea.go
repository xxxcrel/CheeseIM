package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

// VerifyGiteaSignature 使用常数时间 HMAC-SHA256 校验 X-Gitea-Signature（兼容裸 hex 与 sha256= 前缀）。
func VerifyGiteaSignature(secret, signatureHeader string, body []byte) bool {
	if secret == "" || signatureHeader == "" {
		return false
	}
	sigHex := strings.TrimPrefix(strings.TrimSpace(signatureHeader), "sha256=")
	got, err := hex.DecodeString(sigHex)
	if err != nil {
		return false
	}
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write(body)
	return hmac.Equal(mac.Sum(nil), got)
}

// ParseGiteaRepo 提取规范化 Gitea 仓库标识，用于静态白名单匹配。
func ParseGiteaRepo(body []byte) (string, error) {
	var p githubWorkflowRunPayload
	if err := json.Unmarshal(body, &p); err != nil {
		return "", fmt.Errorf("gitea webhook: decode json: %w", err)
	}
	return normalizeRepo(p.Repository.HTMLURL, "gitea.local", p.Repository.FullName)
}

// ParseGiteaWorkflowRun 将 Gitea Actions workflow_run 载荷转换为规范化 CIEvent。
func ParseGiteaWorkflowRun(body []byte) (protocol.CIEvent, error) {
	var p githubWorkflowRunPayload
	if err := json.Unmarshal(body, &p); err != nil {
		return protocol.CIEvent{}, fmt.Errorf("gitea webhook: decode json: %w", err)
	}
	if p.WorkflowRun.ID == 0 {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	status, ok := mapWorkflowStatus(p.WorkflowRun.Status, p.WorkflowRun.Conclusion)
	if !ok {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	project, err := normalizeRepo(p.Repository.HTMLURL, "gitea.local", p.Repository.FullName)
	if err != nil {
		return protocol.CIEvent{}, err
	}
	pipeline := strings.TrimSpace(p.WorkflowRun.Name)
	if pipeline == "" {
		pipeline = "workflow"
	}
	duration := computeDuration(p.WorkflowRun.RunStartedAt, p.WorkflowRun.CreatedAt, p.WorkflowRun.UpdatedAt)
	summary := buildWorkflowSummary(pipeline, p.WorkflowRun.Status, p.WorkflowRun.Conclusion, p.WorkflowRun.HeadBranch)
	return protocol.CIEvent{
		Source:   protocol.SourceGiteaActions,
		Project:  project,
		Pipeline: pipeline,
		Status:   status,
		RunID:    strconv.FormatInt(p.WorkflowRun.ID, 10),
		Version:  p.WorkflowRun.RunNumber,
		Branch:   strings.TrimSpace(p.WorkflowRun.HeadBranch),
		Rev:      strings.TrimSpace(p.WorkflowRun.HeadSHA),
		Duration: duration,
		URL:      strings.TrimSpace(p.WorkflowRun.HTMLURL),
		Summary:  summary,
	}, nil
}

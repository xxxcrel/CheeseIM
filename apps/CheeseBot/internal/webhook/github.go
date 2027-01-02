package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

// ErrIgnoredEvent 表示事件合法但不属于需要通知的状态变更。
var ErrIgnoredEvent = errors.New("webhook: event ignored")

// VerifyGitHubSignature 使用常数时间 HMAC-SHA256 校验 X-Hub-Signature-256。
func VerifyGitHubSignature(secret, signatureHeader string, body []byte) bool {
	if secret == "" || signatureHeader == "" {
		return false
	}
	sigHex := strings.TrimPrefix(strings.TrimSpace(signatureHeader), "sha256=")
	if sigHex == signatureHeader {
		return false
	}
	got, err := hex.DecodeString(sigHex)
	if err != nil {
		return false
	}
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write(body)
	return hmac.Equal(mac.Sum(nil), got)
}

type githubWorkflowRunPayload struct {
	Action     string `json:"action"`
	Repository struct {
		FullName string `json:"full_name"`
		HTMLURL  string `json:"html_url"`
	} `json:"repository"`
	WorkflowRun struct {
		ID           int64  `json:"id"`
		RunNumber    int64  `json:"run_number"`
		Name         string `json:"name"`
		Status       string `json:"status"`
		Conclusion   string `json:"conclusion"`
		HeadBranch   string `json:"head_branch"`
		HeadSHA      string `json:"head_sha"`
		HTMLURL      string `json:"html_url"`
		RunStartedAt string `json:"run_started_at"`
		CreatedAt    string `json:"created_at"`
		UpdatedAt    string `json:"updated_at"`
	} `json:"workflow_run"`
}

// ParseGitHubRepo 仅提取规范化仓库标识，用于在验签前匹配静态白名单规则。
func ParseGitHubRepo(body []byte) (string, error) {
	var p githubWorkflowRunPayload
	if err := json.Unmarshal(body, &p); err != nil {
		return "", fmt.Errorf("github webhook: decode json: %w", err)
	}
	return normalizeRepo(p.Repository.HTMLURL, "github.com", p.Repository.FullName)
}

// ParseGitHubWorkflowRun 将 GitHub Actions workflow_run 载荷转换为规范化 CIEvent。
func ParseGitHubWorkflowRun(body []byte) (protocol.CIEvent, error) {
	var p githubWorkflowRunPayload
	if err := json.Unmarshal(body, &p); err != nil {
		return protocol.CIEvent{}, fmt.Errorf("github webhook: decode json: %w", err)
	}
	if p.WorkflowRun.ID == 0 {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	status, ok := mapWorkflowStatus(p.WorkflowRun.Status, p.WorkflowRun.Conclusion)
	if !ok {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	project, err := normalizeRepo(p.Repository.HTMLURL, "github.com", p.Repository.FullName)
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
		Source:   protocol.SourceGitHubActions,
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

func mapWorkflowStatus(status, conclusion string) (string, bool) {
	st := strings.ToLower(strings.TrimSpace(status))
	cl := strings.ToLower(strings.TrimSpace(conclusion))
	switch st {
	case "completed":
		switch cl {
		case "success":
			return protocol.StatusSucceeded, true
		case "failure", "timed_out", "action_required", "startup_failure":
			return protocol.StatusFailed, true
		case "cancelled", "canceled", "skipped":
			return protocol.StatusCancelled, true
		default:
			return "", false
		}
	case "in_progress", "queued", "requested":
		return protocol.StatusRunning, true
	default:
		return "", false
	}
}

func normalizeRepo(htmlURL, defaultHost, fullName string) (string, error) {
	fn := strings.Trim(strings.TrimSpace(fullName), "/")
	if fn == "" {
		return "", errors.New("webhook: repository full_name is required")
	}
	host := defaultHost
	if raw := strings.TrimSpace(htmlURL); raw != "" {
		if u, err := url.Parse(raw); err == nil && u.Host != "" {
			host = strings.ToLower(u.Host)
		}
	}
	return host + "/" + fn, nil
}

func computeDuration(startedAt, createdAt, updatedAt string) string {
	startStr := strings.TrimSpace(startedAt)
	if startStr == "" {
		startStr = strings.TrimSpace(createdAt)
	}
	endStr := strings.TrimSpace(updatedAt)
	if startStr == "" || endStr == "" {
		return ""
	}
	start, err := time.Parse(time.RFC3339, startStr)
	if err != nil {
		return ""
	}
	end, err := time.Parse(time.RFC3339, endStr)
	if err != nil || !end.After(start) {
		return ""
	}
	return formatDuration(end.Sub(start))
}

func formatDuration(d time.Duration) string {
	secs := int64(d.Seconds())
	if secs <= 0 {
		return ""
	}
	if secs < 60 {
		return fmt.Sprintf("%ds", secs)
	}
	mins := secs / 60
	rem := secs % 60
	if mins < 60 {
		if rem == 0 {
			return fmt.Sprintf("%dm", mins)
		}
		return fmt.Sprintf("%dm%ds", mins, rem)
	}
	hours := mins / 60
	remMins := mins % 60
	if remMins == 0 {
		return fmt.Sprintf("%dh", hours)
	}
	return fmt.Sprintf("%dh%dm", hours, remMins)
}

func buildWorkflowSummary(pipeline, status, conclusion, branch string) string {
	detail := strings.TrimSpace(status)
	if c := strings.TrimSpace(conclusion); c != "" {
		detail = c
	}
	if branch != "" {
		return fmt.Sprintf("%s %s on %s", pipeline, detail, branch)
	}
	return fmt.Sprintf("%s %s", pipeline, detail)
}

package webhook

import (
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"time"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

// VerifyGitLabToken 使用常数时间比对校验 X-Gitlab-Token。
func VerifyGitLabToken(expected, provided string) bool {
	if expected == "" || provided == "" {
		return false
	}
	if len(expected) != len(provided) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(expected), []byte(provided)) == 1
}

type gitlabPipelinePayload struct {
	ObjectKind string `json:"object_kind"`
	Project    struct {
		PathWithNamespace string `json:"path_with_namespace"`
		WebURL            string `json:"web_url"`
	} `json:"project"`
	ObjectAttributes struct {
		ID       int64  `json:"id"`
		Status   string `json:"status"`
		Ref      string `json:"ref"`
		SHA      string `json:"sha"`
		Duration int64  `json:"duration"`
		URL      string `json:"url"`
		Name     string `json:"name"`
	} `json:"object_attributes"`
}

// ParseGitLabRepo 提取规范化 GitLab 仓库标识，用于静态白名单匹配。
func ParseGitLabRepo(body []byte) (string, error) {
	var p gitlabPipelinePayload
	if err := json.Unmarshal(body, &p); err != nil {
		return "", fmt.Errorf("gitlab webhook: decode json: %w", err)
	}
	return normalizeRepo(p.Project.WebURL, "gitlab.com", p.Project.PathWithNamespace)
}

// ParseGitLabPipeline 将 GitLab Pipeline Hook 载荷转换为规范化 CIEvent。
func ParseGitLabPipeline(body []byte) (protocol.CIEvent, error) {
	var p gitlabPipelinePayload
	if err := json.Unmarshal(body, &p); err != nil {
		return protocol.CIEvent{}, fmt.Errorf("gitlab webhook: decode json: %w", err)
	}
	if p.ObjectKind != "" && !strings.EqualFold(p.ObjectKind, "pipeline") {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	if p.ObjectAttributes.ID == 0 {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	status, ok := mapGitLabStatus(p.ObjectAttributes.Status)
	if !ok {
		return protocol.CIEvent{}, ErrIgnoredEvent
	}
	project, err := normalizeRepo(p.Project.WebURL, "gitlab.com", p.Project.PathWithNamespace)
	if err != nil {
		return protocol.CIEvent{}, err
	}
	pipeline := strings.TrimSpace(p.ObjectAttributes.Name)
	if pipeline == "" {
		pipeline = "pipeline"
	}
	duration := ""
	if p.ObjectAttributes.Duration > 0 {
		duration = formatDuration(time.Duration(p.ObjectAttributes.Duration) * time.Second)
	}
	branch := strings.TrimSpace(p.ObjectAttributes.Ref)
	summary := fmt.Sprintf("Pipeline %s", strings.TrimSpace(p.ObjectAttributes.Status))
	if branch != "" {
		summary = fmt.Sprintf("%s on %s", summary, branch)
	}
	return protocol.CIEvent{
		Source:   protocol.SourceGitLabCI,
		Project:  project,
		Pipeline: pipeline,
		Status:   status,
		RunID:    strconv.FormatInt(p.ObjectAttributes.ID, 10),
		Version:  p.ObjectAttributes.ID,
		Branch:   branch,
		Rev:      strings.TrimSpace(p.ObjectAttributes.SHA),
		Duration: duration,
		URL:      strings.TrimSpace(p.ObjectAttributes.URL),
		Summary:  summary,
	}, nil
}

func mapGitLabStatus(status string) (string, bool) {
	switch strings.ToLower(strings.TrimSpace(status)) {
	case "success":
		return protocol.StatusSucceeded, true
	case "failed":
		return protocol.StatusFailed, true
	case "canceled", "cancelled", "skipped":
		return protocol.StatusCancelled, true
	case "running", "pending", "created":
		return protocol.StatusRunning, true
	default:
		return "", false
	}
}

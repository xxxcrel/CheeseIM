package protocol

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

const (
	// HeaderPrefix 为 [CheeseIM CI v1] 协议首行固定前缀。
	HeaderPrefix = "[CheeseIM CI v1] "
	// BodySeparator 为元数据与摘要正文之间的分隔行。
	BodySeparator = "---"
	// FooterMarker 为协议结束标记行。
	FooterMarker = "[End CheeseIM CI]"
	// MaxPayloadBytes 为 UTF-8 编码总字节上限。
	MaxPayloadBytes = 16384
)

const (
	SourceGitHubActions = "github-actions"
	SourceGitLabCI      = "gitlab-ci"
	SourceGiteaActions  = "gitea-actions"
	SourceJenkins       = "jenkins"
	SourceGeneric       = "generic"
)

const (
	StatusFailed    = "failed"
	StatusRecovered = "recovered"
	StatusSucceeded = "succeeded"
	StatusRunning   = "running"
	StatusCancelled = "cancelled"
)

var (
	validSources = map[string]struct{}{
		SourceGitHubActions: {},
		SourceGitLabCI:      {},
		SourceGiteaActions:  {},
		SourceJenkins:       {},
		SourceGeneric:       {},
	}
	validStatuses = map[string]struct{}{
		StatusFailed:    {},
		StatusRecovered: {},
		StatusSucceeded: {},
		StatusRunning:   {},
		StatusCancelled: {},
	}
	hexRevPattern = regexp.MustCompile(`^([0-9a-fA-F]{40}|[0-9a-fA-F]{64})$`)
)

// CIEvent 描述一条规范化的 [CheeseIM CI v1] 流水线事件。
type CIEvent struct {
	Source   string
	Project  string
	Pipeline string
	Status   string
	RunID    string
	Version  int64
	Branch   string
	Rev      string
	Duration string
	URL      string
	Summary  string
}

// Validate 校验事件字段约束、URL 安全性与摘要结束标记限制。
func (e CIEvent) Validate() error {
	if _, ok := validSources[e.Source]; !ok {
		return fmt.Errorf("ci protocol: unsupported source %q", e.Source)
	}
	if _, ok := validStatuses[e.Status]; !ok {
		return fmt.Errorf("ci protocol: unsupported status %q", e.Status)
	}
	if err := validateHeaderField("project", e.Project); err != nil {
		return err
	}
	if err := validateHeaderField("pipeline", e.Pipeline); err != nil {
		return err
	}
	if err := validateSingleLine("run", e.RunID, true); err != nil {
		return err
	}
	if e.Version < 0 {
		return fmt.Errorf("ci protocol: version must be >= 0, got %d", e.Version)
	}
	if err := validateSingleLine("branch", e.Branch, false); err != nil {
		return err
	}
	if e.Rev != "" && !hexRevPattern.MatchString(e.Rev) {
		return fmt.Errorf("ci protocol: invalid rev %q (expect 40 or 64 hex chars)", e.Rev)
	}
	if err := validateSingleLine("duration", e.Duration, false); err != nil {
		return err
	}
	if e.URL != "" {
		if err := ValidateURL(e.URL, nil); err != nil {
			return err
		}
	}
	if e.Summary != "" {
		normalized := strings.ReplaceAll(e.Summary, "\r\n", "\n")
		for _, line := range strings.Split(normalized, "\n") {
			if strings.TrimRight(line, "\r") == FooterMarker {
				return errors.New("ci protocol: summary must not contain standalone end marker")
			}
		}
	}
	return nil
}

// ValidateURL 校验回调链接为无 userinfo、无控制字符的 HTTPS URL；传入 trustedDomains 时限制主机域。
func ValidateURL(rawURL string, trustedDomains []string) error {
	if hasControlChars(rawURL) {
		return errors.New("ci protocol: url contains control characters")
	}
	u, err := url.Parse(rawURL)
	if err != nil {
		return fmt.Errorf("ci protocol: invalid url: %w", err)
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return fmt.Errorf("ci protocol: url scheme must be https, got %q", u.Scheme)
	}
	if u.Host == "" || u.Hostname() == "" {
		return errors.New("ci protocol: url host is required")
	}
	if u.User != nil {
		return errors.New("ci protocol: url must not contain userinfo")
	}
	if len(trustedDomains) > 0 {
		host := strings.ToLower(u.Hostname())
		matched := false
		for _, domain := range trustedDomains {
			d := strings.ToLower(strings.TrimSpace(domain))
			if d == "" {
				continue
			}
			if host == d || strings.HasSuffix(host, "."+d) {
				matched = true
				break
			}
		}
		if !matched {
			return fmt.Errorf("ci protocol: url host %q not in trusted domains", host)
		}
	}
	return nil
}

// DeterministicClientMsgID 计算同一 CI 事件的确定性幂等 ID（严格控制 <= 16 字节以适配 TCP 帧 requestID 上限）。
func DeterministicClientMsgID(ev CIEvent) string {
	ver := ""
	if ev.Version > 0 {
		ver = strconv.FormatInt(ev.Version, 10)
	}
	payload := strings.Join([]string{
		ev.Source,
		ev.Project,
		ev.Pipeline,
		ev.RunID,
		ver,
		ev.Status,
	}, "|")
	sum := sha256.Sum256([]byte(payload))
	return "ci:" + hex.EncodeToString(sum[:])[:13]
}

// FormatCIEvent 将 CIEvent 编码为 [CheeseIM CI v1] 文本并校验总字节上限。
func FormatCIEvent(ev CIEvent) (string, error) {
	if err := ev.Validate(); err != nil {
		return "", err
	}
	var b strings.Builder
	b.WriteString(HeaderPrefix)
	b.WriteString(ev.Source)
	b.WriteString(" · ")
	b.WriteString(ev.Project)
	b.WriteString(" · ")
	b.WriteString(ev.Pipeline)
	b.WriteString(" · ")
	b.WriteString(ev.Status)
	b.WriteByte('\n')

	b.WriteString("run=")
	b.WriteString(ev.RunID)
	b.WriteByte('\n')
	if ev.Version > 0 {
		b.WriteString("version=")
		b.WriteString(strconv.FormatInt(ev.Version, 10))
		b.WriteByte('\n')
	}
	if ev.Branch != "" {
		b.WriteString("branch=")
		b.WriteString(ev.Branch)
		b.WriteByte('\n')
	}
	if ev.Rev != "" {
		b.WriteString("rev=")
		b.WriteString(ev.Rev)
		b.WriteByte('\n')
	}
	if ev.Duration != "" {
		b.WriteString("duration=")
		b.WriteString(ev.Duration)
		b.WriteByte('\n')
	}
	if ev.URL != "" {
		b.WriteString("url=")
		b.WriteString(ev.URL)
		b.WriteByte('\n')
	}
	b.WriteString(BodySeparator)
	b.WriteByte('\n')
	if ev.Summary != "" {
		summary := strings.ReplaceAll(ev.Summary, "\r\n", "\n")
		b.WriteString(summary)
		if !strings.HasSuffix(summary, "\n") {
			b.WriteByte('\n')
		}
	}
	b.WriteString(FooterMarker)

	out := b.String()
	if len(out) > MaxPayloadBytes {
		return "", fmt.Errorf("ci protocol: payload exceeds %d bytes (got %d)", MaxPayloadBytes, len(out))
	}
	return out, nil
}

// ParseCIEvent 解析并校验 [CheeseIM CI v1] 文本消息。
func ParseCIEvent(raw string) (CIEvent, error) {
	if len(raw) > MaxPayloadBytes {
		return CIEvent{}, fmt.Errorf("ci protocol: payload exceeds %d bytes (got %d)", MaxPayloadBytes, len(raw))
	}
	normalized := strings.ReplaceAll(raw, "\r\n", "\n")
	lines := strings.Split(normalized, "\n")
	if len(lines) < 4 {
		return CIEvent{}, errors.New("ci protocol: message too short")
	}
	header := lines[0]
	if !strings.HasPrefix(header, HeaderPrefix) {
		return CIEvent{}, errors.New("ci protocol: missing header prefix")
	}
	parts := strings.Split(strings.TrimPrefix(header, HeaderPrefix), " · ")
	if len(parts) != 4 {
		return CIEvent{}, fmt.Errorf("ci protocol: invalid header segments count %d", len(parts))
	}
	ev := CIEvent{
		Source:   parts[0],
		Project:  parts[1],
		Pipeline: parts[2],
		Status:   parts[3],
	}

	if lines[len(lines)-1] != FooterMarker {
		return CIEvent{}, errors.New("ci protocol: missing end marker")
	}

	sepIdx := -1
	seenKeys := make(map[string]struct{}, 6)
	for i := 1; i < len(lines)-1; i++ {
		line := lines[i]
		if line == BodySeparator {
			sepIdx = i
			break
		}
		eq := strings.IndexByte(line, '=')
		if eq <= 0 {
			return CIEvent{}, fmt.Errorf("ci protocol: invalid metadata line %q", line)
		}
		key := line[:eq]
		val := line[eq+1:]
		if _, dup := seenKeys[key]; dup {
			return CIEvent{}, fmt.Errorf("ci protocol: duplicate metadata key %q", key)
		}
		seenKeys[key] = struct{}{}
		switch key {
		case "run":
			ev.RunID = val
		case "version":
			v, err := strconv.ParseInt(val, 10, 64)
			if err != nil || v <= 0 {
				return CIEvent{}, fmt.Errorf("ci protocol: invalid version %q", val)
			}
			ev.Version = v
		case "branch":
			ev.Branch = val
		case "rev":
			ev.Rev = val
		case "duration":
			ev.Duration = val
		case "url":
			ev.URL = val
		default:
			return CIEvent{}, fmt.Errorf("ci protocol: unknown metadata key %q", key)
		}
	}
	if sepIdx < 0 {
		return CIEvent{}, errors.New("ci protocol: missing body separator")
	}
	if sepIdx+1 < len(lines)-1 {
		ev.Summary = strings.Join(lines[sepIdx+1:len(lines)-1], "\n")
	}
	if err := ev.Validate(); err != nil {
		return CIEvent{}, err
	}
	return ev, nil
}

func validateHeaderField(name, value string) error {
	if err := validateSingleLine(name, value, true); err != nil {
		return err
	}
	if strings.Contains(value, " · ") {
		return fmt.Errorf("ci protocol: %s must not contain header delimiter", name)
	}
	return nil
}

func validateSingleLine(name, value string, required bool) error {
	if value == "" {
		if required {
			return fmt.Errorf("ci protocol: %s is required", name)
		}
		return nil
	}
	if strings.ContainsAny(value, "\r\n") || hasControlChars(value) {
		return fmt.Errorf("ci protocol: %s must be single-line without control characters", name)
	}
	return nil
}

func hasControlChars(s string) bool {
	for _, r := range s {
		if unicode.IsControl(r) {
			return true
		}
	}
	return false
}

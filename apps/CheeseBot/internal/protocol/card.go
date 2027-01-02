package protocol

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"strconv"
	"strings"
)

const (
	// CardHeaderPrefix 为 [CheeseIM Card v1] 富文本卡片首行固定前缀。
	CardHeaderPrefix = "[CheeseIM Card v1] "
	// CardFooterMarker 为富文本卡片结束标记行。
	CardFooterMarker = "[End CheeseIM Card]"
	// CardMaxMetrics 为顶部 KPI 指标条数量上限。
	CardMaxMetrics = 4
	// CardMaxFields 为 2 列 KV 字段网格数量上限。
	CardMaxFields = 8
	// CardMaxActions 为底部动作按钮数量上限。
	CardMaxActions = 3
)

const (
	CardTemplateAlert   = "alert"
	CardTemplateRelease = "release"
	CardTemplateDigest  = "digest"
	CardTemplateCustom  = "custom"
)

const (
	CardToneAmber   = "amber"
	CardToneEmerald = "emerald"
	CardToneRose    = "rose"
	CardToneSky     = "sky"
	CardToneViolet  = "violet"
	CardToneSlate   = "slate"
)

const (
	AgentTaskStatusRunning         = "running"
	AgentTaskStatusWaitingApproval = "waiting_approval"
	AgentTaskStatusSucceeded       = "succeeded"
	AgentTaskStatusFailed          = "failed"
	AgentTaskStatusCancelled       = "cancelled"
	AgentTaskStatusTimedOut        = "timed_out"
)

const (
	// CardCommandPrefix 为交互式控制动作前缀（如 cmd:/agent approve <taskId> <nonce>）。
	CardCommandPrefix = "cmd:"
	cardMaxCommandLen = 200
)

var validAgentTaskStatuses = map[string]struct{}{
	AgentTaskStatusRunning:         {},
	AgentTaskStatusWaitingApproval: {},
	AgentTaskStatusSucceeded:       {},
	AgentTaskStatusFailed:          {},
	AgentTaskStatusCancelled:       {},
	AgentTaskStatusTimedOut:        {},
}

var (
	validCardTemplates = map[string]struct{}{
		CardTemplateAlert:   {},
		CardTemplateRelease: {},
		CardTemplateDigest:  {},
		CardTemplateCustom:  {},
	}
	validCardTones = map[string]struct{}{
		CardToneAmber:   {},
		CardToneEmerald: {},
		CardToneRose:    {},
		CardToneSky:     {},
		CardToneViolet:  {},
		CardToneSlate:   {},
	}
)

// CardMetric 描述卡片顶部指标条的单个 KPI 项。
type CardMetric struct {
	Label string `json:"label"`
	Value string `json:"value"`
}

// CardField 描述卡片正文前的双列 KV 字段项。
type CardField struct {
	Key   string `json:"key"`
	Value string `json:"value"`
}

// CardAction 描述卡片底部的受信任 HTTPS 外链动作按钮。
type CardAction struct {
	Label string `json:"label"`
	URL   string `json:"url"`
}

// CardMessage 描述一条声明式 [CheeseIM Card v1] 富文本卡片。
type CardMessage struct {
	Template       string       `json:"template"`
	Tone           string       `json:"tone"`
	Title          string       `json:"title"`
	Subtitle       string       `json:"subtitle,omitempty"`
	Badge          string       `json:"badge,omitempty"`
	TaskID         string       `json:"task_id,omitempty"`
	Stage          string       `json:"stage,omitempty"`
	Version        int64        `json:"version,omitempty"`
	Status         string       `json:"status,omitempty"`
	Metrics        []CardMetric `json:"metrics,omitempty"`
	Fields         []CardField  `json:"fields,omitempty"`
	Actions        []CardAction `json:"actions,omitempty"`
	Body           string       `json:"body,omitempty"`
	TrustedDomains []string     `json:"trusted_domains,omitempty"`
}

// ValidateCardCommand 校验交互式控制动作（必须以 cmd:/agent 开头且仅包含安全字符）。
func ValidateCardCommand(raw string) error {
	if !strings.HasPrefix(raw, CardCommandPrefix) {
		return errors.New("not a command action")
	}
	cmd := strings.TrimSpace(strings.TrimPrefix(raw, CardCommandPrefix))
	if !strings.HasPrefix(cmd, "/agent ") || len(cmd) > cardMaxCommandLen {
		return fmt.Errorf("invalid agent command %q", raw)
	}
	for _, r := range cmd {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') ||
			r == ' ' || r == '/' || r == '_' || r == '-' || r == '.' || r == ':') {
			return fmt.Errorf("agent command contains forbidden char %q", r)
		}
	}
	return nil
}

// DeterministicAgentCardMsgID 为 Agent 任务状态卡片生成严格 16 字节确定性 ID（"ag:" + sha256[:13]）。
func DeterministicAgentCardMsgID(taskID, stage string, version int64) string {
	key := fmt.Sprintf("%s|%s|%d", strings.TrimSpace(taskID), strings.TrimSpace(stage), version)
	sum := sha256.Sum256([]byte(key))
	return "ag:" + hex.EncodeToString(sum[:])[:13]
}

// Validate 校验卡片模板、色调、数量上限、字段字符与 HTTPS 动作链接约束。
func (c CardMessage) Validate() error {
	if _, ok := validCardTemplates[c.Template]; !ok {
		return fmt.Errorf("card protocol: unsupported template %q", c.Template)
	}
	if _, ok := validCardTones[c.Tone]; !ok {
		return fmt.Errorf("card protocol: unsupported tone %q", c.Tone)
	}
	if err := validateSingleLine("title", c.Title, true); err != nil {
		return err
	}
	if err := validateSingleLine("subtitle", c.Subtitle, false); err != nil {
		return err
	}
	if err := validateSingleLine("badge", c.Badge, false); err != nil {
		return err
	}
	if err := validateSingleLine("task_id", c.TaskID, false); err != nil {
		return err
	}
	if err := validateSingleLine("stage", c.Stage, false); err != nil {
		return err
	}
	if c.Version < 0 {
		return fmt.Errorf("card protocol: version must be non-negative (got %d)", c.Version)
	}
	if c.Status != "" {
		if _, ok := validAgentTaskStatuses[c.Status]; !ok {
			return fmt.Errorf("card protocol: unsupported task status %q", c.Status)
		}
	}
	if len(c.Metrics) > CardMaxMetrics {
		return fmt.Errorf("card protocol: metrics exceed max %d (got %d)", CardMaxMetrics, len(c.Metrics))
	}
	for i, m := range c.Metrics {
		if err := validatePairPart(fmt.Sprintf("metrics[%d].label", i), m.Label); err != nil {
			return err
		}
		if err := validateSingleLine(fmt.Sprintf("metrics[%d].value", i), m.Value, true); err != nil {
			return err
		}
	}
	if len(c.Fields) > CardMaxFields {
		return fmt.Errorf("card protocol: fields exceed max %d (got %d)", CardMaxFields, len(c.Fields))
	}
	for i, f := range c.Fields {
		if err := validatePairPart(fmt.Sprintf("fields[%d].key", i), f.Key); err != nil {
			return err
		}
		if err := validateSingleLine(fmt.Sprintf("fields[%d].value", i), f.Value, true); err != nil {
			return err
		}
	}
	if len(c.Actions) > CardMaxActions {
		return fmt.Errorf("card protocol: actions exceed max %d (got %d)", CardMaxActions, len(c.Actions))
	}
	for i, a := range c.Actions {
		if err := validatePairPart(fmt.Sprintf("actions[%d].label", i), a.Label); err != nil {
			return err
		}
		if err := validateSingleLine(fmt.Sprintf("actions[%d].url", i), a.URL, true); err != nil {
			return err
		}
		if strings.HasPrefix(a.URL, CardCommandPrefix) {
			if err := ValidateCardCommand(a.URL); err != nil {
				return fmt.Errorf("card protocol: actions[%d].url: %w", i, err)
			}
		} else if err := ValidateURL(a.URL, c.TrustedDomains); err != nil {
			return fmt.Errorf("card protocol: actions[%d].url: %w", i, err)
		}
	}
	if c.Body != "" {
		normalized := strings.ReplaceAll(c.Body, "\r\n", "\n")
		for _, line := range strings.Split(normalized, "\n") {
			if strings.TrimRight(line, "\r") == CardFooterMarker {
				return errors.New("card protocol: body must not contain standalone end marker")
			}
		}
	}
	return nil
}

// DeterministicCardMsgID 生成严格 16 字节的确定性卡片 ID（"cd:" + sha256Hex[:13]），适配 TCP 帧头上限。
func DeterministicCardMsgID(c CardMessage) string {
	var b strings.Builder
	b.WriteString(c.Template)
	b.WriteByte('|')
	b.WriteString(c.Tone)
	b.WriteByte('|')
	b.WriteString(c.Title)
	b.WriteByte('|')
	b.WriteString(c.Subtitle)
	b.WriteByte('|')
	b.WriteString(c.Badge)
	for _, m := range c.Metrics {
		b.WriteString("|m:")
		b.WriteString(m.Label)
		b.WriteByte('=')
		b.WriteString(m.Value)
	}
	for _, f := range c.Fields {
		b.WriteString("|f:")
		b.WriteString(f.Key)
		b.WriteByte('=')
		b.WriteString(f.Value)
	}
	for _, a := range c.Actions {
		b.WriteString("|a:")
		b.WriteString(a.Label)
		b.WriteByte('=')
		b.WriteString(a.URL)
	}
	b.WriteByte('|')
	b.WriteString(c.Body)
	sum := sha256.Sum256([]byte(b.String()))
	return "cd:" + hex.EncodeToString(sum[:])[:13]
}

// FormatCardMessage 将 CardMessage 编码为 [CheeseIM Card v1] 文本并校验 UTF-8 总字节上限。
func FormatCardMessage(c CardMessage) (string, error) {
	if err := c.Validate(); err != nil {
		return "", err
	}
	var b strings.Builder
	b.WriteString(CardHeaderPrefix)
	b.WriteString(c.Template)
	b.WriteString(" · ")
	b.WriteString(c.Tone)
	b.WriteByte('\n')

	b.WriteString("title=")
	b.WriteString(c.Title)
	b.WriteByte('\n')
	if c.Subtitle != "" {
		b.WriteString("subtitle=")
		b.WriteString(c.Subtitle)
		b.WriteByte('\n')
	}
	if c.Badge != "" {
		b.WriteString("badge=")
		b.WriteString(c.Badge)
		b.WriteByte('\n')
	}
	if c.TaskID != "" {
		b.WriteString("task=")
		b.WriteString(c.TaskID)
		b.WriteByte('\n')
	}
	if c.Stage != "" {
		b.WriteString("stage=")
		b.WriteString(c.Stage)
		b.WriteByte('\n')
	}
	if c.Version > 0 {
		b.WriteString("ver=")
		b.WriteString(strconv.FormatInt(c.Version, 10))
		b.WriteByte('\n')
	}
	if c.Status != "" {
		b.WriteString("status=")
		b.WriteString(c.Status)
		b.WriteByte('\n')
	}
	for _, m := range c.Metrics {
		b.WriteString("metric=")
		b.WriteString(m.Label)
		b.WriteByte('|')
		b.WriteString(m.Value)
		b.WriteByte('\n')
	}
	for _, f := range c.Fields {
		b.WriteString("field=")
		b.WriteString(f.Key)
		b.WriteByte('|')
		b.WriteString(f.Value)
		b.WriteByte('\n')
	}
	for _, a := range c.Actions {
		b.WriteString("action=")
		b.WriteString(a.Label)
		b.WriteByte('|')
		b.WriteString(a.URL)
		b.WriteByte('\n')
	}
	b.WriteString(BodySeparator)
	b.WriteByte('\n')
	if c.Body != "" {
		body := strings.ReplaceAll(c.Body, "\r\n", "\n")
		b.WriteString(body)
		if !strings.HasSuffix(body, "\n") {
			b.WriteByte('\n')
		}
	}
	b.WriteString(CardFooterMarker)

	out := b.String()
	if len(out) > MaxPayloadBytes {
		return "", fmt.Errorf("card protocol: payload exceeds %d bytes (got %d)", MaxPayloadBytes, len(out))
	}
	return out, nil
}

// ParseCardMessage 解析并校验 [CheeseIM Card v1] 文本消息。
func ParseCardMessage(raw string) (CardMessage, error) {
	if len(raw) > MaxPayloadBytes {
		return CardMessage{}, fmt.Errorf("card protocol: payload exceeds %d bytes (got %d)", MaxPayloadBytes, len(raw))
	}
	normalized := strings.ReplaceAll(raw, "\r\n", "\n")
	lines := strings.Split(normalized, "\n")
	if len(lines) < 4 {
		return CardMessage{}, errors.New("card protocol: message too short")
	}
	header := lines[0]
	if !strings.HasPrefix(header, CardHeaderPrefix) {
		return CardMessage{}, errors.New("card protocol: missing header prefix")
	}
	parts := strings.Split(strings.TrimPrefix(header, CardHeaderPrefix), " · ")
	if len(parts) != 2 {
		return CardMessage{}, fmt.Errorf("card protocol: invalid header segments count %d", len(parts))
	}
	if lines[len(lines)-1] != CardFooterMarker {
		return CardMessage{}, errors.New("card protocol: missing end marker")
	}

	card := CardMessage{
		Template: parts[0],
		Tone:     parts[1],
	}
	seenSingles := make(map[string]struct{}, 3)
	sepIdx := -1
	for i := 1; i < len(lines)-1; i++ {
		line := lines[i]
		if line == BodySeparator {
			sepIdx = i
			break
		}
		eq := strings.IndexByte(line, '=')
		if eq <= 0 {
			return CardMessage{}, fmt.Errorf("card protocol: invalid metadata line %q", line)
		}
		key := line[:eq]
		val := line[eq+1:]
		switch key {
		case "title", "subtitle", "badge", "task", "stage", "ver", "status":
			if _, dup := seenSingles[key]; dup {
				return CardMessage{}, fmt.Errorf("card protocol: duplicate metadata key %q", key)
			}
			seenSingles[key] = struct{}{}
			switch key {
			case "title":
				card.Title = val
			case "subtitle":
				card.Subtitle = val
			case "badge":
				card.Badge = val
			case "task":
				card.TaskID = val
			case "stage":
				card.Stage = val
			case "ver":
				n, err := strconv.ParseInt(val, 10, 64)
				if err != nil || n <= 0 {
					return CardMessage{}, fmt.Errorf("card protocol: invalid ver %q", val)
				}
				card.Version = n
			case "status":
				card.Status = val
			}
		case "metric":
			label, metricVal, ok := splitPair(val)
			if !ok {
				return CardMessage{}, fmt.Errorf("card protocol: invalid metric line %q", line)
			}
			card.Metrics = append(card.Metrics, CardMetric{Label: label, Value: metricVal})
		case "field":
			fieldKey, fieldVal, ok := splitPair(val)
			if !ok {
				return CardMessage{}, fmt.Errorf("card protocol: invalid field line %q", line)
			}
			card.Fields = append(card.Fields, CardField{Key: fieldKey, Value: fieldVal})
		case "action":
			label, actionURL, ok := splitPair(val)
			if !ok {
				return CardMessage{}, fmt.Errorf("card protocol: invalid action line %q", line)
			}
			card.Actions = append(card.Actions, CardAction{Label: label, URL: actionURL})
		default:
			return CardMessage{}, fmt.Errorf("card protocol: unknown metadata key %q", key)
		}
	}
	if sepIdx < 0 {
		return CardMessage{}, errors.New("card protocol: missing body separator")
	}
	if sepIdx+1 < len(lines)-1 {
		card.Body = strings.Join(lines[sepIdx+1:len(lines)-1], "\n")
	}
	if err := card.Validate(); err != nil {
		return CardMessage{}, err
	}
	return card, nil
}

// BuildReleaseCard 构造发版通知卡片预设（release · violet）。
func BuildReleaseCard(title, version, artifactName, releaseURL string, metrics []CardMetric, notes string) CardMessage {
	card := CardMessage{
		Template: CardTemplateRelease,
		Tone:     CardToneViolet,
		Title:    title,
		Badge:    "Release",
		Metrics:  metrics,
		Body:     notes,
	}
	if version != "" {
		card.Fields = append(card.Fields, CardField{Key: "版本", Value: version})
	}
	if artifactName != "" {
		card.Fields = append(card.Fields, CardField{Key: "产物", Value: artifactName})
	}
	if releaseURL != "" {
		card.Actions = append(card.Actions, CardAction{Label: "查看 Release", URL: releaseURL})
	}
	return card
}

// BuildAlertCard 构造告警通知卡片预设（alert · rose/amber）。
func BuildAlertCard(title, severity, summary string, fields []CardField, actions []CardAction) CardMessage {
	tone := CardToneRose
	badge := strings.TrimSpace(severity)
	if badge == "" {
		badge = "Alert"
	}
	if strings.EqualFold(badge, "warning") || strings.EqualFold(badge, "warn") {
		tone = CardToneAmber
	}
	return CardMessage{
		Template: CardTemplateAlert,
		Tone:     tone,
		Title:    title,
		Badge:    badge,
		Fields:   fields,
		Actions:  actions,
		Body:     summary,
	}
}

// BuildDigestCard 构造汇总报表卡片预设（digest · sky）。
func BuildDigestCard(title, period string, metrics []CardMetric, fields []CardField, summary string) CardMessage {
	badge := strings.TrimSpace(period)
	if badge == "" {
		badge = "Digest"
	}
	return CardMessage{
		Template: CardTemplateDigest,
		Tone:     CardToneSky,
		Title:    title,
		Badge:    badge,
		Metrics:  metrics,
		Fields:   fields,
		Body:     summary,
	}
}

func validatePairPart(name, value string) error {
	if err := validateSingleLine(name, value, true); err != nil {
		return err
	}
	if strings.ContainsRune(value, '|') {
		return fmt.Errorf("card protocol: %s must not contain '|'", name)
	}
	return nil
}

func splitPair(raw string) (string, string, bool) {
	idx := strings.IndexByte(raw, '|')
	if idx <= 0 || idx+1 >= len(raw) {
		return "", "", false
	}
	return raw[:idx], raw[idx+1:], true
}

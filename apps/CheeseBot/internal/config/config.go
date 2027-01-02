package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
)

// Config 描述 CheeseBot 服务运行配置。所有凭据仅通过环境变量名引用。
type Config struct {
	IM         IMConfig      `json:"im"`
	ListenAddr string        `json:"listen_addr"`
	StateFile  string        `json:"state_file"`
	Projects   []ProjectRule `json:"projects"`
	Agent      AgentConfig   `json:"agent"`
}

// IMConfig 描述 CheeseIM 服务端连接与 Bot 凭据环境变量配置。
type IMConfig struct {
	APIBaseURL  string `json:"api_base_url"`
	TCPAddr     string `json:"tcp_addr"`
	BotTokenEnv string `json:"bot_token_env"`
	DeviceID    string `json:"device_id"`
	Platform    string `json:"platform"`
}

// ProjectRule 描述静态仓库到目标群的白名单路由规则。
type ProjectRule struct {
	Repo             string   `json:"repo"`
	GroupID          string   `json:"group_id"`
	Sources          []string `json:"sources"`
	WebhookSecretEnv string   `json:"webhook_secret_env"`
	TrustedDomains   []string `json:"trusted_domains"`
	AllowedBranches  []string `json:"allowed_branches"`
}

// AgentStageConfig 描述多 Agent 编排群中的单个阶段节点。
type AgentStageConfig struct {
	Name         string `json:"name"`
	Role         string `json:"role"`
	SystemPrompt string `json:"system_prompt,omitempty"`
	Mode         string `json:"mode,omitempty"`
}

// AgentConfig 描述 P3 @Agent 只读门禁、个人分享 ACL、Runner 与多阶段编排配置。
type AgentConfig struct {
	Enabled          bool               `json:"enabled"`
	OwnerUserID      string             `json:"owner_user_id,omitempty"`
	MentionPrefix    string             `json:"mention_prefix"`
	AllowedGroupIDs  []string           `json:"allowed_group_ids"`
	BotUserIDs       []string           `json:"bot_user_ids"`
	Mode             string             `json:"mode,omitempty"`
	Runner           string             `json:"runner,omitempty"`
	APIBaseURL       string             `json:"api_base_url,omitempty"`
	APIKeyEnv        string             `json:"api_key_env,omitempty"`
	Model            string             `json:"model,omitempty"`
	SystemPrompt     string             `json:"system_prompt,omitempty"`
	CLIBinary        string             `json:"cli_binary,omitempty"`
	Workdir          string             `json:"workdir,omitempty"`
	LedgerFile       string             `json:"ledger_file,omitempty"`
	MaxConcurrent    int                `json:"max_concurrent,omitempty"`
	RateLimitPerHour int                `json:"rate_limit_per_hour,omitempty"`
	MaxDurationSec   int                `json:"max_duration_sec,omitempty"`
	ApprovalTTLSec   int                `json:"approval_ttl_sec,omitempty"`
	MaxHops          int                `json:"max_hops,omitempty"`
	Stages           []AgentStageConfig `json:"stages,omitempty"`
}

// Load 从 JSON 文件加载配置并执行基础校验。
func Load(path string) (*Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("config: read %s: %w", path, err)
	}
	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return nil, fmt.Errorf("config: parse %s: %w", path, err)
	}
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = ":8091"
	}
	if cfg.IM.DeviceID == "" {
		cfg.IM.DeviceID = "cheesebot"
	}
	if cfg.IM.Platform == "" {
		cfg.IM.Platform = "bot"
	}
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

// Validate 校验必填连接项、环境变量引用与静态路由项。
func (c *Config) Validate() error {
	if strings.TrimSpace(c.IM.APIBaseURL) == "" {
		return errors.New("config: im.api_base_url is required")
	}
	if strings.TrimSpace(c.IM.TCPAddr) == "" {
		return errors.New("config: im.tcp_addr is required")
	}
	if strings.TrimSpace(c.IM.BotTokenEnv) == "" {
		return errors.New("config: im.bot_token_env is required")
	}
	for i, p := range c.Projects {
		if strings.TrimSpace(p.Repo) == "" {
			return fmt.Errorf("config: projects[%d].repo is required", i)
		}
		if strings.TrimSpace(p.GroupID) == "" {
			return fmt.Errorf("config: projects[%d].group_id is required", i)
		}
		if strings.TrimSpace(p.WebhookSecretEnv) == "" {
			return fmt.Errorf("config: projects[%d].webhook_secret_env is required", i)
		}
	}
	return nil
}

// BotToken 从环境变量读取 Bot 登录 Token。
func (c *Config) BotToken() (string, error) {
	return readEnvSecret(c.IM.BotTokenEnv)
}

// WebhookSecret 从环境变量读取当前仓库的 Webhook 验签密钥。
func (p *ProjectRule) WebhookSecret() (string, error) {
	return readEnvSecret(p.WebhookSecretEnv)
}

// MatchProject 按 source 与规范化 repo 匹配静态白名单规则。
func (c *Config) MatchProject(source, repo string) (*ProjectRule, bool) {
	target := strings.ToLower(strings.TrimSpace(repo))
	for i := range c.Projects {
		p := &c.Projects[i]
		if !strings.EqualFold(strings.TrimSpace(p.Repo), target) {
			continue
		}
		if len(p.Sources) > 0 && !containsFold(p.Sources, source) {
			continue
		}
		return p, true
	}
	return nil, false
}

// AllowsBranch 判断分支是否允许推送通知；未配置 allowed_branches 时允许全部分支。
func (p *ProjectRule) AllowsBranch(branch string) bool {
	if len(p.AllowedBranches) == 0 {
		return true
	}
	return containsExact(p.AllowedBranches, strings.TrimSpace(branch))
}

func readEnvSecret(envName string) (string, error) {
	name := strings.TrimSpace(envName)
	if name == "" {
		return "", errors.New("config: secret env name is empty")
	}
	val := strings.TrimSpace(os.Getenv(name))
	if val == "" {
		return "", fmt.Errorf("config: env %s is not set or empty", name)
	}
	return val, nil
}

func containsFold(list []string, target string) bool {
	for _, item := range list {
		if strings.EqualFold(strings.TrimSpace(item), strings.TrimSpace(target)) {
			return true
		}
	}
	return false
}

func containsExact(list []string, target string) bool {
	for _, item := range list {
		if strings.TrimSpace(item) == target {
			return true
		}
	}
	return false
}

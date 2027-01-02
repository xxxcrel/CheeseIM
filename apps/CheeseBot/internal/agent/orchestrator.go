package agent

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheesebot/internal/config"
)

const defaultMaxHops = 8

// Orchestrator 驱动多 Agent 群内的阶段编排（例如 Planner -> Coder -> Reviewer），
// 通过单一控制面与 maxHops 硬顶杜绝 Bot 群聊失控互调。
type Orchestrator struct {
	stages  []config.AgentStageConfig
	maxHops int
	runner  Runner
}

// NewOrchestrator 创建多阶段编排器。
func NewOrchestrator(stages []config.AgentStageConfig, maxHops int, runner Runner) *Orchestrator {
	if maxHops <= 0 {
		maxHops = defaultMaxHops
	}
	copied := make([]config.AgentStageConfig, len(stages))
	copy(copied, stages)
	return &Orchestrator{
		stages:  copied,
		maxHops: maxHops,
		runner:  runner,
	}
}

// RunPipeline 按配置阶段顺序接力执行并累积阶段产出；任一阶段失败、取消或超出 maxHops 立即收敛。
func (o *Orchestrator) RunPipeline(
	ctx context.Context,
	rec TaskRecord,
	onStageDone func(stageName, summary string),
) (TaskResult, error) {
	if o.runner == nil {
		return TaskResult{}, errors.New("orchestrator: runner is nil")
	}
	if len(o.stages) == 0 {
		return TaskResult{}, errors.New("orchestrator: no stages configured")
	}

	started := time.Now()
	var totalTokens int
	var lastModel string
	var priorOutputs []string

	for hop, stage := range o.stages {
		if hop >= o.maxHops {
			return TaskResult{}, fmt.Errorf("orchestrator: exceeded max_hops (%d)", o.maxHops)
		}
		if err := ctx.Err(); err != nil {
			return TaskResult{}, err
		}

		stageName := strings.TrimSpace(stage.Name)
		if stageName == "" {
			stageName = fmt.Sprintf("stage-%d", hop+1)
		}
		stagePrompt := rec.Prompt
		if len(priorOutputs) > 0 {
			stagePrompt = rec.Prompt + "\n\n前序阶段产出：\n" + strings.Join(priorOutputs, "\n\n")
		}
		mode := strings.TrimSpace(stage.Mode)
		if mode == "" {
			mode = rec.Mode
		}

		res, err := o.runner.Run(ctx, TaskRequest{
			TaskID:        rec.TaskID,
			CorrelationID: rec.CorrelationID,
			GroupID:       strings.TrimPrefix(rec.ConversationID, "g:"),
			SenderID:      rec.SenderID,
			Stage:         stageName,
			SystemPrompt:  stage.SystemPrompt,
			Prompt:        stagePrompt,
			QuotedText:    rec.QuotedText,
			Mode:          mode,
		})
		if err != nil {
			return TaskResult{}, fmt.Errorf("stage %s: %w", stageName, err)
		}
		totalTokens += res.TokensUsed
		if res.Model != "" {
			lastModel = res.Model
		}
		priorOutputs = append(priorOutputs, fmt.Sprintf("[%s (%s)]\n%s", stageName, stage.Role, res.Summary))
		if onStageDone != nil && hop < len(o.stages)-1 {
			onStageDone(stageName, res.Summary)
		}
	}

	finalSummary := priorOutputs[len(priorOutputs)-1]
	if lastModel == "" {
		lastModel = o.runner.Name()
	}
	return TaskResult{
		Summary:    RedactSecrets(finalSummary),
		Duration:   time.Since(started),
		TokensUsed: totalTokens,
		Model:      lastModel,
	}, nil
}

// BuildRunnerFromConfig 根据 AgentConfig 构造对应 Runner 实例。
func BuildRunnerFromConfig(cfg config.AgentConfig) (Runner, error) {
	kind := strings.ToLower(strings.TrimSpace(cfg.Runner))
	if kind == "" {
		kind = "openai_compat"
	}
	switch kind {
	case "openai_compat":
		return &OpenAICompatRunner{
			BaseURL:      cfg.APIBaseURL,
			APIKeyEnv:    cfg.APIKeyEnv,
			Model:        cfg.Model,
			SystemPrompt: cfg.SystemPrompt,
		}, nil
	case "cli_agy", "cli_claude", "cli_codex", "cli_opencode":
		return &CLICodingAgentRunner{
			Kind:    kind,
			Binary:  cfg.CLIBinary,
			Workdir: cfg.Workdir,
		}, nil
	default:
		return nil, fmt.Errorf("agent: unsupported runner %q", cfg.Runner)
	}
}

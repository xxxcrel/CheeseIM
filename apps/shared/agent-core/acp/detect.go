package acp

import "os/exec"

type engineSpec struct {
	kind        EngineKind
	name        string
	command     string
	args        []string
	installHint string
	description string
}

var defaultEngineSpecs = []engineSpec{
	{
		kind:        EngineAgy,
		name:        "Antigravity",
		command:     "agy",
		args:        []string{"acp", "--stdio", "--sandbox"},
		installHint: "请先安装 Antigravity CLI 并确保 `agy` 在 PATH 中",
		description: "原生支持 `agy acp --stdio --sandbox`",
	},
	{
		kind:        EngineOpenCode,
		name:        "OpenCode",
		command:     "opencode",
		args:        []string{"acp"},
		installHint: "请先安装 OpenCode CLI（如 `brew install anomalyco/tap/opencode`）",
		description: "原生支持 `opencode acp`",
	},
	{
		kind:        EngineClaudeACP,
		name:        "Claude Code",
		command:     "claude-code-acp",
		args:        nil,
		installHint: "npm i -g @zed-industries/claude-code-acp",
		description: "通过标准 ACP adapter `claude-code-acp` 接入",
	},
	{
		kind:        EngineCodexACP,
		name:        "Codex",
		command:     "codex-acp",
		args:        nil,
		installHint: "npm i -g @zed-industries/codex-acp",
		description: "通过标准 ACP adapter `codex-acp` 接入",
	},
}

// DetectEngines 探测本机可用的标准 ACP 引擎可执行文件。
func DetectEngines() []EngineInfo {
	return DetectEnginesWithLookup(exec.LookPath)
}

// DetectEnginesWithLookup 允许注入自定义可执行文件查找函数以便测试。
func DetectEnginesWithLookup(lookPath func(string) (string, error)) []EngineInfo {
	out := make([]EngineInfo, 0, len(defaultEngineSpecs))
	for _, spec := range defaultEngineSpecs {
		info := EngineInfo{
			Kind:        spec.kind,
			Name:        spec.name,
			Command:     spec.command,
			Args:        append([]string(nil), spec.args...),
			Description: spec.description,
		}
		if resolved, err := lookPath(spec.command); err == nil && resolved != "" {
			info.Resolved = resolved
			info.Available = true
		} else {
			info.InstallHint = spec.installHint
		}
		out = append(out, info)
	}
	return out
}

// FindEngineSpec 按引擎标识返回默认规格。
func FindEngineSpec(kind EngineKind) (EngineInfo, bool) {
	for _, spec := range defaultEngineSpecs {
		if spec.kind == kind {
			return EngineInfo{
				Kind:        spec.kind,
				Name:        spec.name,
				Command:     spec.command,
				Args:        append([]string(nil), spec.args...),
				InstallHint: spec.installHint,
				Description: spec.description,
			}, true
		}
	}
	return EngineInfo{}, false
}

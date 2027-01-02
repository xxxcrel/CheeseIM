import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import {
  BUILTIN_BOT_ICON_PRESETS,
  formatStructuredMessagePreview,
  getBotIconMeta,
  isAgentBot,
  isBotUserId,
  isOwnedBotUserId,
  resolveBotIconPreset,
} from "@cheeseim/ui/primitives";

describe("BotIcons primitives", () => {
  it("recognizes bot userIds by naming convention and trusted allowlist", () => {
    expect(isBotUserId("ci_bot")).toBe(true);
    expect(isBotUserId("github-bot")).toBe(true);
    expect(isBotUserId("bot_jenkins")).toBe(true);
    expect(isBotUserId("robot_alice")).toBe(false);
    expect(isBotUserId("13800138001")).toBe(false);
    expect(isBotUserId("custom_notifier", ["custom_notifier"])).toBe(true);
  });

  it("resolves built-in brand icon presets from source, userId, and displayName", () => {
    expect(resolveBotIconPreset({ source: "github-actions" })).toBe("github");
    expect(resolveBotIconPreset({ source: "gitlab-ci" })).toBe("gitlab");
    expect(resolveBotIconPreset({ source: "gitea-actions" })).toBe("gitea");
    expect(resolveBotIconPreset({ userId: "jenkins_bot" })).toBe("jenkins");
    expect(resolveBotIconPreset({ displayName: "ArgoCD Deployer" })).toBe("argocd");
    expect(resolveBotIconPreset({ userId: "docker_bot" })).toBe("docker");
    expect(resolveBotIconPreset({ displayName: "Prometheus Alert" })).toBe("prometheus");
    expect(resolveBotIconPreset({ userId: "ci_bot", displayName: "CheeseIM CI" })).toBe("ci");
    expect(resolveBotIconPreset({ userId: "claude_bot", displayName: "Claude Code" })).toBe("claude");
    expect(resolveBotIconPreset({ userId: "codex_bot", displayName: "Codex" })).toBe("codex");
    expect(resolveBotIconPreset({ userId: "orca_bot", displayName: "Orchestrator" })).toBe("orca");
    expect(resolveBotIconPreset({ userId: "agent_bot", displayName: "AI Assistant" })).toBe("agent");
    expect(resolveBotIconPreset({ userId: "helper_bot", displayName: "Team Helper" })).toBe("generic");
  });

  it("separates AI Agents from CI/Webhook notification bots", () => {
    expect(isAgentBot({ userId: "bot_a1b2c3d4_e5f60708", displayName: "OpenAI Codex CLI" })).toBe(true);
    expect(isAgentBot({ userId: "bot_a1b2c3d4_e5f60708", displayName: "Custom Helper" })).toBe(true);
    expect(isAgentBot({ userId: "claude_bot", displayName: "Claude Code" })).toBe(true);
    expect(isAgentBot({ userId: "ci_bot", displayName: "CheeseIM CI" })).toBe(false);
    expect(isAgentBot({ userId: "github_bot", displayName: "GitHub Actions" })).toBe(false);
    expect(isAgentBot({ userId: "jenkins_bot", displayName: "Jenkins" })).toBe(false);
  });

  it("verifies bot ownership prefix deterministically against SHA-256", () => {
    const ownerId = "13800138001";
    const expectedPrefix = createHash("sha256").update(ownerId).digest("hex").slice(0, 8);
    expect(isOwnedBotUserId(`bot_${expectedPrefix}_deadbeef`, ownerId)).toBe(true);
    expect(isOwnedBotUserId(`bot_${expectedPrefix}_deadbeef`, "13800138004")).toBe(false);
    expect(isOwnedBotUserId("ci_bot", ownerId)).toBe(false);
  });

  it("formats structured card, CI, code, diff, and truncated single-line previews with bracketed names", () => {
    expect(
      formatStructuredMessagePreview(
        "[CheeseIM Card v1] digest · amber title=OpenAI Codex CLI 正在分析 badge=运行中 task=t_123",
        "OpenAI Codex CLI",
      ),
    ).toBe("[OpenAI Codex CLI] 正在分析");
    expect(
      formatStructuredMessagePreview(
        "[CheeseIM Card v1] digest · amber title=Codex 正在分析 badge=运行中 task=t_123",
      ),
    ).toBe("[Codex] 正在分析");
    expect(
      formatStructuredMessagePreview(
        "[CheeseIM Card v1] release · violet\ntitle=CheeseCode v0.8.0 发布完成\n---\n- ok\n[End CheeseIM Card]",
        "CheeseIM CI",
      ),
    ).toBe("[CheeseIM CI] CheeseCode v0.8.0 发布完成");
    expect(
      formatStructuredMessagePreview(
        "[CheeseIM CI v1] github-actions · github.com/a/b · CI · failed run=1",
        "CheeseIM CI",
      ),
    ).toBe("[CheeseIM CI] CI 失败");
    expect(
      formatStructuredMessagePreview(
        "[CheeseIM Diff v1] working · github.com/a/b · src/host/git.ts",
      ),
    ).toBe("[Diff] src/host/git.ts");
    expect(formatStructuredMessagePreview("普通消息")).toBe("普通消息");
  });

  it("exposes valid metadata for every built-in preset", () => {
    for (const preset of BUILTIN_BOT_ICON_PRESETS) {
      const meta = getBotIconMeta(preset);
      expect(meta.preset).toBe(preset);
      expect(meta.label.length).toBeGreaterThan(0);
      expect(meta.bg.length).toBeGreaterThan(0);
      expect(meta.fg.length).toBeGreaterThan(0);
    }
  });
});

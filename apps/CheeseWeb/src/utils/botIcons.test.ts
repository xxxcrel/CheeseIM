import { describe, expect, it } from "vitest";
import {
  BUILTIN_BOT_ICON_PRESETS,
  getBotIconMeta,
  isBotUserId,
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
    expect(resolveBotIconPreset({ userId: "helper_bot", displayName: "Team Helper" })).toBe("generic");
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

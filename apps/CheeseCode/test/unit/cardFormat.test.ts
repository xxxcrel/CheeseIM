import { describe, expect, it } from "vitest";
import {
  CARD_END_MARKER,
  parseBotCardMessage,
  parseSafeCardLines,
} from "../../src/shared/cardFormat";
import { parseTrustedHostingUrl } from "../../src/shared/linkParser";

describe("cardFormat [CheeseIM Card v1]", () => {
  it("parses all 4 templates with metrics, fields, actions, and body", () => {
    const raw = [
      "[CheeseIM Card v1] release · violet",
      "title=CheeseCode v0.6.0 发布完成",
      "badge=Release",
      "subtitle=github.com/cheeseocean/CheeseIM · 1.0.0",
      "metric=单测|82 通过",
      "metric=宿主测试|37 通过",
      "field=版本|v0.6.0",
      "field=安装包|cheeseim-vscode-0.6.0.vsix",
      "action=查看 Release|https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
      "---",
      "- 新增 **Bot 富文本卡片**（`release` 模板）",
      "- <script>alert(1)</script>",
      CARD_END_MARKER,
    ].join("\n");

    const parsed = parseBotCardMessage(raw);
    expect(parsed).toEqual({
      kind: "card",
      template: "release",
      tone: "violet",
      title: "CheeseCode v0.6.0 发布完成",
      badge: "Release",
      subtitle: "github.com/cheeseocean/CheeseIM · 1.0.0",
      metrics: [
        { label: "单测", value: "82 通过" },
        { label: "宿主测试", value: "37 通过" },
      ],
      fields: [
        { key: "版本", value: "v0.6.0" },
        { key: "安装包", value: "cheeseim-vscode-0.6.0.vsix" },
      ],
      actions: [
        {
          label: "查看 Release",
          url: "https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
        },
      ],
      steps: [],
      changes: [],
      body: "- 新增 **Bot 富文本卡片**（`release` 模板）\n- <script>alert(1)</script>",
    });

    for (const template of ["alert", "release", "digest", "custom"] as const) {
      for (const tone of ["amber", "emerald", "rose", "sky", "violet", "slate"] as const) {
        const msg = `[CheeseIM Card v1] ${template} · ${tone}\ntitle=Test\n---\nBody\n${CARD_END_MARKER}`;
        expect(parseBotCardMessage(msg)?.template).toBe(template);
        expect(parseBotCardMessage(msg)?.tone).toBe(tone);
      }
    }
  });

  it("tokenizes safe Markdown lines without interpreting raw HTML", () => {
    const lines = parseSafeCardLines(
      "- 新增 **加粗** 与 `code`\n\n<img src=x onerror=alert(1)>",
    );
    expect(lines).toEqual([
      {
        kind: "bullet",
        tokens: [
          { type: "text", text: "新增 " },
          { type: "bold", text: "加粗" },
          { type: "text", text: " 与 " },
          { type: "code", text: "code" },
        ],
      },
      { kind: "empty", tokens: [] },
      {
        kind: "text",
        tokens: [{ type: "text", text: "<img src=x onerror=alert(1)>" }],
      },
    ]);
  });

  it("rejects malformed cards, missing title, unknown version/tone, and excess items", () => {
    expect(
      parseBotCardMessage(`[CheeseIM Card v2] release · violet\ntitle=T\n---\nB\n${CARD_END_MARKER}`),
    ).toBeNull();
    expect(
      parseBotCardMessage(`[CheeseIM Card v1] release · neon\ntitle=T\n---\nB\n${CARD_END_MARKER}`),
    ).toBeNull();
    expect(
      parseBotCardMessage(`[CheeseIM Card v1] alert · rose\n---\nNo title\n${CARD_END_MARKER}`),
    ).toBeNull();
    const tooManyMetrics = [
      "[CheeseIM Card v1] digest · sky",
      "title=Too many",
      "metric=a|1",
      "metric=b|2",
      "metric=c|3",
      "metric=d|4",
      "metric=e|5",
      "---",
      CARD_END_MARKER,
    ].join("\n");
    expect(parseBotCardMessage(tooManyMetrics)).toBeNull();
  });

  it("validates trusted hosting URLs including GitHub Releases", () => {
    expect(
      parseTrustedHostingUrl(
        "https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
      )?.url,
    ).toBe(
      "https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0",
    );
    expect(parseTrustedHostingUrl("http://github.com/a/b/releases")).toBeNull();
    expect(parseTrustedHostingUrl("https://evil.example/a/b/releases")).toBeNull();
    expect(parseTrustedHostingUrl("https://user:pass@github.com/a/b")).toBeNull();
  });

  it("parses Agent task metadata and cmd: interactive control actions safely", () => {
    const raw = [
      "[CheeseIM Card v1] alert · amber",
      "title=等待拥有者审批",
      "badge=待审批",
      "task=t_9f3a1c",
      "stage=approval",
      "ver=2",
      "status=waiting_approval",
      "action=批准执行|cmd:/agent approve t_9f3a1c n_82be",
      "action=拒绝|cmd:/agent reject t_9f3a1c n_82be",
      "---",
      "- 请确认变更",
      CARD_END_MARKER,
    ].join("\n");

    const parsed = parseBotCardMessage(raw);
    expect(parsed?.taskId).toBe("t_9f3a1c");
    expect(parsed?.stage).toBe("approval");
    expect(parsed?.version).toBe(2);
    expect(parsed?.status).toBe("waiting_approval");
    expect(parsed?.actions[0].command).toBe("/agent approve t_9f3a1c n_82be");
    expect(parsed?.actions[1].command).toBe("/agent reject t_9f3a1c n_82be");

    // Unsafe shell chars in cmd: are NOT parsed as command.
    const unsafe = [
      "[CheeseIM Card v1] alert · amber",
      "title=Injected",
      "action=Run|cmd:/agent approve t_1; rm -rf /",
      "---",
      CARD_END_MARKER,
    ].join("\n");
    expect(parseBotCardMessage(unsafe)?.actions[0].command).toBeUndefined();
  });

  it("parses agent step= and change= headers and rejects malformed values", () => {
    const raw = [
      "[CheeseIM Card v1] digest · emerald",
      "title=Agent 分析完成",
      "task=t_abc123",
      "stage=done",
      "ver=3",
      "status=succeeded",
      "step=read|读取 BotCard.tsx",
      "step=exec|执行 npm test",
      "change=src/webview/components/BotCard.tsx|42|12",
      "---",
      "- 已完成",
      CARD_END_MARKER,
    ].join("\n");

    const parsed = parseBotCardMessage(raw);
    expect(parsed?.steps).toEqual([
      { kind: "read", label: "读取 BotCard.tsx" },
      { kind: "exec", label: "执行 npm test" },
    ]);
    expect(parsed?.changes).toEqual([
      { path: "src/webview/components/BotCard.tsx", additions: 42, deletions: 12 },
    ]);

    expect(
      parseBotCardMessage(raw.replace("step=read|", "step=invalid_kind|")),
    ).toBeNull();
    expect(
      parseBotCardMessage(raw.replace("|42|12", "|-1|12")),
    ).toBeNull();
  });
});

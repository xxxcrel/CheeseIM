import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import {
  AgentMarkdown,
  collectSupersededAgentTaskMsgIds,
  parseFileLinkTarget,
} from "@cheeseim/ui/primitives";

describe("parseFileLinkTarget", () => {
  it("parses file://, absolute, and relative paths with #L and :line ranges", () => {
    expect(
      parseFileLinkTarget("AgentMarkdown.tsx", "file:///repo/src/AgentMarkdown.tsx#L12-L28"),
    ).toEqual({
      label: "AgentMarkdown.tsx",
      rawHref: "file:///repo/src/AgentMarkdown.tsx#L12-L28",
      path: "/repo/src/AgentMarkdown.tsx",
      line: 12,
      endLine: 28,
      ext: "tsx",
    });

    expect(parseFileLinkTarget("main.go", "cmd/cheesebot/main.go:42")).toEqual({
      label: "main.go",
      rawHref: "cmd/cheesebot/main.go:42",
      path: "cmd/cheesebot/main.go",
      line: 42,
      ext: "go",
    });

    expect(parseFileLinkTarget("server", "server/")).toEqual({
      label: "server",
      rawHref: "server/",
      path: "server/",
      ext: "dir",
    });
  });

  it("rejects http(s), javascript:, data:, and command: links", () => {
    expect(parseFileLinkTarget("x", "https://github.com/a/b")).toBeNull();
    expect(parseFileLinkTarget("x", "javascript:alert(1)")).toBeNull();
    expect(parseFileLinkTarget("x", "data:text/html,<script>alert(1)</script>")).toBeNull();
    expect(parseFileLinkTarget("x", "command:workbench.action.terminal.new")).toBeNull();
  });
});

describe("collectSupersededAgentTaskMsgIds", () => {
  const makeCard = (task: string, ver: number, status: string) =>
    [
      "[CheeseIM Card v1] custom · amber",
      `task=${task}`,
      `ver=${ver}`,
      `status=${status}`,
      "title=Agent task",
      "---",
      "body",
      "[End CheeseIM Card]",
    ].join("\n");

  it("marks earlier running messages superseded by higher version or terminal status", () => {
    const ids = collectSupersededAgentTaskMsgIds([
      { id: "m1", text: makeCard("t1", 1, "running") },
      { id: "m2", text: makeCard("t1", 2, "succeeded") },
      { id: "m3", text: makeCard("t2", 1, "running") },
      { id: "m4", text: makeCard("t2", 2, "running") },
      { id: "m5", text: makeCard("t3", 1, "running") },
      { id: "m6", text: "plain message" },
    ]);

    expect(Array.from(ids).sort()).toEqual(["m1", "m3"]);
  });

  it("ignores revoked terminal cards when computing superseded running items", () => {
    const ids = collectSupersededAgentTaskMsgIds([
      { id: "m1", text: makeCard("t1", 1, "running") },
      { id: "m2", text: makeCard("t1", 2, "succeeded"), revoked: true },
    ]);

    expect(ids.size).toBe(0);
  });
});

describe("AgentMarkdown rendering", () => {
  it("renders headings, lists, blockquotes, tables, code blocks, file pills, and escapes XSS", () => {
    const md = [
      "## Summary",
      "",
      "Check **bold**, *italic*, ~~old~~, and `inline()`.",
      "",
      "> Quote line",
      "",
      "- Item 1",
      "  - Nested item",
      "1. First",
      "",
      "| Col A | Col B |",
      "| --- | --- |",
      "| val1 | val2 |",
      "",
      "```ts",
      "const count = 42; // comment",
      "```",
      "",
      "See [ChatPane.tsx](apps/shared/cheese-ui/src/components/ChatPane.tsx#L10-L20)",
      "and [docs](https://github.com/cheeseocean/CheeseIM)",
      "and [bad](javascript:alert(1))",
      "<script>alert(1)</script>",
    ].join("\n");

    const html = renderToStaticMarkup(createElement(AgentMarkdown, { content: md }));
    expect(html).toContain('role="heading"');
    expect(html).toContain("Summary");
    expect(html).toMatch(/<strong[^>]*>bold<\/strong>/);
    expect(html).toMatch(/<em[^>]*>italic<\/em>/);
    expect(html).toContain("<del");
    expect(html).toContain("inline()");
    expect(html).toContain("<blockquote");
    expect(html).toContain("<ul");
    expect(html).toContain("<ol");
    expect(html).toContain("<table");
    expect(html).toContain("val1");
    expect(html).toContain("const");
    expect(html).toContain("42");
    expect(html).toContain("TSX");
    expect(html).toContain("ChatPane.tsx:10-20");
    expect(html).toContain('href="https://github.com/cheeseocean/CheeseIM"');
    expect(html).not.toContain("javascript:alert");
    expect(html).not.toContain("<script>");
    expect(html).toContain("&lt;script&gt;alert(1)&lt;/script&gt;");
  });
});

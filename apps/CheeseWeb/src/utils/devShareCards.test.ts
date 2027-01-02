import { describe, expect, it } from "vitest";
import {
  extractTrustedDevLinks,
  parseDevShareMessage,
  parseSafeCardLines,
} from "@cheeseim/ui";
import {
  encodeCodeShare,
  encodeCommitShare,
  encodeDiffShare,
  encodeLogShare,
} from "../../../CheeseCode/src/shared/shareFormat";

const SHA_1 = "0123456789abcdef0123456789abcdef01234567";
const SHA_2 = "fedcba9876543210fedcba9876543210fedcba98";

describe("parseDevShareMessage", () => {
  it("round-trips CheeseCode snippet / snapshot / commit code shares", () => {
    const snippet = encodeCodeShare({
      variant: "snippet",
      lang: "typescript",
      body: "const answer = 42;",
    });
    expect(snippet.ok).toBe(true);
    if (!snippet.ok) return;
    expect(parseDevShareMessage(snippet.text)).toEqual({
      kind: "code",
      variant: "snippet",
      lang: "typescript",
      body: "const answer = 42;",
    });

    const snapshot = encodeCodeShare({
      variant: "snapshot",
      lang: "go",
      repo: "github.com/acme/cheeseim",
      path: "cmd/main.go",
      range: { startLine: 10, startCol: 1, endLine: 12, endCol: 5 },
      body: "package main\nfunc main() {}",
    });
    expect(snapshot.ok).toBe(true);
    if (!snapshot.ok) return;
    expect(parseDevShareMessage(snapshot.text)).toEqual({
      kind: "code",
      variant: "snapshot",
      lang: "go",
      repo: "github.com/acme/cheeseim",
      path: "cmd/main.go",
      displayLines: "L10\u201312",
      rev: "-",
      range: { startLine: 10, startCol: 1, endLine: 12, endCol: 5 },
      body: "package main\nfunc main() {}",
    });

    const commitCode = encodeCodeShare({
      variant: "commit",
      lang: "java",
      repo: "github.com/acme/cheeseim",
      path: "server/App.java",
      rev: SHA_1,
      range: { startLine: 5, startCol: 1, endLine: 5, endCol: 20 },
      body: "class App {}",
    });
    expect(commitCode.ok).toBe(true);
    if (!commitCode.ok) return;
    expect(parseDevShareMessage(commitCode.text)).toEqual({
      kind: "code",
      variant: "commit",
      lang: "java",
      repo: "github.com/acme/cheeseim",
      path: "server/App.java",
      displayLines: "L5",
      rev: SHA_1,
      range: { startLine: 5, startCol: 1, endLine: 5, endCol: 20 },
      body: "class App {}",
    });
  });

  it("round-trips CheeseCode commit share", () => {
    const encoded = encodeCommitShare({
      repo: "github.com/acme/cheeseim",
      rev: SHA_1,
      subject: "fix: avoid duplicate seq allocation",
    });
    expect(encoded.ok).toBe(true);
    if (!encoded.ok) return;
    expect(parseDevShareMessage(encoded.text)).toEqual({
      kind: "commit",
      repo: "github.com/acme/cheeseim",
      rev: SHA_1,
      subject: "fix: avoid duplicate seq allocation",
    });
  });

  it("round-trips CheeseCode diff share (working / renamed / commits)", () => {
    const working = encodeDiffShare({
      source: "working",
      repo: "github.com/acme/cheeseim",
      oldPath: "src/old.ts",
      newPath: "src/new.ts",
      oldStart: 1,
      oldLines: 2,
      newStart: 1,
      newLines: 2,
      body: " const a = 1;\n-const b = 2;\n+const b = 3;",
    });
    expect(working.ok).toBe(true);
    if (!working.ok) return;
    expect(parseDevShareMessage(working.text)).toEqual({
      kind: "diff",
      source: "working",
      repo: "github.com/acme/cheeseim",
      oldPath: "src/old.ts",
      newPath: "src/new.ts",
      oldStart: 1,
      oldLines: 2,
      newStart: 1,
      newLines: 2,
      body: " const a = 1;\n-const b = 2;\n+const b = 3;",
    });

    const commits = encodeDiffShare({
      source: "commits",
      oldPath: "a.txt",
      newPath: "a.txt",
      baseRev: SHA_1,
      headRev: SHA_2,
      oldStart: 10,
      oldLines: 1,
      newStart: 10,
      newLines: 1,
      body: "-old\n+new",
    });
    expect(commits.ok).toBe(true);
    if (!commits.ok) return;
    expect(parseDevShareMessage(commits.text)).toEqual({
      kind: "diff",
      source: "commits",
      oldPath: "a.txt",
      newPath: "a.txt",
      baseRev: SHA_1,
      headRev: SHA_2,
      oldStart: 10,
      oldLines: 1,
      newStart: 10,
      newLines: 1,
      body: "-old\n+new",
    });
  });

  it("round-trips CheeseCode log share", () => {
    const encoded = encodeLogShare({
      sanitizedBody: "INFO started\nERROR failed",
    });
    expect(encoded.ok).toBe(true);
    if (!encoded.ok) return;
    expect(parseDevShareMessage(encoded.text)).toEqual({
      kind: "log",
      body: "INFO started\nERROR failed",
    });
  });

  it("parses [CheeseIM CI v1] with full and minimal metadata", () => {
    const full = [
      "[CheeseIM CI v1] github-actions · github.com/team/order · build-81 · failed",
      "run=run-81",
      "version=4",
      "branch=main",
      `rev=${SHA_1}`,
      "duration=2m14s",
      "url=https://github.com/team/order/actions/runs/81",
      "---",
      "Unit tests failed in RetryHandlerTest",
      "[End CheeseIM CI]",
    ].join("\n");

    expect(parseDevShareMessage(full)).toEqual({
      kind: "ci",
      source: "github-actions",
      project: "github.com/team/order",
      pipeline: "build-81",
      status: "failed",
      runId: "run-81",
      version: 4,
      branch: "main",
      rev: SHA_1,
      duration: "2m14s",
      url: "https://github.com/team/order/actions/runs/81",
      body: "Unit tests failed in RetryHandlerTest",
    });

    const minimal = [
      "[CheeseIM CI v1] gitlab-ci · gitlab.com/group/app · deploy · recovered",
      "run=901",
      "---",
      "[End CheeseIM CI]",
    ].join("\n");

    expect(parseDevShareMessage(minimal)).toEqual({
      kind: "ci",
      source: "gitlab-ci",
      project: "gitlab.com/group/app",
      pipeline: "deploy",
      status: "recovered",
      runId: "901",
      body: "",
    });
  });

  it("omits unsafe or untrusted url in [CheeseIM CI v1] while accepting custom trusted domains", () => {
    const withCustom = [
      "[CheeseIM CI v1] gitlab-ci · gitlab.internal/team/app · build · succeeded",
      "run=12",
      "url=https://gitlab.internal/team/app/-/pipelines/12",
      "---",
      "ok",
      "[End CheeseIM CI]",
    ].join("\n");

    expect(parseDevShareMessage(withCustom)).not.toHaveProperty("url");
    expect(parseDevShareMessage(withCustom, ["gitlab.internal"])).toMatchObject({
      kind: "ci",
      url: "https://gitlab.internal/team/app/-/pipelines/12",
    });

    const unsafeUrls = [
      "http://github.com/team/order/actions/runs/1",
      "https://user:pass@github.com/team/order/actions/runs/2",
      "javascript:alert(1)",
      "https://evil.example/team/order/actions/runs/3",
    ];
    for (const badUrl of unsafeUrls) {
      const msg = [
        "[CheeseIM CI v1] generic · github.com/team/order · ci · running",
        "run=1",
        `url=${badUrl}`,
        "---",
        "running",
        "[End CheeseIM CI]",
      ].join("\n");
      const parsed = parseDevShareMessage(msg);
      expect(parsed?.kind).toBe("ci");
      if (parsed?.kind === "ci") {
        expect(parsed.url).toBeUndefined();
      }
    }
  });

  it("parses [CheeseIM Card v1] release card with metrics, fields, actions, and body", () => {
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
      "action=危险链接|http://evil.example/x",
      "---",
      "- 新增 **Bot 富文本卡片**（`alert` / `release`）",
      "<script>alert(1)</script>",
      "[End CheeseIM Card]",
    ].join("\n");

    expect(parseDevShareMessage(raw)).toEqual({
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
      body: "- 新增 **Bot 富文本卡片**（`alert` / `release`）\n<script>alert(1)</script>",
    });
  });

  it("parses [CheeseIM Card v1] step= and change= metadata and rejects invalid entries", () => {
    const msg = [
      "[CheeseIM Card v1] custom · emerald",
      "task=task-42",
      "ver=3",
      "status=succeeded",
      "title=Done",
      "step=think|Planning changes",
      "step=edit|Updated AgentMarkdown.tsx",
      "change=src/a.ts|12|3",
      "change=src/b.ts|0|4",
      "---",
      "All set.",
      "[End CheeseIM Card]",
    ].join("\n");

    expect(parseDevShareMessage(msg)).toMatchObject({
      kind: "card",
      taskId: "task-42",
      version: 3,
      status: "succeeded",
      steps: [
        { kind: "think", label: "Planning changes" },
        { kind: "edit", label: "Updated AgentMarkdown.tsx" },
      ],
      changes: [
        { path: "src/a.ts", additions: 12, deletions: 3 },
        { path: "src/b.ts", additions: 0, deletions: 4 },
      ],
    });

    expect(
      parseDevShareMessage(
        "[CheeseIM Card v1] custom · amber\ntitle=x\nstep=bogus|abc\n---\n[End CheeseIM Card]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM Card v1] custom · amber\ntitle=x\nchange=src/a.ts|-1|2\n---\n[End CheeseIM Card]",
      ),
    ).toBeNull();
  });

  it("supports all [CheeseIM Card v1] templates/tones and rejects malformed cards", () => {
    const combos: Array<[string, string]> = [
      ["alert", "rose"],
      ["release", "emerald"],
      ["digest", "sky"],
      ["custom", "amber"],
      ["custom", "slate"],
    ];
    for (const [template, tone] of combos) {
      const msg = [
        `[CheeseIM Card v1] ${template} · ${tone}`,
        "title=Test",
        "---",
        "[End CheeseIM Card]",
      ].join("\n");
      expect(parseDevShareMessage(msg)).toMatchObject({
        kind: "card",
        template,
        tone,
        title: "Test",
        metrics: [],
        fields: [],
        actions: [],
        body: "",
      });
    }

    expect(
      parseDevShareMessage("[CheeseIM Card v2] alert · rose\ntitle=x\n---\n[End CheeseIM Card]"),
    ).toBeNull();
    expect(
      parseDevShareMessage("[CheeseIM Card v1] bogus · rose\ntitle=x\n---\n[End CheeseIM Card]"),
    ).toBeNull();
    expect(
      parseDevShareMessage("[CheeseIM Card v1] alert · neon\ntitle=x\n---\n[End CheeseIM Card]"),
    ).toBeNull();
    expect(
      parseDevShareMessage("[CheeseIM Card v1] alert · rose\nbadge=no-title\n---\n[End CheeseIM Card]"),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM Card v1] alert · rose\ntitle=x\nmetric=a|1\nmetric=b|2\nmetric=c|3\nmetric=d|4\nmetric=e|5\n---\n[End CheeseIM Card]",
      ),
    ).toBeNull();
  });

  it("tokenizes safe card Markdown lines without executing HTML", () => {
    expect(
      parseSafeCardLines("- **Bold** and `code`\n\n<script>alert(1)</script>"),
    ).toEqual([
      {
        kind: "bullet",
        segments: [
          { kind: "bold", text: "Bold" },
          { kind: "text", text: " and " },
          { kind: "code", text: "code" },
        ],
      },
      { kind: "spacer" },
      {
        kind: "text",
        segments: [{ kind: "text", text: "<script>alert(1)</script>" }],
      },
    ]);
  });

  it("returns null for malformed [CheeseIM CI v1] messages", () => {
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v2] github-actions · github.com/team/order · ci · failed\nrun=1\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] unknown-src · github.com/team/order · ci · failed\nrun=1\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · bogus\nrun=1\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · failed\nversion=4\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · failed\nrun=1\nrun=2\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · failed\nrun=1\nversion=0\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · failed\nrun=1\nrev=short\n---\nx\n[End CheeseIM CI]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM CI v1] github-actions · github.com/team/order · ci · failed\nrun=1\n---\nline\n[End CheeseIM CI]\nmore\n[End CheeseIM CI]",
      ),
    ).toBeNull();
  });

  it("returns null for malformed, truncated, or unknown version messages", () => {
    expect(parseDevShareMessage("hello world")).toBeNull();
    expect(parseDevShareMessage("[CheeseIM Code v2] ts · 仅片段\n---\nx\n[End CheeseIM Code]")).toBeNull();
    expect(parseDevShareMessage("[CheeseIM Code v1] ts · 仅片段\n---\nx")).toBeNull();
    expect(parseDevShareMessage("[CheeseIM Commit v1] repo\nrev=short\n---\nsubject\n[End CheeseIM Commit]")).toBeNull();
    expect(parseDevShareMessage("[CheeseIM Log v1]\nline1\n[End CheeseIM Log]\nline2\n[End CheeseIM Log]")).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM Diff v1] 工作树 · a.ts\nsource=working\noldPath=../a.ts\nnewPath=a.ts\nhunk=@@ -1,1 +1,1 @@\n---\n+x\n[End CheeseIM Diff]",
      ),
    ).toBeNull();
    expect(
      parseDevShareMessage(
        "[CheeseIM Diff v1] 工作树 · a.ts\nsource=working\noldPath=a.ts\nnewPath=a.ts\nhunk=@@ -1,1 +1,1 @@\n---\nnot-a-diff-line\n[End CheeseIM Diff]",
      ),
    ).toBeNull();
  });
});

describe("extractTrustedDevLinks", () => {
  it("extracts and deduplicates GitHub, GitLab, and Gitee PR/MR/Issue links", () => {
    const text = [
      "See https://github.com/acme/cheeseim/pull/42, and again https://github.com/acme/cheeseim/pull/42.",
      "Issue: (https://github.com/acme/cheeseim/issues/7)",
      "GitLab MR: https://gitlab.com/group/sub/cheeseim/-/merge_requests/19",
      "GitLab Issue: https://gitlab.com/group/sub/cheeseim/-/issues/88",
      "Gitee PR: https://gitee.com/acme/cheeseim/pulls/12",
      "Gitee Issue: https://gitee.com/acme/cheeseim/issues/I9ABC1",
    ].join("\n");

    expect(extractTrustedDevLinks(text)).toEqual([
      {
        platform: "github",
        kind: "pr",
        host: "github.com",
        repoKey: "github.com/acme/cheeseim",
        number: "42",
        label: "PR #42",
        url: "https://github.com/acme/cheeseim/pull/42",
      },
      {
        platform: "github",
        kind: "issue",
        host: "github.com",
        repoKey: "github.com/acme/cheeseim",
        number: "7",
        label: "Issue #7",
        url: "https://github.com/acme/cheeseim/issues/7",
      },
      {
        platform: "gitlab",
        kind: "mr",
        host: "gitlab.com",
        repoKey: "gitlab.com/group/sub/cheeseim",
        number: "19",
        label: "MR !19",
        url: "https://gitlab.com/group/sub/cheeseim/-/merge_requests/19",
      },
      {
        platform: "gitlab",
        kind: "issue",
        host: "gitlab.com",
        repoKey: "gitlab.com/group/sub/cheeseim",
        number: "88",
        label: "Issue #88",
        url: "https://gitlab.com/group/sub/cheeseim/-/issues/88",
      },
      {
        platform: "gitee",
        kind: "pr",
        host: "gitee.com",
        repoKey: "gitee.com/acme/cheeseim",
        number: "12",
        label: "PR !12",
        url: "https://gitee.com/acme/cheeseim/pulls/12",
      },
      {
        platform: "gitee",
        kind: "issue",
        host: "gitee.com",
        repoKey: "gitee.com/acme/cheeseim",
        number: "I9ABC1",
        label: "Issue #I9ABC1",
        url: "https://gitee.com/acme/cheeseim/issues/I9ABC1",
      },
    ]);
  });

  it("supports custom trustedDomains", () => {
    const links = extractTrustedDevLinks(
      "https://git.corp.internal/team/app/-/merge_requests/5",
      ["git.corp.internal"],
    );
    expect(links).toHaveLength(1);
    expect(links[0]).toMatchObject({
      platform: "gitlab",
      kind: "mr",
      host: "git.corp.internal",
      label: "MR !5",
    });
  });

  it("rejects untrusted domains, non-HTTPS, userinfo, control chars, and pseudo-schemes", () => {
    const malicious = [
      "http://github.com/acme/repo/pull/1",
      "https://user:pass@github.com/acme/repo/pull/2",
      "https://evil.com/acme/repo/pull/3",
      "https://github.com.evil.com/acme/repo/pull/4",
      "javascript:https://github.com/acme/repo/pull/5",
      "command:https://github.com/acme/repo/pull/6",
      "https://github.com/acme/repo/pull/7\x00",
      "https://github.com/acme/../repo/pull/8",
      "https://github.com/acme/repo/pull/9%2f..%2f10",
    ].join("\n");

    expect(extractTrustedDevLinks(malicious)).toEqual([]);
  });
});

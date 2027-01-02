import { describe, expect, it } from "vitest";
import {
  DEFAULT_TRUSTED_HOSTING_DOMAINS,
  buildCommitExternalUrl,
  extractTrustedHostingLinks,
  normalizeTrustedDomains,
  parseTrustedHostingLink,
} from "../../src/shared/linkParser";

const SHA1 = "0123456789abcdef0123456789abcdef01234567";

describe("linkParser trusted hosting links", () => {
  it("parses GitHub, GitLab, and Gitee PR/MR/Issue links", () => {
    expect(
      parseTrustedHostingLink("https://github.com/cheeseim/core/pull/42"),
    ).toEqual({
      url: "https://github.com/cheeseim/core/pull/42",
      host: "github.com",
      repoKey: "github.com/cheeseim/core",
      kind: "pr",
      number: "42",
      label: "PR #42",
    });

    expect(
      parseTrustedHostingLink("https://github.com/cheeseim/core/issues/9"),
    ).toEqual({
      url: "https://github.com/cheeseim/core/issues/9",
      host: "github.com",
      repoKey: "github.com/cheeseim/core",
      kind: "issue",
      number: "9",
      label: "Issue #9",
    });

    expect(
      parseTrustedHostingLink(
        "https://gitlab.com/org/team/app/-/merge_requests/18",
      ),
    ).toEqual({
      url: "https://gitlab.com/org/team/app/-/merge_requests/18",
      host: "gitlab.com",
      repoKey: "gitlab.com/org/team/app",
      kind: "mr",
      number: "18",
      label: "MR !18",
    });

    expect(
      parseTrustedHostingLink("https://gitee.com/team/repo/pulls/7"),
    ).toEqual({
      url: "https://gitee.com/team/repo/pulls/7",
      host: "gitee.com",
      repoKey: "gitee.com/team/repo",
      kind: "pr",
      number: "7",
      label: "PR !7",
    });

    expect(
      parseTrustedHostingLink("https://gitee.com/team/repo/issues/I9A2B"),
    ).toEqual({
      url: "https://gitee.com/team/repo/issues/I9A2B",
      host: "gitee.com",
      repoKey: "gitee.com/team/repo",
      kind: "issue",
      number: "I9A2B",
      label: "Issue #I9A2B",
    });
  });

  it("supports custom trusted hosting domains", () => {
    const domains = normalizeTrustedDomains(["git.corp.internal"]);
    expect(domains).toEqual(["git.corp.internal"]);
    expect(
      parseTrustedHostingLink(
        "https://git.corp.internal/platform/im/-/merge_requests/101",
        domains,
      )?.label,
    ).toBe("MR !101");
  });

  it("rejects non-HTTPS, userinfo, control chars, command/js URIs, and untrusted domains", () => {
    const bad = [
      "http://github.com/cheeseim/core/pull/1",
      "https://user:pass@github.com/cheeseim/core/pull/1",
      "javascript:alert(1)",
      "command:workbench.action.terminal.new",
      "file:///etc/passwd",
      "https://evil.example/cheeseim/core/pull/1",
      "https://github.com/cheeseim/core/pull/1\nfoo",
    ];
    for (const url of bad) {
      expect(parseTrustedHostingLink(url, DEFAULT_TRUSTED_HOSTING_DOMAINS)).toBeNull();
    }
  });

  it("extracts and deduplicates links from plain text", () => {
    const text =
      "请看 https://github.com/cheeseim/core/pull/42，以及 https://github.com/cheeseim/core/pull/42 和 https://github.com/cheeseim/core/issues/5。";
    const links = extractTrustedHostingLinks(text);
    expect(links).toHaveLength(2);
    expect(links.map((l) => l.label)).toEqual(["PR #42", "Issue #5"]);
  });

  it("builds verified commit external URLs only for trusted hosts and full hex hashes", () => {
    expect(buildCommitExternalUrl("github.com/cheeseim/core", SHA1)).toBe(
      `https://github.com/cheeseim/core/commit/${SHA1}`,
    );
    expect(buildCommitExternalUrl("gitlab.com/org/team/app", SHA1)).toBe(
      `https://gitlab.com/org/team/app/-/commit/${SHA1}`,
    );
    expect(buildCommitExternalUrl("evil.example/a/b", SHA1)).toBeNull();
    expect(buildCommitExternalUrl("github.com/cheeseim/core", "deadbeef")).toBeNull();
  });
});

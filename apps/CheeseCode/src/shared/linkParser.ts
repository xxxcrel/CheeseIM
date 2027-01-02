/**
 * 受信任代码托管平台 PR / MR / Issue 链接解析与 Commit 外链构造。
 * 仅做纯本地确定性字符串/URL 校验，不发起网络请求。
 */

export const DEFAULT_TRUSTED_HOSTING_DOMAINS: readonly string[] = [
  "github.com",
  "gitlab.com",
  "gitee.com",
];

export type TrustedLinkKind = "pr" | "mr" | "issue" | "ci";

export interface TrustedHostingLink {
  url: string;
  host: string;
  repoKey: string;
  kind: TrustedLinkKind;
  number: string;
  label: string;
}

const CONTROL_CHAR_RE = /[\u0000-\u001f\u007f]/;
const URL_SCAN_RE = /https:\/\/[^\s<>"'`\])]+/gi;
const FULL_COMMIT_HEX_RE = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i;

function normalizeDomainEntry(raw: string): string | null {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim().toLowerCase().replace(/^https?:\/\//, "").replace(/\/+$/, "");
  if (!trimmed || CONTROL_CHAR_RE.test(trimmed)) return null;
  if (trimmed.includes("@") || trimmed.includes("/") || trimmed.includes("?") || trimmed.includes("#")) {
    return null;
  }
  return trimmed;
}

/**
 * 规范化受信任托管域名白名单；未提供或过滤后为空时回退默认白名单。
 */
export function normalizeTrustedDomains(domains?: readonly string[]): string[] {
  if (!Array.isArray(domains) || domains.length === 0) {
    return [...DEFAULT_TRUSTED_HOSTING_DOMAINS];
  }
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of domains) {
    const norm = normalizeDomainEntry(raw);
    if (norm && !seen.has(norm)) {
      seen.add(norm);
      out.push(norm);
    }
  }
  return out.length > 0 ? out : [...DEFAULT_TRUSTED_HOSTING_DOMAINS];
}

function isHostTrusted(urlHost: string, trustedDomains: readonly string[]): boolean {
  const hostLower = urlHost.toLowerCase();
  const hostnameOnly = hostLower.replace(/:\d+$/, "");
  for (const entry of trustedDomains) {
    if (hostLower === entry || hostnameOnly === entry) {
      return true;
    }
  }
  return false;
}

function hasSafePathSegments(segments: readonly string[]): boolean {
  for (const seg of segments) {
    if (!seg || seg === "." || seg === ".." || CONTROL_CHAR_RE.test(seg) || seg.includes("\\")) {
      return false;
    }
  }
  return true;
}

function trimTrailingPunctuation(raw: string): string {
  return raw.replace(/[.,;:!?。，；：！？]+$/, "");
}

/**
 * 解析单个受信任托管平台 PR / MR / Issue HTTPS 链接。
 * 拒绝非 HTTPS、userinfo、控制字符及白名单外域名。
 */
export function parseTrustedHostingLink(
  rawUrl: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_HOSTING_DOMAINS,
): TrustedHostingLink | null {
  if (typeof rawUrl !== "string") return null;
  const candidate = trimTrailingPunctuation(rawUrl.trim());
  if (!candidate || candidate.length > 2048 || CONTROL_CHAR_RE.test(candidate)) {
    return null;
  }

  let parsed: URL;
  try {
    parsed = new URL(candidate);
  } catch {
    return null;
  }

  if (parsed.protocol !== "https:") return null;
  if (parsed.username || parsed.password) return null;

  const allowlist = normalizeTrustedDomains(trustedDomains);
  const host = parsed.host.toLowerCase();
  if (!isHostTrusted(host, allowlist)) {
    return null;
  }

  const rawPath = parsed.pathname.replace(/\/+$/, "");
  const segments = rawPath.split("/").filter(Boolean);
  if (segments.length < 4 || !hasSafePathSegments(segments)) {
    return null;
  }

  const hostname = parsed.hostname.toLowerCase();

  // GitLab: /{group...}/{repo}/-/merge_requests/{num} or /-/issues/{num}
  const dashIdx = segments.indexOf("-");
  if (dashIdx >= 2 && dashIdx + 2 < segments.length) {
    const repoParts = segments.slice(0, dashIdx);
    const kindSeg = segments[dashIdx + 1];
    const idSeg = segments[dashIdx + 2];
    const repoKey = `${host}/${repoParts.join("/")}`;
    if (kindSeg === "merge_requests" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/-/merge_requests/${idSeg}`,
        host,
        repoKey,
        kind: "mr",
        number: idSeg,
        label: `MR !${idSeg}`,
      };
    }
    if (kindSeg === "issues" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/-/issues/${idSeg}`,
        host,
        repoKey,
        kind: "issue",
        number: idSeg,
        label: `Issue #${idSeg}`,
      };
    }
    if (kindSeg === "pipelines" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/-/pipelines/${idSeg}`,
        host,
        repoKey,
        kind: "ci",
        number: idSeg,
        label: `Pipeline #${idSeg}`,
      };
    }
  }

  // Gitee: /{owner}/{repo}/pulls/{num} or /issues/{id}
  if (segments.length >= 4 && (hostname === "gitee.com" || hostname.startsWith("gitee."))) {
    const repoParts = segments.slice(0, 2);
    const kindSeg = segments[2];
    const idSeg = segments[3];
    const repoKey = `${host}/${repoParts.join("/")}`;
    if (kindSeg === "pulls" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/pulls/${idSeg}`,
        host,
        repoKey,
        kind: "pr",
        number: idSeg,
        label: `PR !${idSeg}`,
      };
    }
    if (kindSeg === "issues" && /^[A-Za-z0-9]+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/issues/${idSeg}`,
        host,
        repoKey,
        kind: "issue",
        number: idSeg,
        label: `Issue #${idSeg}`,
      };
    }
    if (
      segments.length >= 5 &&
      kindSeg === "actions" &&
      idSeg === "runs" &&
      /^\d+$/.test(segments[4])
    ) {
      return {
        url: `https://${repoKey}/actions/runs/${segments[4]}`,
        host,
        repoKey,
        kind: "ci",
        number: segments[4],
        label: `CI #${segments[4]}`,
      };
    }
  }

  // GitHub (and standard two-segment hosts): /{owner}/{repo}/pull/{num} or /issues/{num}
  if (segments.length >= 4) {
    const repoParts = segments.slice(0, 2);
    const kindSeg = segments[2];
    const idSeg = segments[3];
    const repoKey = `${host}/${repoParts.join("/")}`;
    if (kindSeg === "pull" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/pull/${idSeg}`,
        host,
        repoKey,
        kind: "pr",
        number: idSeg,
        label: `PR #${idSeg}`,
      };
    }
    if (kindSeg === "pulls" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/pulls/${idSeg}`,
        host,
        repoKey,
        kind: "pr",
        number: idSeg,
        label: `PR !${idSeg}`,
      };
    }
    if (kindSeg === "issues" && /^\d+$/.test(idSeg)) {
      return {
        url: `https://${repoKey}/issues/${idSeg}`,
        host,
        repoKey,
        kind: "issue",
        number: idSeg,
        label: `Issue #${idSeg}`,
      };
    }
    if (
      segments.length >= 5 &&
      kindSeg === "actions" &&
      idSeg === "runs" &&
      /^\d+$/.test(segments[4])
    ) {
      return {
        url: `https://${repoKey}/actions/runs/${segments[4]}`,
        host,
        repoKey,
        kind: "ci",
        number: segments[4],
        label: `CI #${segments[4]}`,
      };
    }
  }

  return null;
}

/**
 * 校验任意受信任托管平台的 HTTPS 外链（如 Releases、Actions、PR、Issue）。
 * 拒绝非 HTTPS、userinfo、控制字符、不安全路径段及白名单外域名。
 */
export function parseTrustedHostingUrl(
  rawUrl: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_HOSTING_DOMAINS,
): { url: string; host: string; repoKey: string; label: string } | null {
  if (typeof rawUrl !== "string") return null;
  const candidate = trimTrailingPunctuation(rawUrl.trim());
  if (!candidate || candidate.length > 2048 || CONTROL_CHAR_RE.test(candidate)) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(candidate);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" || parsed.username || parsed.password) {
    return null;
  }
  const allowlist = normalizeTrustedDomains(trustedDomains);
  const host = parsed.host.toLowerCase();
  if (!isHostTrusted(host, allowlist)) {
    return null;
  }
  const segments = parsed.pathname.replace(/\/+$/, "").split("/").filter(Boolean);
  if (!hasSafePathSegments(segments)) {
    return null;
  }
  const repoKey =
    segments.length >= 2 ? `${host}/${segments[0]}/${segments[1]}` : host;
  return {
    url: parsed.toString(),
    host,
    repoKey,
    label: segments.length >= 2 ? `${segments[0]}/${segments[1]}` : host,
  };
}

/**
 * 从普通文本中提取并去重受信任托管平台的 PR / MR / Issue HTTPS 链接。
 */
export function extractTrustedHostingLinks(
  text: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_HOSTING_DOMAINS,
): TrustedHostingLink[] {
  if (typeof text !== "string" || !text.includes("https://")) {
    return [];
  }
  const allowlist = normalizeTrustedDomains(trustedDomains);
  const seen = new Set<string>();
  const out: TrustedHostingLink[] = [];
  const matches = text.match(URL_SCAN_RE);
  if (!matches) return [];
  for (const raw of matches) {
    const link = parseTrustedHostingLink(raw, allowlist);
    if (link && !seen.has(link.url)) {
      seen.add(link.url);
      out.push(link);
    }
  }
  return out;
}

/**
 * 根据规范化 repoKey 与完整提交哈希构造受信任托管平台的只读 Commit HTTPS URL。
 */
export function buildCommitExternalUrl(
  repoKey: string,
  rev: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_HOSTING_DOMAINS,
): string | null {
  if (typeof repoKey !== "string" || typeof rev !== "string") {
    return null;
  }
  if (!FULL_COMMIT_HEX_RE.test(rev) || CONTROL_CHAR_RE.test(repoKey)) {
    return null;
  }
  const cleaned = repoKey.trim().replace(/^\/+|\/+$/g, "");
  const parts = cleaned.split("/");
  if (parts.length < 3 || !hasSafePathSegments(parts)) {
    return null;
  }
  const host = parts[0].toLowerCase();
  const allowlist = normalizeTrustedDomains(trustedDomains);
  if (!isHostTrusted(host, allowlist)) {
    return null;
  }
  const hostname = host.replace(/:\d+$/, "");
  const namespace = parts.slice(1).join("/");
  const isGitLabStyle = hostname.startsWith("gitlab.") || parts.length > 3;
  const candidate = isGitLabStyle
    ? `https://${host}/${namespace}/-/commit/${rev}`
    : `https://${host}/${namespace}/commit/${rev}`;
  try {
    const u = new URL(candidate);
    if (u.protocol !== "https:" || u.username || u.password) return null;
    return candidate;
  } catch {
    return null;
  }
}

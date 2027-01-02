/**
 * 跨端研发分享消息（Code / Commit / Diff / Log）与受信任 PR/MR/Issue 链接的纯本地解析器。
 * 零外部依赖（无 SDK / Zustand / React 导入），与 CheeseCode wire 格式 1:1 对齐。
 */

import type {
  AgentFileChange,
  AgentStepItem,
  AgentStepKind,
} from "../primitives/AgentActivityBars";

export const CODE_HEADER_PREFIX = "[CheeseIM Code v1] ";
export const CODE_END_MARKER = "[End CheeseIM Code]";
export const COMMIT_HEADER_PREFIX = "[CheeseIM Commit v1] ";
export const COMMIT_END_MARKER = "[End CheeseIM Commit]";
export const DIFF_HEADER_PREFIX = "[CheeseIM Diff v1] ";
export const DIFF_END_MARKER = "[End CheeseIM Diff]";
export const LOG_HEADER_MARKER = "[CheeseIM Log v1]";
export const LOG_END_MARKER = "[End CheeseIM Log]";
export const CI_HEADER_PREFIX = "[CheeseIM CI v1] ";
export const CI_END_MARKER = "[End CheeseIM CI]";
export const CARD_HEADER_PREFIX = "[CheeseIM Card v1] ";
export const CARD_END_MARKER = "[End CheeseIM Card]";

export const DEFAULT_TRUSTED_DEV_DOMAINS = [
  "github.com",
  "gitlab.com",
  "gitee.com",
] as const;

export type DiffSource = "working" | "staged" | "commits";
export type CiSource =
  | "github-actions"
  | "gitlab-ci"
  | "gitea-actions"
  | "jenkins"
  | "generic";
export type CiStatus =
  | "failed"
  | "recovered"
  | "succeeded"
  | "running"
  | "cancelled";

export type CardTemplate = "alert" | "release" | "digest" | "custom";
export type CardTone =
  | "amber"
  | "emerald"
  | "rose"
  | "sky"
  | "violet"
  | "slate";

export interface CardMetric {
  label: string;
  value: string;
}

export interface CardField {
  key: string;
  value: string;
}

export interface CardAction {
  label: string;
  url: string;
  command?: string;
}

export type AgentTaskStatus =
  | "running"
  | "waiting_approval"
  | "succeeded"
  | "failed"
  | "cancelled"
  | "timed_out";

export type SafeCardSegment =
  | { kind: "text"; text: string }
  | { kind: "bold"; text: string }
  | { kind: "code"; text: string };

export type SafeCardLine =
  | { kind: "bullet"; segments: SafeCardSegment[] }
  | { kind: "text"; segments: SafeCardSegment[] }
  | { kind: "spacer" };

export interface TextRange {
  startLine: number;
  startCol: number;
  endLine: number;
  endCol: number;
}

export type ParsedDevShareMessage =
  | {
      kind: "code";
      variant: "commit";
      lang: string;
      repo: string;
      path: string;
      displayLines: string;
      rev: string;
      range: TextRange;
      body: string;
    }
  | {
      kind: "code";
      variant: "snapshot";
      lang: string;
      repo: string;
      path: string;
      displayLines: string;
      rev: "-";
      range: TextRange;
      body: string;
    }
  | {
      kind: "code";
      variant: "snippet";
      lang: string;
      body: string;
    }
  | {
      kind: "commit";
      repo: string;
      rev: string;
      subject: string;
    }
  | {
      kind: "diff";
      source: DiffSource;
      repo?: string;
      oldPath: string;
      newPath: string;
      baseRev?: string;
      headRev?: string;
      oldStart: number;
      oldLines: number;
      newStart: number;
      newLines: number;
      body: string;
    }
  | {
      kind: "log";
      body: string;
    }
  | {
      kind: "ci";
      source: CiSource;
      project: string;
      pipeline: string;
      status: CiStatus;
      runId: string;
      version?: number;
      branch?: string;
      rev?: string;
      duration?: string;
      url?: string;
      body: string;
    }
  | {
      kind: "card";
      template: CardTemplate;
      tone: CardTone;
      title: string;
      subtitle?: string;
      badge?: string;
      taskId?: string;
      stage?: string;
      version?: number;
      status?: AgentTaskStatus;
      metrics: CardMetric[];
      fields: CardField[];
      actions: CardAction[];
      steps?: AgentStepItem[];
      changes?: AgentFileChange[];
      body: string;
    };

export type DevLinkKind = "pr" | "mr" | "issue";
export type DevLinkPlatform = "github" | "gitlab" | "gitee";

export interface ParsedDevLink {
  platform: DevLinkPlatform;
  kind: DevLinkKind;
  host: string;
  repoKey: string;
  number: string;
  label: string;
  url: string;
}

const HEADER_SEP = " · ";
const EN_DASH = "\u2013";
const TAG_COMMIT = "提交";
const TAG_SNAPSHOT = "工作区快照";
const TAG_SNIPPET = "仅片段";

const TAG_TO_DIFF_SOURCE: Record<string, DiffSource> = {
  working: "working",
  staged: "staged",
  commits: "commits",
  工作树: "working",
  暂存区: "staged",
  提交对比: "commits",
};

const VALID_CI_SOURCES = new Set<CiSource>([
  "github-actions",
  "gitlab-ci",
  "gitea-actions",
  "jenkins",
  "generic",
]);

const VALID_CI_STATUSES = new Set<CiStatus>([
  "failed",
  "recovered",
  "succeeded",
  "running",
  "cancelled",
]);

const VALID_CARD_TEMPLATES = new Set<CardTemplate>([
  "alert",
  "release",
  "digest",
  "custom",
]);

const VALID_CARD_TONES = new Set<CardTone>([
  "amber",
  "emerald",
  "rose",
  "sky",
  "violet",
  "slate",
]);

const VALID_AGENT_TASK_STATUSES = new Set<AgentTaskStatus>([
  "running",
  "waiting_approval",
  "succeeded",
  "failed",
  "cancelled",
  "timed_out",
]);

const SAFE_AGENT_CMD_RE = /^\/agent [a-zA-Z0-9 _./:-]{1,192}$/;

function parseSafeAgentCommand(raw: string): string | null {
  if (!raw.startsWith("cmd:")) return null;
  const cmd = raw.slice(4).trim();
  if (!SAFE_AGENT_CMD_RE.test(cmd)) return null;
  return cmd;
}

const MAX_CARD_METRICS = 4;
const MAX_CARD_FIELDS = 8;
const MAX_CARD_ACTIONS = 3;

const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
const FULL_HEX_RE = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i;
const POSITIVE_INT_RE = /^[1-9]\d*$/;
const RANGE_SPEC_RE = /^(\d+):(\d+)-(\d+):(\d+)$/;
const HUNK_SPEC_RE = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/;

function isPositiveSafeInt(n: number): boolean {
  return typeof n === "number" && Number.isSafeInteger(n) && n >= 1;
}

function isNonNegativeSafeInt(n: number): boolean {
  return typeof n === "number" && Number.isSafeInteger(n) && n >= 0;
}

function isValidTextRange(range: TextRange): boolean {
  if (
    !isPositiveSafeInt(range.startLine) ||
    !isPositiveSafeInt(range.startCol) ||
    !isPositiveSafeInt(range.endLine) ||
    !isPositiveSafeInt(range.endCol)
  ) {
    return false;
  }
  if (range.endLine < range.startLine) {
    return false;
  }
  if (range.endLine === range.startLine && range.endCol <= range.startCol) {
    return false;
  }
  return true;
}

function formatDisplayLines(range: TextRange): string {
  const endLine =
    range.endCol === 1 && range.endLine > range.startLine
      ? range.endLine - 1
      : range.endLine;
  if (range.startLine === endLine) {
    return `L${range.startLine}`;
  }
  return `L${range.startLine}${EN_DASH}${endLine}`;
}

function validateRelativeRepoPath(p: string): boolean {
  if (typeof p !== "string" || p.length === 0) {
    return false;
  }
  if (CONTROL_CHAR_RE.test(p)) {
    return false;
  }
  if (p.includes("\\") || p.startsWith("/") || p.endsWith("/")) {
    return false;
  }
  if (/^[A-Za-z]:/.test(p)) {
    return false;
  }
  for (const seg of p.split("/")) {
    if (seg === "" || seg === "." || seg === "..") {
      return false;
    }
  }
  return true;
}

function hasHeaderHazard(value: string): boolean {
  return value.includes("\n") || value.includes("\r") || value.includes(HEADER_SEP);
}

function hasStandaloneLine(body: string, marker: string): boolean {
  return body.split("\n").some((line) => line === marker);
}

function isValidDiffBody(body: string): boolean {
  if (typeof body !== "string" || body.length === 0) {
    return false;
  }
  for (const line of body.split("\n")) {
    if (line === DIFF_END_MARKER || line.length === 0) {
      return false;
    }
    const prefix = line.charCodeAt(0);
    if (prefix !== 43 && prefix !== 45 && prefix !== 32) {
      return false;
    }
  }
  return true;
}

function parseRangeSpec(spec: string): TextRange | null {
  const match = RANGE_SPEC_RE.exec(spec);
  if (!match) {
    return null;
  }
  const range: TextRange = {
    startLine: Number(match[1]),
    startCol: Number(match[2]),
    endLine: Number(match[3]),
    endCol: Number(match[4]),
  };
  return isValidTextRange(range) ? range : null;
}

function parseCodeShare(rawText: string): ParsedDevShareMessage | null {
  const endSuffix = `\n${CODE_END_MARKER}`;
  if (!rawText.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = rawText.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const headerLine = rawText.slice(CODE_HEADER_PREFIX.length, firstNl);
  if (headerLine.includes("\r")) {
    return null;
  }

  const parts = headerLine.split(HEADER_SEP);
  const afterHeader = rawText.slice(firstNl + 1, rawText.length - endSuffix.length);

  if (parts.length === 2 && parts[1] === TAG_SNIPPET) {
    const lang = parts[0];
    if (lang.trim().length === 0 || !afterHeader.startsWith("---\n")) {
      return null;
    }
    const body = afterHeader.slice(4);
    if (hasStandaloneLine(body, CODE_END_MARKER)) {
      return null;
    }
    return {
      kind: "code",
      variant: "snippet",
      lang,
      body,
    };
  }

  if (parts.length === 5 && (parts[4] === TAG_COMMIT || parts[4] === TAG_SNAPSHOT)) {
    const [lang, repo, path, displayLines, tag] = parts;
    if (lang.trim().length === 0 || repo.trim().length === 0) {
      return null;
    }
    if (!validateRelativeRepoPath(path) || afterHeader.startsWith("---\n")) {
      return null;
    }

    const sepToken = "\n---\n";
    const sepIdx = afterHeader.indexOf(sepToken);
    if (sepIdx < 0) {
      return null;
    }
    const metaText = afterHeader.slice(0, sepIdx);
    const body = afterHeader.slice(sepIdx + sepToken.length);
    if (hasStandaloneLine(body, CODE_END_MARKER)) {
      return null;
    }

    let rev: string | undefined;
    let rangeSpec: string | undefined;
    for (const line of metaText.split("\n")) {
      if (line.includes("\r")) {
        return null;
      }
      if (line.startsWith("rev=")) {
        if (rev !== undefined) return null;
        rev = line.slice(4);
      } else if (line.startsWith("range=")) {
        if (rangeSpec !== undefined) return null;
        rangeSpec = line.slice(6);
      } else {
        return null;
      }
    }

    if (rev === undefined || rangeSpec === undefined) {
      return null;
    }
    const range = parseRangeSpec(rangeSpec);
    if (!range || displayLines !== formatDisplayLines(range)) {
      return null;
    }

    if (tag === TAG_COMMIT) {
      if (!FULL_HEX_RE.test(rev)) {
        return null;
      }
      return {
        kind: "code",
        variant: "commit",
        lang,
        repo,
        path,
        displayLines,
        rev,
        range,
        body,
      };
    }

    if (rev !== "-") {
      return null;
    }
    return {
      kind: "code",
      variant: "snapshot",
      lang,
      repo,
      path,
      displayLines,
      rev: "-",
      range,
      body,
    };
  }

  return null;
}

function parseCommitShare(rawText: string): ParsedDevShareMessage | null {
  const endSuffix = `\n${COMMIT_END_MARKER}`;
  if (!rawText.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = rawText.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const repo = rawText.slice(COMMIT_HEADER_PREFIX.length, firstNl);
  if (repo.trim().length === 0 || repo.includes("\r")) {
    return null;
  }

  const afterHeader = rawText.slice(firstNl + 1, rawText.length - endSuffix.length);
  const sepToken = "\n---\n";
  const sepIdx = afterHeader.indexOf(sepToken);
  if (sepIdx < 0) {
    return null;
  }
  const metaText = afterHeader.slice(0, sepIdx);
  const subject = afterHeader.slice(sepIdx + sepToken.length);

  const metaLines = metaText.split("\n");
  if (metaLines.length !== 1 || !metaLines[0].startsWith("rev=")) {
    return null;
  }
  const rev = metaLines[0].slice(4);
  if (!FULL_HEX_RE.test(rev)) {
    return null;
  }
  if (
    subject.length === 0 ||
    subject.includes("\n") ||
    subject.includes("\r") ||
    subject === COMMIT_END_MARKER
  ) {
    return null;
  }

  return {
    kind: "commit",
    repo,
    rev,
    subject,
  };
}

function parseDiffShare(rawText: string): ParsedDevShareMessage | null {
  const endSuffix = `\n${DIFF_END_MARKER}`;
  if (!rawText.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = rawText.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const headerLine = rawText.slice(DIFF_HEADER_PREFIX.length, firstNl);
  if (headerLine.trim().length === 0 || headerLine.includes("\r")) {
    return null;
  }

  const afterHeader = rawText.slice(firstNl + 1, rawText.length - endSuffix.length);
  const sepToken = "\n---\n";
  const sepIdx = afterHeader.indexOf(sepToken);
  if (sepIdx < 0) {
    return null;
  }
  const metaText = afterHeader.slice(0, sepIdx);
  const body = afterHeader.slice(sepIdx + sepToken.length);
  if (!isValidDiffBody(body)) {
    return null;
  }

  let source: DiffSource | undefined;
  let oldPath: string | undefined;
  let newPath: string | undefined;
  let repo: string | undefined;
  let baseRev: string | undefined;
  let headRev: string | undefined;
  let hunkSpec: string | undefined;

  for (const line of metaText.split("\n")) {
    if (line.includes("\r")) {
      return null;
    }
    if (line.startsWith("source=")) {
      if (source !== undefined) return null;
      const mapped = TAG_TO_DIFF_SOURCE[line.slice(7)];
      if (!mapped) return null;
      source = mapped;
    } else if (line.startsWith("oldPath=")) {
      if (oldPath !== undefined) return null;
      oldPath = line.slice(8);
    } else if (line.startsWith("newPath=")) {
      if (newPath !== undefined) return null;
      newPath = line.slice(8);
    } else if (line.startsWith("repo=")) {
      if (repo !== undefined) return null;
      repo = line.slice(5);
    } else if (line.startsWith("baseRev=")) {
      if (baseRev !== undefined) return null;
      baseRev = line.slice(8);
    } else if (line.startsWith("headRev=")) {
      if (headRev !== undefined) return null;
      headRev = line.slice(8);
    } else if (line.startsWith("hunk=")) {
      if (hunkSpec !== undefined) return null;
      hunkSpec = line.slice(5);
    } else {
      return null;
    }
  }

  if (!source || !oldPath || !newPath || !hunkSpec) {
    return null;
  }
  if (!validateRelativeRepoPath(oldPath) || !validateRelativeRepoPath(newPath)) {
    return null;
  }
  if (repo !== undefined && (repo.trim().length === 0 || hasHeaderHazard(repo))) {
    return null;
  }
  if (source === "commits") {
    if (!baseRev || !FULL_HEX_RE.test(baseRev) || !headRev || !FULL_HEX_RE.test(headRev)) {
      return null;
    }
  } else {
    if (baseRev !== undefined && !FULL_HEX_RE.test(baseRev)) return null;
    if (headRev !== undefined && !FULL_HEX_RE.test(headRev)) return null;
  }

  const hunkMatch = HUNK_SPEC_RE.exec(hunkSpec);
  if (!hunkMatch) {
    return null;
  }
  const oldStart = Number(hunkMatch[1]);
  const oldLines = hunkMatch[2] !== undefined ? Number(hunkMatch[2]) : 1;
  const newStart = Number(hunkMatch[3]);
  const newLines = hunkMatch[4] !== undefined ? Number(hunkMatch[4]) : 1;
  if (
    !isNonNegativeSafeInt(oldStart) ||
    !isNonNegativeSafeInt(oldLines) ||
    !isNonNegativeSafeInt(newStart) ||
    !isNonNegativeSafeInt(newLines)
  ) {
    return null;
  }

  return {
    kind: "diff",
    source,
    ...(repo !== undefined ? { repo } : {}),
    oldPath,
    newPath,
    ...(baseRev !== undefined ? { baseRev } : {}),
    ...(headRev !== undefined ? { headRev } : {}),
    oldStart,
    oldLines,
    newStart,
    newLines,
    body,
  };
}

function parseLogShare(rawText: string): ParsedDevShareMessage | null {
  const startPrefix = `${LOG_HEADER_MARKER}\n`;
  const endSuffix = `\n${LOG_END_MARKER}`;
  if (!rawText.startsWith(startPrefix) || !rawText.endsWith(endSuffix)) {
    return null;
  }
  if (rawText.length < startPrefix.length + endSuffix.length) {
    return null;
  }
  const body = rawText.slice(startPrefix.length, rawText.length - endSuffix.length);
  if (hasStandaloneLine(body, LOG_END_MARKER)) {
    return null;
  }
  return {
    kind: "log",
    body,
  };
}

function sanitizeTrustedCiUrl(
  rawUrl: string,
  allowedHosts: Set<string>,
): string | undefined {
  if (!rawUrl || CONTROL_CHAR_RE.test(rawUrl)) {
    return undefined;
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return undefined;
  }
  if (parsed.protocol !== "https:") {
    return undefined;
  }
  if (parsed.username !== "" || parsed.password !== "") {
    return undefined;
  }
  const host = parsed.hostname.toLowerCase().replace(/\.+$/, "");
  if (!host || !allowedHosts.has(host)) {
    return undefined;
  }
  if (hasUnsafePathSegments(parsed.pathname)) {
    return undefined;
  }
  return parsed.toString();
}

function parseCiShare(
  rawText: string,
  trustedDomains: readonly string[],
): ParsedDevShareMessage | null {
  const endSuffix = `\n${CI_END_MARKER}`;
  if (!rawText.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = rawText.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const headerLine = rawText.slice(CI_HEADER_PREFIX.length, firstNl);
  if (headerLine.includes("\r")) {
    return null;
  }
  const parts = headerLine.split(HEADER_SEP);
  if (parts.length !== 4) {
    return null;
  }
  const [rawSource, project, pipeline, rawStatus] = parts;
  if (
    !VALID_CI_SOURCES.has(rawSource as CiSource) ||
    !VALID_CI_STATUSES.has(rawStatus as CiStatus)
  ) {
    return null;
  }
  if (
    project.trim().length === 0 ||
    pipeline.trim().length === 0 ||
    hasHeaderHazard(project) ||
    hasHeaderHazard(pipeline)
  ) {
    return null;
  }

  const afterHeader = rawText.slice(firstNl + 1, rawText.length - endSuffix.length);
  const sepToken = "\n---\n";
  let metaText: string;
  let body: string;

  const sepIdx = afterHeader.indexOf(sepToken);
  if (sepIdx >= 0) {
    metaText = afterHeader.slice(0, sepIdx);
    body = afterHeader.slice(sepIdx + sepToken.length);
  } else if (afterHeader.endsWith("\n---")) {
    metaText = afterHeader.slice(0, -4);
    body = "";
  } else {
    return null;
  }

  if (body.length > 0 && hasStandaloneLine(body, CI_END_MARKER)) {
    return null;
  }

  let runId: string | undefined;
  let version: number | undefined;
  let branch: string | undefined;
  let rev: string | undefined;
  let duration: string | undefined;
  let rawUrl: string | undefined;

  for (const line of metaText.split("\n")) {
    if (line.includes("\r")) {
      return null;
    }
    if (line.startsWith("run=")) {
      if (runId !== undefined) return null;
      runId = line.slice(4);
      if (runId.trim().length === 0) return null;
    } else if (line.startsWith("version=")) {
      if (version !== undefined) return null;
      const spec = line.slice(8);
      if (!POSITIVE_INT_RE.test(spec)) return null;
      const num = Number(spec);
      if (!Number.isSafeInteger(num) || num < 1) return null;
      version = num;
    } else if (line.startsWith("branch=")) {
      if (branch !== undefined) return null;
      branch = line.slice(7);
      if (branch.trim().length === 0) return null;
    } else if (line.startsWith("rev=")) {
      if (rev !== undefined) return null;
      rev = line.slice(4);
      if (!FULL_HEX_RE.test(rev)) return null;
    } else if (line.startsWith("duration=")) {
      if (duration !== undefined) return null;
      duration = line.slice(9);
      if (duration.trim().length === 0) return null;
    } else if (line.startsWith("url=")) {
      if (rawUrl !== undefined) return null;
      rawUrl = line.slice(4);
    } else {
      return null;
    }
  }

  if (runId === undefined) {
    return null;
  }

  const allowedHosts = normalizeTrustedDomains(trustedDomains);
  const safeUrl =
    rawUrl !== undefined ? sanitizeTrustedCiUrl(rawUrl, allowedHosts) : undefined;

  return {
    kind: "ci",
    source: rawSource as CiSource,
    project,
    pipeline,
    status: rawStatus as CiStatus,
    runId,
    ...(version !== undefined ? { version } : {}),
    ...(branch !== undefined ? { branch } : {}),
    ...(rev !== undefined ? { rev } : {}),
    ...(duration !== undefined ? { duration } : {}),
    ...(safeUrl !== undefined ? { url: safeUrl } : {}),
    body,
  };
}

function splitPairLine(raw: string): [string, string] | null {
  const idx = raw.indexOf("|");
  if (idx <= 0 || idx >= raw.length - 1) {
    return null;
  }
  const left = raw.slice(0, idx).trim();
  const right = raw.slice(idx + 1).trim();
  if (!left || !right) {
    return null;
  }
  return [left, right];
}

function parseInlineSafeTokens(input: string): SafeCardSegment[] {
  const segments: SafeCardSegment[] = [];
  const tokenRe = /`([^`\n]+)`|\*\*([^*\n]+)\*\*/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;

  while ((match = tokenRe.exec(input)) !== null) {
    if (match.index > lastIndex) {
      segments.push({ kind: "text", text: input.slice(lastIndex, match.index) });
    }
    if (match[1] !== undefined) {
      segments.push({ kind: "code", text: match[1] });
    } else if (match[2] !== undefined) {
      segments.push({ kind: "bold", text: match[2] });
    }
    lastIndex = match.index + match[0].length;
  }

  if (lastIndex < input.length) {
    segments.push({ kind: "text", text: input.slice(lastIndex) });
  }
  return segments;
}

/**
 * 将富文本卡片正文解析为安全结构化行与行内片段（支持无序列表、加粗与行内代码），零 HTML 解释。
 */
export function parseSafeCardLines(body: string): SafeCardLine[] {
  if (typeof body !== "string" || body.length === 0) {
    return [];
  }
  return body.split("\n").map((line): SafeCardLine => {
    if (line.trim().length === 0) {
      return { kind: "spacer" };
    }
    if (line.startsWith("- ")) {
      return {
        kind: "bullet",
        segments: parseInlineSafeTokens(line.slice(2)),
      };
    }
    return {
      kind: "text",
      segments: parseInlineSafeTokens(line),
    };
  });
}

const VALID_AGENT_STEP_KINDS = new Set<AgentStepKind>([
  "think",
  "read",
  "search",
  "exec",
  "edit",
  "done",
  "error",
]);

const MAX_CARD_STEPS = 16;
const MAX_CARD_CHANGES = 16;
const NON_NEGATIVE_INT_RE = /^\d+$/;

function parseCardStepLine(raw: string): AgentStepItem | null {
  const pair = splitPairLine(raw);
  if (!pair) {
    return null;
  }
  const [kindRaw, label] = pair;
  if (!VALID_AGENT_STEP_KINDS.has(kindRaw as AgentStepKind)) {
    return null;
  }
  return { kind: kindRaw as AgentStepKind, label };
}

function parseCardChangeLine(raw: string): AgentFileChange | null {
  const lastPipe = raw.lastIndexOf("|");
  if (lastPipe <= 0 || lastPipe >= raw.length - 1) {
    return null;
  }
  const secondLastPipe = raw.lastIndexOf("|", lastPipe - 1);
  if (secondLastPipe <= 0 || secondLastPipe >= lastPipe - 1) {
    return null;
  }
  const path = raw.slice(0, secondLastPipe).trim();
  const addStr = raw.slice(secondLastPipe + 1, lastPipe).trim();
  const delStr = raw.slice(lastPipe + 1).trim();
  if (!path || !NON_NEGATIVE_INT_RE.test(addStr) || !NON_NEGATIVE_INT_RE.test(delStr)) {
    return null;
  }
  const additions = Number(addStr);
  const deletions = Number(delStr);
  if (!Number.isSafeInteger(additions) || !Number.isSafeInteger(deletions)) {
    return null;
  }
  return { path, additions, deletions };
}

function parseBotCardShare(
  rawText: string,
  trustedDomains: readonly string[],
): ParsedDevShareMessage | null {
  const endSuffix = `\n${CARD_END_MARKER}`;
  if (!rawText.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = rawText.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const headerLine = rawText.slice(CARD_HEADER_PREFIX.length, firstNl);
  if (headerLine.includes("\r")) {
    return null;
  }
  const parts = headerLine.split(HEADER_SEP);
  if (parts.length !== 2) {
    return null;
  }
  const [rawTemplate, rawTone] = parts;
  if (
    !VALID_CARD_TEMPLATES.has(rawTemplate as CardTemplate) ||
    !VALID_CARD_TONES.has(rawTone as CardTone)
  ) {
    return null;
  }

  const afterHeader = rawText.slice(firstNl + 1, rawText.length - endSuffix.length);
  const sepToken = "\n---\n";
  let metaText: string;
  let body: string;

  const sepIdx = afterHeader.indexOf(sepToken);
  if (sepIdx >= 0) {
    metaText = afterHeader.slice(0, sepIdx);
    body = afterHeader.slice(sepIdx + sepToken.length);
  } else if (afterHeader.endsWith("\n---")) {
    metaText = afterHeader.slice(0, -4);
    body = "";
  } else {
    return null;
  }

  if (body.length > 0 && hasStandaloneLine(body, CARD_END_MARKER)) {
    return null;
  }

  const allowedHosts = normalizeTrustedDomains(trustedDomains);
  let title: string | undefined;
  let subtitle: string | undefined;
  let badge: string | undefined;
  let taskId: string | undefined;
  let stage: string | undefined;
  let version: number | undefined;
  let status: AgentTaskStatus | undefined;
  const metrics: CardMetric[] = [];
  const fields: CardField[] = [];
  const actions: CardAction[] = [];
  const steps: AgentStepItem[] = [];
  const changes: AgentFileChange[] = [];

  for (const line of metaText.split("\n")) {
    if (line.includes("\r")) {
      return null;
    }
    if (line.startsWith("title=")) {
      if (title !== undefined) return null;
      title = line.slice(6).trim();
      if (!title) return null;
    } else if (line.startsWith("subtitle=")) {
      if (subtitle !== undefined) return null;
      subtitle = line.slice(9).trim();
      if (!subtitle) return null;
    } else if (line.startsWith("badge=")) {
      if (badge !== undefined) return null;
      badge = line.slice(6).trim();
      if (!badge) return null;
    } else if (line.startsWith("task=")) {
      if (taskId !== undefined) return null;
      taskId = line.slice(5).trim();
      if (!taskId) return null;
    } else if (line.startsWith("stage=")) {
      if (stage !== undefined) return null;
      stage = line.slice(6).trim();
      if (!stage) return null;
    } else if (line.startsWith("ver=")) {
      if (version !== undefined) return null;
      const rawVer = line.slice(4).trim();
      if (!POSITIVE_INT_RE.test(rawVer)) return null;
      const n = Number(rawVer);
      if (!Number.isSafeInteger(n)) return null;
      version = n;
    } else if (line.startsWith("status=")) {
      if (status !== undefined) return null;
      const rawStatus = line.slice(7).trim();
      if (!VALID_AGENT_TASK_STATUSES.has(rawStatus as AgentTaskStatus)) return null;
      status = rawStatus as AgentTaskStatus;
    } else if (line.startsWith("metric=")) {
      if (metrics.length >= MAX_CARD_METRICS) return null;
      const pair = splitPairLine(line.slice(7));
      if (!pair) return null;
      metrics.push({ label: pair[0], value: pair[1] });
    } else if (line.startsWith("field=")) {
      if (fields.length >= MAX_CARD_FIELDS) return null;
      const pair = splitPairLine(line.slice(6));
      if (!pair) return null;
      fields.push({ key: pair[0], value: pair[1] });
    } else if (line.startsWith("step=")) {
      if (steps.length >= MAX_CARD_STEPS) return null;
      const step = parseCardStepLine(line.slice(5));
      if (!step) return null;
      steps.push(step);
    } else if (line.startsWith("change=")) {
      if (changes.length >= MAX_CARD_CHANGES) return null;
      const change = parseCardChangeLine(line.slice(7));
      if (!change) return null;
      changes.push(change);
    } else if (line.startsWith("action=")) {
      if (actions.length >= MAX_CARD_ACTIONS) return null;
      const pair = splitPairLine(line.slice(7));
      if (!pair) return null;
      const safeCmd = parseSafeAgentCommand(pair[1]);
      if (safeCmd) {
        actions.push({ label: pair[0], url: pair[1], command: safeCmd });
      } else {
        const safeUrl = sanitizeTrustedCiUrl(pair[1], allowedHosts);
        if (safeUrl) {
          actions.push({ label: pair[0], url: safeUrl });
        }
      }
    } else {
      return null;
    }
  }

  if (!title) {
    return null;
  }

  return {
    kind: "card",
    template: rawTemplate as CardTemplate,
    tone: rawTone as CardTone,
    title,
    ...(subtitle !== undefined ? { subtitle } : {}),
    ...(badge !== undefined ? { badge } : {}),
    ...(taskId !== undefined ? { taskId } : {}),
    ...(stage !== undefined ? { stage } : {}),
    ...(version !== undefined ? { version } : {}),
    ...(status !== undefined ? { status } : {}),
    metrics,
    fields,
    actions,
    steps,
    changes,
    body,
  };
}

/**
 * 严格解析 CheeseIM 研发分享纯文本消息；格式非法或未知版本返回 null，供 UI 安全回退到纯文本。
 */
export function parseDevShareMessage(
  text: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_DEV_DOMAINS,
): ParsedDevShareMessage | null {
  if (typeof text !== "string" || text.length === 0) {
    return null;
  }
  if (text.startsWith(CODE_HEADER_PREFIX)) {
    return parseCodeShare(text);
  }
  if (text.startsWith(COMMIT_HEADER_PREFIX)) {
    return parseCommitShare(text);
  }
  if (text.startsWith(DIFF_HEADER_PREFIX)) {
    return parseDiffShare(text);
  }
  if (text.startsWith(`${LOG_HEADER_MARKER}\n`)) {
    return parseLogShare(text);
  }
  if (text.startsWith(CI_HEADER_PREFIX)) {
    return parseCiShare(text, trustedDomains);
  }
  if (text.startsWith(CARD_HEADER_PREFIX)) {
    return parseBotCardShare(text, trustedDomains);
  }
  return null;
}

function normalizeTrustedDomains(domains: readonly string[]): Set<string> {
  const normalized = new Set<string>();
  for (const raw of domains) {
    if (typeof raw !== "string") continue;
    const value = raw.trim().toLowerCase().replace(/\.+$/, "");
    if (!value || CONTROL_CHAR_RE.test(value) || value.includes("/")) continue;
    normalized.add(value);
  }
  return normalized;
}

function hasUnsafePathSegments(pathname: string): boolean {
  if (CONTROL_CHAR_RE.test(pathname) || pathname.includes("//") || pathname.includes("\\")) {
    return true;
  }
  const lower = pathname.toLowerCase();
  if (lower.includes("%2e") || lower.includes("%2f") || lower.includes("%5c")) {
    return true;
  }
  return pathname.split("/").some((seg) => seg === "." || seg === "..");
}

function stripTrailingPunctuation(raw: string): string {
  let out = raw;
  while (out.length > 0 && /[.,;:!?\]>)"']$/.test(out)) {
    out = out.slice(0, -1);
  }
  return out;
}

function parseTrustedDevLinkUrl(
  rawUrl: string,
  allowedHosts: Set<string>,
): ParsedDevLink | null {
  if (!rawUrl || CONTROL_CHAR_RE.test(rawUrl)) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:") {
    return null;
  }
  if (parsed.username !== "" || parsed.password !== "") {
    return null;
  }
  const host = parsed.hostname.toLowerCase().replace(/\.+$/, "");
  if (!host || !allowedHosts.has(host)) {
    return null;
  }
  if (hasUnsafePathSegments(parsed.pathname)) {
    return null;
  }
  const cleanPath = parsed.pathname.replace(/\/+$/, "");

  const gitlabMr = /^\/(.+)\/-\/merge_requests\/(\d+)$/.exec(cleanPath);
  if (gitlabMr) {
    const repoPath = gitlabMr[1];
    const num = gitlabMr[2];
    return {
      platform: "gitlab",
      kind: "mr",
      host,
      repoKey: `${host}/${repoPath}`,
      number: num,
      label: `MR !${num}`,
      url: `https://${host}/${repoPath}/-/merge_requests/${num}`,
    };
  }

  const gitlabIssue = /^\/(.+)\/-\/issues\/(\d+)$/.exec(cleanPath);
  if (gitlabIssue) {
    const repoPath = gitlabIssue[1];
    const num = gitlabIssue[2];
    return {
      platform: "gitlab",
      kind: "issue",
      host,
      repoKey: `${host}/${repoPath}`,
      number: num,
      label: `Issue #${num}`,
      url: `https://${host}/${repoPath}/-/issues/${num}`,
    };
  }

  const giteePr = /^\/([^/]+\/[^/]+)\/pulls\/(\d+)$/.exec(cleanPath);
  if (giteePr) {
    const repoPath = giteePr[1];
    const num = giteePr[2];
    return {
      platform: "gitee",
      kind: "pr",
      host,
      repoKey: `${host}/${repoPath}`,
      number: num,
      label: `PR !${num}`,
      url: `https://${host}/${repoPath}/pulls/${num}`,
    };
  }

  const githubPr = /^\/([^/]+\/[^/]+)\/pull\/(\d+)$/.exec(cleanPath);
  if (githubPr) {
    const repoPath = githubPr[1];
    const num = githubPr[2];
    return {
      platform: "github",
      kind: "pr",
      host,
      repoKey: `${host}/${repoPath}`,
      number: num,
      label: `PR #${num}`,
      url: `https://${host}/${repoPath}/pull/${num}`,
    };
  }

  const standardIssue = /^\/([^/]+\/[^/]+)\/issues\/([A-Za-z0-9]+)$/.exec(cleanPath);
  if (standardIssue) {
    const repoPath = standardIssue[1];
    const id = standardIssue[2];
    const isGitee = host === "gitee.com" || host.endsWith(".gitee.com");
    if (!isGitee && !/^\d+$/.test(id)) {
      return null;
    }
    const platform: DevLinkPlatform = isGitee
      ? "gitee"
      : host.includes("gitlab")
        ? "gitlab"
        : "github";
    return {
      platform,
      kind: "issue",
      host,
      repoKey: `${host}/${repoPath}`,
      number: id,
      label: `Issue #${id}`,
      url: `https://${host}/${repoPath}/issues/${id}`,
    };
  }

  return null;
}

/**
 * 扫描纯文本并提取去重后的受信任 HTTPS PR / MR / Issue 链接。
 * 拒绝非 HTTPS、userinfo（user:pass@）、控制字符、javascript:/command: 及非白名单域名。
 */
export function extractTrustedDevLinks(
  text: string,
  trustedDomains: readonly string[] = DEFAULT_TRUSTED_DEV_DOMAINS,
): ParsedDevLink[] {
  if (typeof text !== "string" || text.length === 0) {
    return [];
  }
  const allowedHosts = normalizeTrustedDomains(trustedDomains);
  if (allowedHosts.size === 0) {
    return [];
  }

  const results: ParsedDevLink[] = [];
  const seen = new Set<string>();
  const urlRe = /https?:\/\/[^\s<>"'`]+/gi;
  let match: RegExpExecArray | null;

  while ((match = urlRe.exec(text)) !== null) {
    const startIdx = match.index;
    if (startIdx > 0) {
      const prefix = text.slice(Math.max(0, startIdx - 24), startIdx);
      if (/(?:^|[\s("'`<\[])(?:javascript|command|file|data|vbscript):$/i.test(prefix)) {
        continue;
      }
      if (/[A-Za-z0-9+.-]:$/.test(prefix)) {
        continue;
      }
    }

    const candidate = stripTrailingPunctuation(match[0]);
    const parsed = parseTrustedDevLinkUrl(candidate, allowedHosts);
    if (!parsed || seen.has(parsed.url)) {
      continue;
    }
    seen.add(parsed.url);
    results.push(parsed);
  }

  return results;
}

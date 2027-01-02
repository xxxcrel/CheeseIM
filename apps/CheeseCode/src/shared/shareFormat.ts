/**
 * P0 plain-text wire format encoders and strict parser for CheeseIM code,
 * commit, and log shares (docs/VSCODE_EXTENSION.md §6.2, §6.3, §7.1).
 *
 * Pure ECMAScript/TypeScript + TextEncoder only.
 */

export const DEFAULT_MAX_MESSAGE_BYTES = 16384;

export const CODE_HEADER_PREFIX = "[CheeseIM Code v1] ";
export const CODE_END_MARKER = "[End CheeseIM Code]";
export const COMMIT_HEADER_PREFIX = "[CheeseIM Commit v1] ";
export const COMMIT_END_MARKER = "[End CheeseIM Commit]";
export const DIFF_HEADER_PREFIX = "[CheeseIM Diff v1] ";
export const DIFF_END_MARKER = "[End CheeseIM Diff]";
export const LOG_HEADER_MARKER = "[CheeseIM Log v1]";
export const LOG_END_MARKER = "[End CheeseIM Log]";

export type DiffSource = "working" | "staged" | "commits";

const DIFF_SOURCE_TAGS: Record<DiffSource, string> = {
  working: "工作树",
  staged: "暂存区",
  commits: "提交对比",
};

const TAG_TO_DIFF_SOURCE: Record<string, DiffSource> = {
  working: "working",
  staged: "staged",
  commits: "commits",
  工作树: "working",
  暂存区: "staged",
  提交对比: "commits",
};

const HEADER_SEP = " · ";
const EN_DASH = "\u2013"; // –
const TAG_COMMIT = "提交";
const TAG_SNAPSHOT = "工作区快照";
const TAG_SNIPPET = "仅片段";

const utf8Encoder = new TextEncoder();

/**
 * 1-based line and UTF-16 code unit column half-open range `[start, end)`.
 */
export interface TextRange {
  startLine: number;
  startCol: number;
  endLine: number;
  endCol: number;
}

export type CodeShareInput =
  | {
      variant: "commit";
      lang: string;
      repo: string;
      path: string;
      rev: string;
      range: TextRange;
      body: string;
    }
  | {
      variant: "snapshot";
      lang: string;
      repo: string;
      path: string;
      range: TextRange;
      body: string;
    }
  | {
      variant: "snippet";
      lang: string;
      body: string;
    };

export interface CommitShareInput {
  repo: string;
  rev: string;
  subject: string;
}

export interface DiffShareInput {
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

export interface LogShareInput {
  sanitizedBody: string;
}

export type EncodeResult =
  | {
      ok: true;
      text: string;
      byteLength: number;
      degradedToSnippet?: boolean;
    }
  | {
      ok: false;
      code: "AMBIGUOUS_END_MARKER" | "EXCEEDS_BYTE_LIMIT" | "INVALID_INPUT";
      message: string;
      byteLength?: number;
      maxBytes?: number;
    };

export type ParsedShareMessage =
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
    };

export function utf8ByteLength(text: string): number {
  return utf8Encoder.encode(text).byteLength;
}

export function normalizeToLf(text: string): string {
  return text.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
}

function isPositiveSafeInt(n: number): boolean {
  return typeof n === "number" && Number.isSafeInteger(n) && n >= 1;
}

export function isValidTextRange(range: TextRange): boolean {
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

export function computeDisplayLineRange(range: TextRange): {
  startLine: number;
  endLine: number;
} {
  const endLine =
    range.endCol === 1 && range.endLine > range.startLine
      ? range.endLine - 1
      : range.endLine;
  return { startLine: range.startLine, endLine };
}

export function formatDisplayLines(range: TextRange): string {
  const { startLine, endLine } = computeDisplayLineRange(range);
  if (startLine === endLine) {
    return `L${startLine}`;
  }
  return `L${startLine}${EN_DASH}${endLine}`;
}

export function validateRelativeRepoPath(p: string): boolean {
  if (typeof p !== "string" || p.length === 0) {
    return false;
  }
  // Reject control chars, backslashes, leading/trailing slash, Windows drive letters.
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x1f\x7f]/.test(p)) {
    return false;
  }
  if (p.includes("\\") || p.startsWith("/") || p.endsWith("/")) {
    return false;
  }
  if (/^[A-Za-z]:/.test(p)) {
    return false;
  }
  const segments = p.split("/");
  for (const seg of segments) {
    if (seg === "" || seg === "." || seg === "..") {
      return false;
    }
  }
  return true;
}

export function isValidFullCommitHex(rev: string): boolean {
  if (typeof rev !== "string") {
    return false;
  }
  return /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i.test(rev);
}

function hasHeaderHazard(value: string): boolean {
  return value.includes("\n") || value.includes("\r") || value.includes(HEADER_SEP);
}

function hasStandaloneLine(body: string, marker: string): boolean {
  return body.split("\n").some((line) => line === marker);
}

function sanitizeLang(lang: string): string {
  if (typeof lang !== "string" || lang.trim().length === 0 || hasHeaderHazard(lang)) {
    return "text";
  }
  return lang;
}

function formatRangeSpec(range: TextRange): string {
  return `${range.startLine}:${range.startCol}-${range.endLine}:${range.endCol}`;
}

function finalizeEncoded(
  text: string,
  maxBytes: number,
  degradedToSnippet?: boolean,
): EncodeResult {
  if (!Number.isSafeInteger(maxBytes) || maxBytes <= 0) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "maxBytes must be a positive safe integer",
    };
  }
  const byteLength = utf8ByteLength(text);
  if (byteLength > maxBytes) {
    return {
      ok: false,
      code: "EXCEEDS_BYTE_LIMIT",
      message: `消息长度为 ${byteLength} 字节，超过上限 ${maxBytes} 字节`,
      byteLength,
      maxBytes,
    };
  }
  if (degradedToSnippet) {
    return { ok: true, text, byteLength, degradedToSnippet: true };
  }
  return { ok: true, text, byteLength };
}

export function encodeCodeShare(
  input: CodeShareInput,
  maxBytes: number = DEFAULT_MAX_MESSAGE_BYTES,
): EncodeResult {
  const normalizedBody = normalizeToLf(input.body);
  if (hasStandaloneLine(normalizedBody, CODE_END_MARKER)) {
    return {
      ok: false,
      code: "AMBIGUOUS_END_MARKER",
      message: `代码正文包含独立结束标记行 "${CODE_END_MARKER}"，存在歧义`,
    };
  }

  if (input.variant === "snippet") {
    const langHazard =
      typeof input.lang !== "string" ||
      input.lang.trim().length === 0 ||
      hasHeaderHazard(input.lang);
    const lang = sanitizeLang(input.lang);
    const text =
      `${CODE_HEADER_PREFIX}${lang}${HEADER_SEP}${TAG_SNIPPET}\n` +
      `---\n` +
      `${normalizedBody}\n` +
      `${CODE_END_MARKER}`;
    return finalizeEncoded(text, maxBytes, langHazard ? true : undefined);
  }

  // Check for header hazards first -> degrade to snippet per §7.1.
  if (
    hasHeaderHazard(input.lang) ||
    hasHeaderHazard(input.repo) ||
    hasHeaderHazard(input.path)
  ) {
    const lang = sanitizeLang(input.lang);
    const text =
      `${CODE_HEADER_PREFIX}${lang}${HEADER_SEP}${TAG_SNIPPET}\n` +
      `---\n` +
      `${normalizedBody}\n` +
      `${CODE_END_MARKER}`;
    return finalizeEncoded(text, maxBytes, true);
  }

  if (input.repo.trim().length === 0) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "仓库标识不能为空",
    };
  }
  if (!validateRelativeRepoPath(input.path)) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "仓库相对路径不合法",
    };
  }
  if (!isValidTextRange(input.range)) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "代码选区范围不合法",
    };
  }
  if (input.variant === "commit" && !isValidFullCommitHex(input.rev)) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "提交 ID 必须为完整的 40 位或 64 位十六进制哈希",
    };
  }

  const lang = sanitizeLang(input.lang);
  const lines = formatDisplayLines(input.range);
  const tag = input.variant === "commit" ? TAG_COMMIT : TAG_SNAPSHOT;
  const revValue = input.variant === "commit" ? input.rev : "-";

  const text =
    `${CODE_HEADER_PREFIX}${lang}${HEADER_SEP}${input.repo}${HEADER_SEP}${input.path}${HEADER_SEP}${lines}${HEADER_SEP}${tag}\n` +
    `rev=${revValue}\n` +
    `range=${formatRangeSpec(input.range)}\n` +
    `---\n` +
    `${normalizedBody}\n` +
    `${CODE_END_MARKER}`;

  return finalizeEncoded(text, maxBytes);
}

export function encodeCommitShare(
  input: CommitShareInput,
  maxBytes: number = DEFAULT_MAX_MESSAGE_BYTES,
): EncodeResult {
  if (
    typeof input.repo !== "string" ||
    input.repo.trim().length === 0 ||
    input.repo.includes("\n") ||
    input.repo.includes("\r")
  ) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "仓库标识不合法",
    };
  }
  if (!isValidFullCommitHex(input.rev)) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "提交 ID 必须为完整的 40 位或 64 位十六进制哈希",
    };
  }
  if (
    typeof input.subject !== "string" ||
    input.subject.length === 0 ||
    input.subject.includes("\n") ||
    input.subject.includes("\r")
  ) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "提交标题必须为非空单行文本",
    };
  }
  if (input.subject === COMMIT_END_MARKER) {
    return {
      ok: false,
      code: "AMBIGUOUS_END_MARKER",
      message: `提交标题与结束标记 "${COMMIT_END_MARKER}" 冲突`,
    };
  }

  const text =
    `${COMMIT_HEADER_PREFIX}${input.repo}\n` +
    `rev=${input.rev}\n` +
    `---\n` +
    `${input.subject}\n` +
    `${COMMIT_END_MARKER}`;

  return finalizeEncoded(text, maxBytes);
}

function isNonNegativeSafeInt(n: number): boolean {
  return typeof n === "number" && Number.isSafeInteger(n) && n >= 0;
}

export function formatDiffHunkHeader(
  oldStart: number,
  oldLines: number,
  newStart: number,
  newLines: number,
): string {
  return `@@ -${oldStart},${oldLines} +${newStart},${newLines} @@`;
}

function isValidDiffBody(body: string): boolean {
  if (typeof body !== "string" || body.length === 0) {
    return false;
  }
  const lines = body.split("\n");
  for (const line of lines) {
    if (line === DIFF_END_MARKER) {
      return false;
    }
    if (line.length === 0) {
      // Allow trailing/blank context line only as empty line? Unified diff context lines start with ' ', '+', '-'.
      return false;
    }
    const prefix = line.charCodeAt(0);
    // '+' (43), '-' (45), ' ' (32)
    if (prefix !== 43 && prefix !== 45 && prefix !== 32) {
      return false;
    }
  }
  return true;
}

/**
 * 编码单文件单 Hunk 的 Diff 分享纯文本消息，保留跨端可读性。
 */
export function encodeDiffShare(
  input: DiffShareInput,
  maxBytes: number = DEFAULT_MAX_MESSAGE_BYTES,
): EncodeResult {
  if (!(input.source in DIFF_SOURCE_TAGS)) {
    return { ok: false, code: "INVALID_INPUT", message: "Diff 来源不合法" };
  }
  if (!validateRelativeRepoPath(input.oldPath) || !validateRelativeRepoPath(input.newPath)) {
    return { ok: false, code: "INVALID_INPUT", message: "Diff 文件路径不合法" };
  }
  if (input.repo !== undefined) {
    if (
      typeof input.repo !== "string" ||
      input.repo.trim().length === 0 ||
      hasHeaderHazard(input.repo)
    ) {
      return { ok: false, code: "INVALID_INPUT", message: "仓库标识不合法" };
    }
  }
  if (hasHeaderHazard(input.oldPath) || hasHeaderHazard(input.newPath)) {
    return { ok: false, code: "INVALID_INPUT", message: "Diff 文件路径包含非法分隔符" };
  }
  if (input.source === "commits") {
    if (!input.baseRev || !isValidFullCommitHex(input.baseRev)) {
      return { ok: false, code: "INVALID_INPUT", message: "对比提交缺少有效的 baseRev 哈希" };
    }
    if (!input.headRev || !isValidFullCommitHex(input.headRev)) {
      return { ok: false, code: "INVALID_INPUT", message: "对比提交缺少有效的 headRev 哈希" };
    }
  } else {
    if (input.baseRev !== undefined && !isValidFullCommitHex(input.baseRev)) {
      return { ok: false, code: "INVALID_INPUT", message: "baseRev 必须为完整的十六进制哈希" };
    }
    if (input.headRev !== undefined && !isValidFullCommitHex(input.headRev)) {
      return { ok: false, code: "INVALID_INPUT", message: "headRev 必须为完整的十六进制哈希" };
    }
  }
  if (
    !isNonNegativeSafeInt(input.oldStart) ||
    !isNonNegativeSafeInt(input.oldLines) ||
    !isNonNegativeSafeInt(input.newStart) ||
    !isNonNegativeSafeInt(input.newLines)
  ) {
    return { ok: false, code: "INVALID_INPUT", message: "Diff hunk 行号范围不合法" };
  }

  const normalizedBody = normalizeToLf(input.body);
  if (hasStandaloneLine(normalizedBody, DIFF_END_MARKER)) {
    return {
      ok: false,
      code: "AMBIGUOUS_END_MARKER",
      message: `Diff 正文包含独立结束标记行 "${DIFF_END_MARKER}"，存在歧义`,
    };
  }
  if (!isValidDiffBody(normalizedBody)) {
    return {
      ok: false,
      code: "INVALID_INPUT",
      message: "Diff hunk 正文必须为非空统一 diff 行（+ / - / 空格前缀）",
    };
  }

  const pathLabel =
    input.oldPath === input.newPath
      ? input.newPath
      : `${input.oldPath} -> ${input.newPath}`;
  const headerParts = [DIFF_SOURCE_TAGS[input.source]];
  if (input.repo) {
    headerParts.push(input.repo);
  }
  headerParts.push(pathLabel);

  const metaLines: string[] = [
    `source=${input.source}`,
    `oldPath=${input.oldPath}`,
    `newPath=${input.newPath}`,
  ];
  if (input.repo) {
    metaLines.push(`repo=${input.repo}`);
  }
  if (input.baseRev) {
    metaLines.push(`baseRev=${input.baseRev}`);
  }
  if (input.headRev) {
    metaLines.push(`headRev=${input.headRev}`);
  }
  metaLines.push(
    `hunk=${formatDiffHunkHeader(
      input.oldStart,
      input.oldLines,
      input.newStart,
      input.newLines,
    )}`,
  );

  const text =
    `${DIFF_HEADER_PREFIX}${headerParts.join(HEADER_SEP)}\n` +
    `${metaLines.join("\n")}\n` +
    `---\n` +
    `${normalizedBody}\n` +
    `${DIFF_END_MARKER}`;

  return finalizeEncoded(text, maxBytes);
}

export function encodeLogShare(
  input: LogShareInput,
  maxBytes: number = DEFAULT_MAX_MESSAGE_BYTES,
): EncodeResult {
  const normalizedBody = normalizeToLf(input.sanitizedBody);
  if (hasStandaloneLine(normalizedBody, LOG_END_MARKER)) {
    return {
      ok: false,
      code: "AMBIGUOUS_END_MARKER",
      message: `日志正文包含独立结束标记行 "${LOG_END_MARKER}"，存在歧义`,
    };
  }

  const text =
    `${LOG_HEADER_MARKER}\n` +
    `${normalizedBody}\n` +
    `${LOG_END_MARKER}`;

  return finalizeEncoded(text, maxBytes);
}

function parseRangeSpec(spec: string): TextRange | null {
  const match = /^(\d+):(\d+)-(\d+):(\d+)$/.exec(spec);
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

function parseCodeShare(rawText: string): ParsedShareMessage | null {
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
    if (lang.length === 0 || lang.trim().length === 0) {
      return null;
    }
    if (!afterHeader.startsWith("---\n")) {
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
    if (!validateRelativeRepoPath(path)) {
      return null;
    }

    // Locate the first standalone `---` line before body.
    const sepToken = "\n---\n";
    let metaText: string;
    let body: string;

    if (afterHeader.startsWith("---\n")) {
      // No metadata lines -> invalid for commit/snapshot variant.
      return null;
    }
    const sepIdx = afterHeader.indexOf(sepToken);
    if (sepIdx < 0) {
      return null;
    }
    metaText = afterHeader.slice(0, sepIdx);
    body = afterHeader.slice(sepIdx + sepToken.length);

    if (hasStandaloneLine(body, CODE_END_MARKER)) {
      return null;
    }

    const metaLines = metaText.split("\n");
    let rev: string | undefined;
    let rangeSpec: string | undefined;

    for (const line of metaLines) {
      if (line.includes("\r")) {
        return null;
      }
      if (line.startsWith("rev=")) {
        if (rev !== undefined) return null; // duplicate rev
        rev = line.slice(4);
      } else if (line.startsWith("range=")) {
        if (rangeSpec !== undefined) return null; // duplicate range
        rangeSpec = line.slice(6);
      } else {
        return null; // unknown metadata field
      }
    }

    if (rev === undefined || rangeSpec === undefined) {
      return null;
    }

    const range = parseRangeSpec(rangeSpec);
    if (!range) {
      return null;
    }
    if (displayLines !== formatDisplayLines(range)) {
      return null; // conflicting display line range
    }

    if (tag === TAG_COMMIT) {
      if (!isValidFullCommitHex(rev)) {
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
    } else {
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
  }

  return null;
}

function parseCommitShare(rawText: string): ParsedShareMessage | null {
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

  // Exactly one metadata line: rev=<full hex>
  const metaLines = metaText.split("\n");
  if (metaLines.length !== 1 || !metaLines[0].startsWith("rev=")) {
    return null;
  }
  const rev = metaLines[0].slice(4);
  if (!isValidFullCommitHex(rev)) {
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

function parseLogShare(rawText: string): ParsedShareMessage | null {
  const startPrefix = `${LOG_HEADER_MARKER}\n`;
  const endSuffix = `\n${LOG_END_MARKER}`;
  if (!rawText.startsWith(startPrefix) || !rawText.endsWith(endSuffix)) {
    return null;
  }
  if (rawText.length < startPrefix.length + endSuffix.length) {
    return null;
  }
  const body = rawText.slice(
    startPrefix.length,
    rawText.length - endSuffix.length,
  );
  if (hasStandaloneLine(body, LOG_END_MARKER)) {
    return null;
  }
  return {
    kind: "log",
    body,
  };
}

function parseDiffShare(rawText: string): ParsedShareMessage | null {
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
    if (line.includes("\r")) return null;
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
    if (!baseRev || !isValidFullCommitHex(baseRev) || !headRev || !isValidFullCommitHex(headRev)) {
      return null;
    }
  } else {
    if (baseRev !== undefined && !isValidFullCommitHex(baseRev)) return null;
    if (headRev !== undefined && !isValidFullCommitHex(headRev)) return null;
  }

  const hunkMatch = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/.exec(hunkSpec);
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

export function parseShareMessage(rawText: string): ParsedShareMessage | null {
  if (typeof rawText !== "string") {
    return null;
  }
  if (rawText.startsWith(CODE_HEADER_PREFIX)) {
    return parseCodeShare(rawText);
  }
  if (rawText.startsWith(COMMIT_HEADER_PREFIX)) {
    return parseCommitShare(rawText);
  }
  if (rawText.startsWith(DIFF_HEADER_PREFIX)) {
    return parseDiffShare(rawText);
  }
  if (rawText.startsWith(`${LOG_HEADER_MARKER}\n`)) {
    return parseLogShare(rawText);
  }
  return null;
}

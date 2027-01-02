/**
 * `[CheeseIM CI v1]` 纯文本协议解析、可信发送者校验与流水线状态聚合。
 * 纯 ECMAScript/TypeScript 实现，无宿主/网络/SDK 依赖。
 */

export const CI_HEADER_PREFIX = "[CheeseIM CI v1] ";
export const CI_END_MARKER = "[End CheeseIM CI]";

const HEADER_SEP = " · ";
const CONTROL_CHAR_RE = /[\u0000-\u001f\u007f]/;
const FULL_COMMIT_HEX_RE = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i;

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

const CI_SOURCES: ReadonlySet<string> = new Set<CiSource>([
  "github-actions",
  "gitlab-ci",
  "gitea-actions",
  "jenkins",
  "generic",
]);

const CI_STATUSES: ReadonlySet<string> = new Set<CiStatus>([
  "failed",
  "recovered",
  "succeeded",
  "running",
  "cancelled",
]);

export interface ParsedCiMessage {
  kind: "ci";
  source: CiSource;
  project: string;
  pipeline: string;
  status: CiStatus;
  run: string;
  version?: number;
  branch?: string;
  rev?: string;
  duration?: string;
  url?: string;
  body: string;
}

export interface CiAggregateInput {
  localId: string;
  senderId: string;
  seq: number;
  sendTime: number;
  text: string;
  revoked: boolean;
}

export interface CiPipelineSummary {
  key: string;
  project: string;
  pipeline: string;
  source: CiSource;
  currentStatus: CiStatus;
  version: number;
  run: string;
  branch?: string;
  rev?: string;
  duration?: string;
  url?: string;
  localId: string;
  sendTime: number;
  trusted: boolean;
}

function normalizeToLf(text: string): string {
  return text.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
}

function hasStandaloneLine(body: string, marker: string): boolean {
  return body.split("\n").some((line) => line === marker);
}

/**
 * 规范化可信 Bot 用户 ID 列表，去重并去除空白项。
 */
export function normalizeTrustedBotUserIds(
  ids?: readonly string[],
): string[] {
  if (!Array.isArray(ids) || ids.length === 0) {
    return [];
  }
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of ids) {
    if (typeof raw !== "string") continue;
    const trimmed = raw.trim();
    if (!trimmed || CONTROL_CHAR_RE.test(trimmed) || seen.has(trimmed)) {
      continue;
    }
    seen.add(trimmed);
    out.push(trimmed);
  }
  return out;
}

/**
 * 仅当配置了非空 `trustedBotUserIds` 且 `senderId` 命中白名单时返回 true。
 */
export function isTrustedCiSender(
  senderId: string,
  trustedBotUserIds?: readonly string[],
): boolean {
  const allowlist = normalizeTrustedBotUserIds(trustedBotUserIds);
  if (allowlist.length === 0 || typeof senderId !== "string") {
    return false;
  }
  return allowlist.includes(senderId.trim());
}

/**
 * 严格解析 `[CheeseIM CI v1]` 纯文本通知；任意字段缺失、重复、非法版本或尾行均返回 null。
 */
export function parseCiMessage(rawText: string): ParsedCiMessage | null {
  if (typeof rawText !== "string" || !rawText.startsWith(CI_HEADER_PREFIX)) {
    return null;
  }
  const text = normalizeToLf(rawText);
  const endSuffix = `\n${CI_END_MARKER}`;
  if (!text.endsWith(endSuffix)) {
    return null;
  }

  const firstNl = text.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const headerLine = text.slice(CI_HEADER_PREFIX.length, firstNl);
  const parts = headerLine.split(HEADER_SEP);
  if (parts.length !== 4) {
    return null;
  }
  const [source, project, pipeline, status] = parts;
  if (!CI_SOURCES.has(source) || !CI_STATUSES.has(status)) {
    return null;
  }
  if (
    !project.trim() ||
    !pipeline.trim() ||
    CONTROL_CHAR_RE.test(project) ||
    CONTROL_CHAR_RE.test(pipeline)
  ) {
    return null;
  }

  const afterHeader = text.slice(firstNl + 1, text.length - endSuffix.length);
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

  if (body && hasStandaloneLine(body, CI_END_MARKER)) {
    return null;
  }

  let run: string | undefined;
  let version: number | undefined;
  let branch: string | undefined;
  let rev: string | undefined;
  let duration: string | undefined;
  let url: string | undefined;

  for (const line of metaText.split("\n")) {
    if (!line || CONTROL_CHAR_RE.test(line)) {
      return null;
    }
    const eqIdx = line.indexOf("=");
    if (eqIdx <= 0) {
      return null;
    }
    const key = line.slice(0, eqIdx);
    const val = line.slice(eqIdx + 1);

    switch (key) {
      case "run":
        if (run !== undefined || !val.trim()) return null;
        run = val;
        break;
      case "version": {
        if (version !== undefined || !/^[1-9]\d*$/.test(val)) return null;
        const n = Number(val);
        if (!Number.isSafeInteger(n) || n < 1) return null;
        version = n;
        break;
      }
      case "branch":
        if (branch !== undefined || !val.trim()) return null;
        branch = val;
        break;
      case "rev":
        if (rev !== undefined || !FULL_COMMIT_HEX_RE.test(val)) return null;
        rev = val;
        break;
      case "duration":
        if (duration !== undefined || !val.trim()) return null;
        duration = val;
        break;
      case "url":
        if (url !== undefined || !val.trim()) return null;
        url = val;
        break;
      default:
        return null;
    }
  }

  if (!run) {
    return null;
  }

  return {
    kind: "ci",
    source: source as CiSource,
    project,
    pipeline,
    status: status as CiStatus,
    run,
    ...(version !== undefined ? { version } : {}),
    ...(branch !== undefined ? { branch } : {}),
    ...(rev !== undefined ? { rev } : {}),
    ...(duration !== undefined ? { duration } : {}),
    ...(url !== undefined ? { url } : {}),
    body,
  };
}

/**
 * 按 `(project, pipeline)` 聚合可信流水线当前状态。
 * - 配置 `trustedBotUserIds` 非空时忽略白名单外发送者。
 * - 仅使用含正整数 `version` 的消息更新当前状态，低版本迟到不回退。
 */
export function aggregateCiPipelines(
  messages: readonly CiAggregateInput[],
  trustedBotUserIds?: readonly string[],
): CiPipelineSummary[] {
  const allowlist = normalizeTrustedBotUserIds(trustedBotUserIds);
  const enforceTrust = allowlist.length > 0;
  const byKey = new Map<string, CiPipelineSummary & { lastSeq: number }>();

  for (const msg of messages) {
    if (msg.revoked) continue;
    const trusted = isTrustedCiSender(msg.senderId, allowlist);
    if (enforceTrust && !trusted) continue;

    const parsed = parseCiMessage(msg.text);
    if (!parsed || parsed.version === undefined) continue;

    const key = `${parsed.project}\u0000${parsed.pipeline}`;
    const prev = byKey.get(key);
    const shouldReplace =
      !prev ||
      parsed.version > prev.version ||
      (parsed.version === prev.version &&
        (msg.sendTime > prev.sendTime ||
          (msg.sendTime === prev.sendTime && msg.seq > prev.lastSeq)));

    if (!shouldReplace) continue;

    byKey.set(key, {
      key,
      project: parsed.project,
      pipeline: parsed.pipeline,
      source: parsed.source,
      currentStatus: parsed.status,
      version: parsed.version,
      run: parsed.run,
      ...(parsed.branch ? { branch: parsed.branch } : {}),
      ...(parsed.rev ? { rev: parsed.rev } : {}),
      ...(parsed.duration ? { duration: parsed.duration } : {}),
      ...(parsed.url ? { url: parsed.url } : {}),
      localId: msg.localId,
      sendTime: msg.sendTime,
      trusted,
      lastSeq: msg.seq,
    });
  }

  return Array.from(byKey.values())
    .sort((a, b) => b.sendTime - a.sendTime)
    .map(({ lastSeq: _lastSeq, ...summary }) => summary);
}

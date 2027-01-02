/**
 * `[CheeseIM Card v1]` 安全声明式 Bot 富文本卡片解析与安全行内 Markdown 分词器。
 * 零 raw HTML、零宿主/网络/SDK 依赖。
 */

export const CARD_HEADER_PREFIX = "[CheeseIM Card v1] ";
export const CARD_END_MARKER = "[End CheeseIM Card]";

const HEADER_SEP = " · ";
const CONTROL_CHAR_RE = /[\u0000-\u001f\u007f]/;

export type CardTemplate = "alert" | "release" | "digest" | "custom";
export type CardTone =
  | "amber"
  | "emerald"
  | "rose"
  | "sky"
  | "violet"
  | "slate";

const CARD_TEMPLATES: ReadonlySet<string> = new Set<CardTemplate>([
  "alert",
  "release",
  "digest",
  "custom",
]);

const CARD_TONES: ReadonlySet<string> = new Set<CardTone>([
  "amber",
  "emerald",
  "rose",
  "sky",
  "violet",
  "slate",
]);

export type AgentTaskStatus =
  | "running"
  | "waiting_approval"
  | "succeeded"
  | "failed"
  | "cancelled"
  | "timed_out";

const AGENT_TASK_STATUSES: ReadonlySet<string> = new Set<AgentTaskStatus>([
  "running",
  "waiting_approval",
  "succeeded",
  "failed",
  "cancelled",
  "timed_out",
]);

const SAFE_AGENT_CMD_RE = /^\/agent [a-zA-Z0-9 _./:-]{1,192}$/;

export function parseSafeAgentCommand(raw: string): string | null {
  if (!raw.startsWith("cmd:")) return null;
  const cmd = raw.slice(4).trim();
  if (!SAFE_AGENT_CMD_RE.test(cmd)) return null;
  return cmd;
}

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

export type AgentStepKind =
  | "think"
  | "read"
  | "search"
  | "exec"
  | "edit"
  | "done"
  | "error";

const AGENT_STEP_KINDS: ReadonlySet<string> = new Set<AgentStepKind>([
  "think",
  "read",
  "search",
  "exec",
  "edit",
  "done",
  "error",
]);

export interface AgentStepItem {
  kind: AgentStepKind;
  label: string;
}

export interface AgentFileChange {
  path: string;
  additions: number;
  deletions: number;
}

export interface ParsedBotCard {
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
  steps: AgentStepItem[];
  changes: AgentFileChange[];
  body: string;
}

export type InlineCardToken =
  | { type: "text"; text: string }
  | { type: "bold"; text: string }
  | { type: "code"; text: string };

export interface SafeCardLine {
  kind: "bullet" | "text" | "empty";
  tokens: InlineCardToken[];
}

function normalizeToLf(text: string): string {
  return text.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
}

function hasStandaloneLine(body: string, marker: string): boolean {
  return body.split("\n").some((line) => line === marker);
}

function splitPair(raw: string): [string, string] | null {
  const idx = raw.indexOf("|");
  if (idx <= 0) return null;
  const left = raw.slice(0, idx).trim();
  const right = raw.slice(idx + 1).trim();
  if (!left || !right) return null;
  return [left, right];
}

/**
 * 严格解析 `[CheeseIM Card v1]` 消息；格式非法、版本不符或超限时返回 null。
 */
export function parseBotCardMessage(rawText: string): ParsedBotCard | null {
  if (typeof rawText !== "string" || !rawText.startsWith(CARD_HEADER_PREFIX)) {
    return null;
  }
  const text = normalizeToLf(rawText);
  const endSuffix = `\n${CARD_END_MARKER}`;
  if (!text.endsWith(endSuffix)) {
    return null;
  }

  const firstNl = text.indexOf("\n");
  if (firstNl < 0) return null;

  const headerLine = text.slice(CI_LENGTH_OFFSET, firstNl);
  const parts = headerLine.split(HEADER_SEP);
  if (parts.length !== 2) return null;

  const [template, tone] = parts;
  if (!CARD_TEMPLATES.has(template) || !CARD_TONES.has(tone)) {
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

  if (body && hasStandaloneLine(body, CARD_END_MARKER)) {
    return null;
  }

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
    if (!line || CONTROL_CHAR_RE.test(line)) {
      return null;
    }
    const eqIdx = line.indexOf("=");
    if (eqIdx <= 0) return null;

    const key = line.slice(0, eqIdx);
    const val = line.slice(eqIdx + 1);

    switch (key) {
      case "title":
        if (title !== undefined || !val.trim()) return null;
        title = val.trim();
        break;
      case "subtitle":
        if (subtitle !== undefined || !val.trim()) return null;
        subtitle = val.trim();
        break;
      case "badge":
        if (badge !== undefined || !val.trim()) return null;
        badge = val.trim();
        break;
      case "task":
        if (taskId !== undefined || !val.trim()) return null;
        taskId = val.trim();
        break;
      case "stage":
        if (stage !== undefined || !val.trim()) return null;
        stage = val.trim();
        break;
      case "ver": {
        if (version !== undefined || !/^[1-9]\d*$/.test(val.trim())) return null;
        const n = Number(val.trim());
        if (!Number.isSafeInteger(n)) return null;
        version = n;
        break;
      }
      case "status": {
        const s = val.trim();
        if (status !== undefined || !AGENT_TASK_STATUSES.has(s)) return null;
        status = s as AgentTaskStatus;
        break;
      }
      case "metric": {
        if (metrics.length >= 4) return null;
        const pair = splitPair(val);
        if (!pair) return null;
        metrics.push({ label: pair[0], value: pair[1] });
        break;
      }
      case "field": {
        if (fields.length >= 8) return null;
        const pair = splitPair(val);
        if (!pair) return null;
        fields.push({ key: pair[0], value: pair[1] });
        break;
      }
      case "action": {
        if (actions.length >= 3) return null;
        const pair = splitPair(val);
        if (!pair) return null;
        const cmd = parseSafeAgentCommand(pair[1]);
        actions.push(
          cmd
            ? { label: pair[0], url: pair[1], command: cmd }
            : { label: pair[0], url: pair[1] },
        );
        break;
      }
      case "step": {
        if (steps.length >= 16) break;
        const pair = splitPair(val);
        if (!pair || !AGENT_STEP_KINDS.has(pair[0])) return null;
        steps.push({ kind: pair[0] as AgentStepKind, label: pair[1] });
        break;
      }
      case "change": {
        if (changes.length >= 16) break;
        const parts3 = val.split("|");
        if (parts3.length !== 3) return null;
        const changePath = parts3[0].trim();
        const addStr = parts3[1].trim();
        const delStr = parts3[2].trim();
        if (!changePath || !/^\d+$/.test(addStr) || !/^\d+$/.test(delStr)) return null;
        const additions = Number(addStr);
        const deletions = Number(delStr);
        if (!Number.isSafeInteger(additions) || !Number.isSafeInteger(deletions)) return null;
        changes.push({ path: changePath, additions, deletions });
        break;
      }
      default:
        return null;
    }
  }

  if (!title) {
    return null;
  }

  return {
    kind: "card",
    template: template as CardTemplate,
    tone: tone as CardTone,
    title,
    ...(subtitle ? { subtitle } : {}),
    ...(badge ? { badge } : {}),
    ...(taskId ? { taskId } : {}),
    ...(stage ? { stage } : {}),
    ...(version !== undefined ? { version } : {}),
    ...(status ? { status } : {}),
    metrics,
    fields,
    actions,
    steps,
    changes,
    body,
  };
}

const CI_LENGTH_OFFSET = CARD_HEADER_PREFIX.length;

function tokenizeInline(line: string): InlineCardToken[] {
  const tokens: InlineCardToken[] = [];
  const re = /(\*\*[^*\n]+\*\*|`[^`\n]+`)/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;

  while ((match = re.exec(line)) !== null) {
    if (match.index > lastIndex) {
      tokens.push({ type: "text", text: line.slice(lastIndex, match.index) });
    }
    const raw = match[0];
    if (raw.startsWith("**") && raw.endsWith("**")) {
      tokens.push({ type: "bold", text: raw.slice(2, -2) });
    } else if (raw.startsWith("`") && raw.endsWith("`")) {
      tokens.push({ type: "code", text: raw.slice(1, -1) });
    }
    lastIndex = match.index + raw.length;
  }

  if (lastIndex < line.length) {
    tokens.push({ type: "text", text: line.slice(lastIndex) });
  }
  return tokens;
}

/**
 * 将卡片正文拆分为安全行与行内令牌（仅支持无序列表、粗体、行内代码）。
 * 所有 HTML 标签均按普通文本保留，由 React 文本节点安全转义。
 */
export function parseSafeCardLines(body: string): SafeCardLine[] {
  if (!body) return [];
  return normalizeToLf(body)
    .split("\n")
    .map((rawLine) => {
      if (rawLine.trim().length === 0) {
        return { kind: "empty" as const, tokens: [] };
      }
      if (rawLine.startsWith("- ")) {
        return { kind: "bullet" as const, tokens: tokenizeInline(rawLine.slice(2)) };
      }
      return { kind: "text" as const, tokens: tokenizeInline(rawLine) };
    });
}

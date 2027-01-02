import { useEffect, useRef, useState, type FC, type ReactNode } from "react";

export interface FileLinkTarget {
  label: string;
  rawHref: string;
  path: string;
  line?: number;
  endLine?: number;
  ext: string;
}

export interface AgentMarkdownProps {
  content: string;
  onOpenFileLink?: (target: FileLinkTarget) => void;
  onOpenExternalLink?: (url: string) => void;
  onCopyText?: (text: string) => void;
  compact?: boolean;
  className?: string;
}

const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
const UNSAFE_SCHEME_RE = /^(?:javascript|data|vbscript|command):/i;
const CARD_HEADER_PREFIX = "[CheeseIM Card v1] ";
const CARD_END_MARKER = "[End CheeseIM Card]";
const POSITIVE_INT_RE = /^[1-9]\d*$/;
const TERMINAL_TASK_STATUSES = new Set([
  "succeeded",
  "failed",
  "cancelled",
  "timed_out",
]);

const EXT_META: Record<string, { badge: string; color: string }> = {
  ts: { badge: "TS", color: "#3178c6" },
  tsx: { badge: "TSX", color: "#3178c6" },
  js: { badge: "JS", color: "#d97706" },
  jsx: { badge: "JSX", color: "#d97706" },
  mjs: { badge: "JS", color: "#d97706" },
  cjs: { badge: "JS", color: "#d97706" },
  go: { badge: "GO", color: "#0ea5e9" },
  java: { badge: "JAVA", color: "#ea580c" },
  py: { badge: "PY", color: "#2563eb" },
  md: { badge: "MD", color: "#64748b" },
  mdx: { badge: "MD", color: "#64748b" },
  json: { badge: "JSON", color: "#ca8a04" },
  yml: { badge: "YML", color: "#7c3aed" },
  yaml: { badge: "YML", color: "#7c3aed" },
  sh: { badge: "SH", color: "#16a34a" },
  bash: { badge: "SH", color: "#16a34a" },
  zsh: { badge: "SH", color: "#16a34a" },
  css: { badge: "CSS", color: "#0284c7" },
  scss: { badge: "CSS", color: "#0284c7" },
  html: { badge: "HTML", color: "#e11d48" },
  sql: { badge: "SQL", color: "#0d9488" },
  dir: { badge: "DIR", color: "#d97706" },
  file: { badge: "FILE", color: "#64748b" },
};

function resolveFileBadge(path: string, rawHref: string): string {
  if (rawHref.endsWith("/") || path.endsWith("/")) {
    return "dir";
  }
  const base = path.split("/").pop() ?? path;
  const dotIdx = base.lastIndexOf(".");
  if (dotIdx <= 0 || dotIdx === base.length - 1) {
    return "file";
  }
  const ext = base.slice(dotIdx + 1).toLowerCase();
  if (ext === "yaml") return "yml";
  if (ext === "bash" || ext === "zsh") return "sh";
  if (ext === "mjs" || ext === "cjs") return "js";
  if (ext === "mdx") return "md";
  if (ext === "scss") return "css";
  return EXT_META[ext] ? ext : "file";
}

function getExtMeta(ext: string): { badge: string; color: string } {
  return EXT_META[ext] ?? EXT_META.file;
}

/**
 * 解析 Markdown 链接中的本地文件或仓库相对路径引用（支持 #L10、#L10-L20 与 :10 / :10-20 行号）。
 */
export function parseFileLinkTarget(
  label: string,
  rawHref: string,
): FileLinkTarget | null {
  if (typeof rawHref !== "string") {
    return null;
  }
  const trimmed = rawHref.trim();
  if (!trimmed || CONTROL_CHAR_RE.test(trimmed)) {
    return null;
  }
  if (
    /^https?:\/\//i.test(trimmed) ||
    /^mailto:/i.test(trimmed) ||
    UNSAFE_SCHEME_RE.test(trimmed)
  ) {
    return null;
  }

  let candidate = trimmed;
  if (/^file:\/\//i.test(candidate)) {
    try {
      const parsed = new URL(candidate);
      if (parsed.protocol !== "file:") {
        return null;
      }
      candidate = decodeURIComponent(parsed.pathname);
      if (parsed.hash) {
        candidate += parsed.hash;
      }
    } catch {
      return null;
    }
  } else {
    // 非 file:// 的其它带冒号 scheme（排除 Windows 盘符 C:\ 或 C:/）一律拒绝
    if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(candidate) && !/^[a-zA-Z]:[\\/]/.test(candidate)) {
      return null;
    }
  }

  let path = candidate;
  let line: number | undefined;
  let endLine: number | undefined;

  const hashMatch = /^([^#]+)#L(\d+)(?:-L?(\d+))?$/i.exec(path);
  if (hashMatch) {
    path = hashMatch[1];
    line = Number(hashMatch[2]);
    if (hashMatch[3] !== undefined) {
      endLine = Number(hashMatch[3]);
    }
  } else {
    const colonMatch = /^(.+?):(\d+)(?:-(\d+))?$/.exec(path);
    if (colonMatch) {
      path = colonMatch[1];
      line = Number(colonMatch[2]);
      if (colonMatch[3] !== undefined) {
        endLine = Number(colonMatch[3]);
      }
    }
  }

  path = path.trim();
  if (!path || CONTROL_CHAR_RE.test(path)) {
    return null;
  }

  if (line !== undefined && (!Number.isSafeInteger(line) || line < 1)) {
    line = undefined;
  }
  if (endLine !== undefined && (!Number.isSafeInteger(endLine) || endLine < 1)) {
    endLine = undefined;
  }
  if (line !== undefined && endLine !== undefined && endLine < line) {
    endLine = line;
  }

  const ext = resolveFileBadge(path, trimmed);
  return {
    label: label.trim() || path.split("/").pop() || path,
    rawHref: trimmed,
    path,
    ...(line !== undefined ? { line } : {}),
    ...(endLine !== undefined ? { endLine } : {}),
    ext,
  };
}

function parseSafeExternalHttpsUrl(rawUrl: string): string | null {
  const trimmed = rawUrl.trim();
  if (!trimmed || CONTROL_CHAR_RE.test(trimmed) || UNSAFE_SCHEME_RE.test(trimmed)) {
    return null;
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== "https:") {
      return null;
    }
    if (parsed.username !== "" || parsed.password !== "") {
      return null;
    }
    return parsed.toString();
  } catch {
    return null;
  }
}

interface CardTaskMeta {
  taskId: string;
  version: number;
  status: string;
}

function extractCardTaskMeta(text: string): CardTaskMeta | null {
  if (!text.startsWith(CARD_HEADER_PREFIX)) {
    return null;
  }
  const endSuffix = `\n${CARD_END_MARKER}`;
  if (!text.endsWith(endSuffix)) {
    return null;
  }
  const firstNl = text.indexOf("\n");
  if (firstNl < 0) {
    return null;
  }
  const afterHeader = text.slice(firstNl + 1, text.length - endSuffix.length);
  const sepIdx = afterHeader.indexOf("\n---\n");
  const metaText =
    sepIdx >= 0
      ? afterHeader.slice(0, sepIdx)
      : afterHeader.endsWith("\n---")
        ? afterHeader.slice(0, -4)
        : null;
  if (metaText === null) {
    return null;
  }

  let taskId: string | undefined;
  let version = 0;
  let status: string | undefined;
  for (const line of metaText.split("\n")) {
    if (line.startsWith("task=")) {
      const value = line.slice(5).trim();
      if (value) taskId = value;
    } else if (line.startsWith("ver=")) {
      const value = line.slice(4).trim();
      if (POSITIVE_INT_RE.test(value)) {
        const parsed = Number(value);
        if (Number.isSafeInteger(parsed)) {
          version = parsed;
        }
      }
    } else if (line.startsWith("status=")) {
      const value = line.slice(7).trim();
      if (value) status = value;
    }
  }
  if (!taskId || !status) {
    return null;
  }
  return { taskId, version, status };
}

/**
 * 扫描会话消息中同 taskId 的 [CheeseIM Card v1] 任务卡片：
 * - 出现终态（succeeded/failed/cancelled/timed_out）后，所有 running 消息均标记为 superseded；
 * - 仅存在多个 running 消息时，除最新一条（最大 ver；若 ver 相同则取后出现者）外均标记为 superseded。
 */
export function collectSupersededAgentTaskMsgIds(
  messages: ReadonlyArray<{ id: string; text?: string | null; revoked?: boolean }>,
): Set<string> {
  const entries: Array<{ id: string; meta: CardTaskMeta; order: number }> = [];
  const latestByTask = new Map<
    string,
    { maxRunningVer: number; latestRunningId: string; hasTerminal: boolean }
  >();

  let order = 0;
  for (const msg of messages) {
    if (msg.revoked || typeof msg.text !== "string") {
      continue;
    }
    const meta = extractCardTaskMeta(msg.text);
    if (!meta) {
      continue;
    }
    entries.push({ id: msg.id, meta, order });
    order += 1;
    const state = latestByTask.get(meta.taskId) ?? {
      maxRunningVer: -1,
      latestRunningId: "",
      hasTerminal: false,
    };
    if (TERMINAL_TASK_STATUSES.has(meta.status)) {
      state.hasTerminal = true;
    } else if (meta.status === "running" && meta.version >= state.maxRunningVer) {
      state.maxRunningVer = meta.version;
      state.latestRunningId = msg.id;
    }
    latestByTask.set(meta.taskId, state);
  }

  const superseded = new Set<string>();
  for (const entry of entries) {
    if (entry.meta.status !== "running") {
      continue;
    }
    const state = latestByTask.get(entry.meta.taskId);
    if (!state) {
      continue;
    }
    if (state.hasTerminal || entry.id !== state.latestRunningId) {
      superseded.add(entry.id);
    }
  }
  return superseded;
}

const CODE_KEYWORDS = new Set([
  "const",
  "let",
  "var",
  "function",
  "return",
  "if",
  "else",
  "for",
  "while",
  "switch",
  "case",
  "break",
  "continue",
  "import",
  "export",
  "from",
  "type",
  "interface",
  "class",
  "extends",
  "implements",
  "new",
  "async",
  "await",
  "try",
  "catch",
  "finally",
  "throw",
  "true",
  "false",
  "null",
  "undefined",
  "func",
  "package",
  "struct",
  "defer",
  "go",
  "def",
  "public",
  "private",
  "protected",
  "static",
  "final",
  "void",
  "boolean",
  "string",
  "number",
  "SELECT",
  "FROM",
  "WHERE",
  "INSERT",
  "UPDATE",
  "DELETE",
]);

function highlightCodeLine(line: string, lineKey: string): ReactNode[] {
  const tokenRe =
    /(\/\/.*$|#.*$)|("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`)|\b(\d+(?:\.\d+)?)\b|\b([A-Za-z_][A-Za-z0-9_]*)\b/g;
  const out: ReactNode[] = [];
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let idx = 0;

  while ((match = tokenRe.exec(line)) !== null) {
    if (match.index > lastIndex) {
      out.push(line.slice(lastIndex, match.index));
    }
    const token = match[0];
    if (match[1] !== undefined) {
      out.push(
        <span key={`${lineKey}-c-${idx}`} style={{ color: "var(--ink-tertiary, #6b7280)", fontStyle: "italic" }}>
          {token}
        </span>,
      );
    } else if (match[2] !== undefined) {
      out.push(
        <span key={`${lineKey}-s-${idx}`} style={{ color: "var(--status-ok, #15803d)" }}>
          {token}
        </span>,
      );
    } else if (match[3] !== undefined) {
      out.push(
        <span key={`${lineKey}-n-${idx}`} style={{ color: "var(--selection-ink, #b45309)" }}>
          {token}
        </span>,
      );
    } else if (match[4] !== undefined && CODE_KEYWORDS.has(match[4])) {
      out.push(
        <span key={`${lineKey}-k-${idx}`} style={{ color: "#8b5cf6", fontWeight: 500 }}>
          {token}
        </span>,
      );
    } else {
      out.push(token);
    }
    lastIndex = match.index + token.length;
    idx += 1;
  }

  if (lastIndex < line.length) {
    out.push(line.slice(lastIndex));
  }
  return out;
}

function CodeBlock({
  lang,
  code,
  onCopyText,
  compact,
}: {
  lang: string;
  code: string;
  onCopyText?: (text: string) => void;
  compact: boolean;
}) {
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        clearTimeout(timerRef.current);
      }
    };
  }, []);

  const handleCopy = () => {
    if (onCopyText) {
      onCopyText(code);
    } else if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
      void navigator.clipboard.writeText(code).catch(() => {});
    }
    setCopied(true);
    if (timerRef.current !== null) {
      clearTimeout(timerRef.current);
    }
    timerRef.current = setTimeout(() => {
      setCopied(false);
      timerRef.current = null;
    }, 1200);
  };

  const lines = code.split("\n");

  return (
    <div
      style={{
        margin: compact ? "6px 0" : "8px 0",
        borderRadius: 8,
        overflow: "hidden",
        background: "var(--bg-surface, rgba(148,163,184,0.08))",
        border: "1px solid var(--border-hairline, rgba(148,163,184,0.22))",
      }}
    >
      <div
        style={{
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          gap: 8,
          padding: compact ? "4px 8px" : "5px 10px",
          background: "var(--bg-elevated, rgba(148,163,184,0.1))",
          borderBottom: "1px solid var(--border-hairline, rgba(148,163,184,0.18))",
          fontSize: 11,
          color: "var(--ink-tertiary, #6b7280)",
        }}
      >
        <span style={{ fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace" }}>
          {lang || "text"}
        </span>
        <button
          type="button"
          onClick={handleCopy}
          aria-label={copied ? "已复制代码" : "复制代码"}
          style={{
            border: "1px solid var(--border-hairline, rgba(148,163,184,0.25))",
            background: copied ? "var(--status-ok-bg, rgba(16,185,129,0.14))" : "transparent",
            color: copied ? "var(--status-ok, #15803d)" : "var(--ink-secondary, #6b7280)",
            borderRadius: 5,
            padding: "1px 6px",
            fontSize: 10.5,
            cursor: "pointer",
            lineHeight: 1.5,
          }}
        >
          {copied ? "已复制" : "复制"}
        </button>
      </div>
      <pre
        style={{
          margin: 0,
          padding: compact ? "8px 10px" : "10px 12px",
          fontSize: compact ? 11.5 : 12,
          lineHeight: 1.55,
          fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
          overflowX: "auto",
          overflowY: "auto",
          maxHeight: 280,
          whiteSpace: "pre",
          color: "var(--ink-primary, inherit)",
        }}
      >
        {lines.map((line, i) => (
          <div key={i}>
            {highlightCodeLine(line, `l-${i}`)}
            {i < lines.length - 1 ? "\n" : ""}
          </div>
        ))}
      </pre>
    </div>
  );
}

interface InlineOptions {
  onOpenFileLink?: (target: FileLinkTarget) => void;
  onOpenExternalLink?: (url: string) => void;
  onCopyText?: (text: string) => void;
}

function renderInlineMarkdown(
  text: string,
  keyPrefix: string,
  opts: InlineOptions,
): ReactNode[] {
  const tokenRe =
    /`([^`\n]+)`|\[([^\]]+)\]\(([^)\s]+)\)|\*\*([^*]+)\*\*|~~([^~]+)~~|\*([^*\n]+)\*/g;
  const out: ReactNode[] = [];
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let idx = 0;

  while ((match = tokenRe.exec(text)) !== null) {
    if (match.index > lastIndex) {
      out.push(text.slice(lastIndex, match.index));
    }
    const key = `${keyPrefix}-${idx}`;
    idx += 1;

    if (match[1] !== undefined) {
      out.push(
        <code
          key={key}
          style={{
            fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
            fontSize: "0.88em",
            padding: "1px 5px",
            borderRadius: 5,
            background: "var(--selection-bg, rgba(245, 184, 0, 0.12))",
            color: "var(--selection-ink, #b45309)",
            border: "1px solid var(--selection-border, rgba(180, 83, 9, 0.24))",
            wordBreak: "break-word",
          }}
        >
          {match[1]}
        </code>,
      );
    } else if (match[2] !== undefined && match[3] !== undefined) {
      const label = match[2];
      const href = match[3];
      const safeExternal = parseSafeExternalHttpsUrl(href);
      if (safeExternal) {
        out.push(
          <a
            key={key}
            href={safeExternal}
            target="_blank"
            rel="noopener noreferrer"
            onClick={(e) => {
              if (opts.onOpenExternalLink) {
                e.preventDefault();
                opts.onOpenExternalLink(safeExternal);
              }
            }}
            style={{
              color: "var(--selection-ink, #b45309)",
              textDecoration: "underline",
              textUnderlineOffset: 2,
              wordBreak: "break-word",
            }}
          >
            {label}
          </a>,
        );
      } else {
        const fileTarget = parseFileLinkTarget(label, href);
        if (fileTarget) {
          const meta = getExtMeta(fileTarget.ext);
          const lineSuffix =
            fileTarget.line !== undefined
              ? fileTarget.endLine !== undefined && fileTarget.endLine !== fileTarget.line
                ? `:${fileTarget.line}-${fileTarget.endLine}`
                : `:${fileTarget.line}`
              : "";
          out.push(
            <button
              key={key}
              type="button"
              title={`${fileTarget.path}${lineSuffix}`}
              onClick={() => {
                if (opts.onOpenFileLink) {
                  opts.onOpenFileLink(fileTarget);
                } else if (opts.onCopyText) {
                  opts.onCopyText(`${fileTarget.path}${lineSuffix}`);
                }
              }}
              style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                padding: "1px 6px 1px 4px",
                margin: "0 1px",
                borderRadius: 6,
                border: "1px solid var(--border-hairline, rgba(148,163,184,0.28))",
                background: "var(--bg-elevated, rgba(148,163,184,0.08))",
                color: "var(--ink-primary, inherit)",
                fontSize: "0.86em",
                lineHeight: 1.4,
                verticalAlign: "baseline",
                cursor: "pointer",
                maxWidth: "100%",
              }}
            >
              <span
                style={{
                  fontSize: "0.78em",
                  fontWeight: 700,
                  fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                  padding: "0 3px",
                  borderRadius: 3,
                  color: meta.color,
                  background: `${meta.color}1a`,
                  lineHeight: 1.4,
                }}
              >
                {meta.badge}
              </span>
              <span
                style={{
                  fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                  overflow: "hidden",
                  textOverflow: "ellipsis",
                  whiteSpace: "nowrap",
                  maxWidth: 260,
                }}
              >
                {fileTarget.label}
                {!fileTarget.label.includes(":") && lineSuffix ? lineSuffix : ""}
              </span>
            </button>,
          );
        } else {
          // 非法协议（javascript:/data:/vbscript:/command: 等）降级为纯文本，不渲染可点击链接
          out.push(label);
        }
      }
    } else if (match[4] !== undefined) {
      out.push(
        <strong key={key} style={{ fontWeight: 600, color: "var(--ink-primary, inherit)" }}>
          {renderInlineMarkdown(match[4], `${key}-b`, opts)}
        </strong>,
      );
    } else if (match[5] !== undefined) {
      out.push(
        <del key={key} style={{ opacity: 0.72 }}>
          {renderInlineMarkdown(match[5], `${key}-d`, opts)}
        </del>,
      );
    } else if (match[6] !== undefined) {
      out.push(
        <em key={key} style={{ fontStyle: "italic" }}>
          {renderInlineMarkdown(match[6], `${key}-i`, opts)}
        </em>,
      );
    }

    lastIndex = match.index + match[0].length;
  }

  if (lastIndex < text.length) {
    out.push(text.slice(lastIndex));
  }
  return out;
}

interface ListItemNode {
  text: string;
  children: ListBlockNode[];
}

interface ListBlockNode {
  ordered: boolean;
  start?: number;
  items: ListItemNode[];
}

function parseTableRow(line: string): string[] {
  let trimmed = line.trim();
  if (trimmed.startsWith("|")) trimmed = trimmed.slice(1);
  if (trimmed.endsWith("|")) trimmed = trimmed.slice(0, -1);
  return trimmed.split("|").map((cell) => cell.trim());
}

function isTableSeparatorLine(line: string): boolean {
  const trimmed = line.trim();
  if (!trimmed.includes("-")) return false;
  return /^\|?(?:\s*:?-+:?\s*\|)+\s*:?-+:?\s*\|?$/.test(trimmed);
}

function isListLine(line: string): { indent: number; ordered: boolean; start?: number; text: string } | null {
  const ul = /^(\s*)[-*]\s+(.*)$/.exec(line);
  if (ul) {
    return { indent: ul[1].length, ordered: false, text: ul[2] };
  }
  const ol = /^(\s*)(\d+)\.\s+(.*)$/.exec(line);
  if (ol) {
    return { indent: ol[1].length, ordered: true, start: Number(ol[2]), text: ol[3] };
  }
  return null;
}

function parseNestedList(
  lines: string[],
  startIdx: number,
  baseIndent: number,
): { block: ListBlockNode; nextIdx: number } {
  const first = isListLine(lines[startIdx])!;
  const block: ListBlockNode = {
    ordered: first.ordered,
    ...(first.ordered && first.start !== undefined ? { start: first.start } : {}),
    items: [],
  };
  let i = startIdx;

  while (i < lines.length) {
    const line = lines[i];
    if (line.trim().length === 0) {
      // 松散列表（条目间以空行分隔）：前瞻下一条非空行，若仍属于同类列表则续接当前列表。
      let look = i + 1;
      while (look < lines.length && lines[look].trim().length === 0) {
        look += 1;
      }
      const nextParsed = look < lines.length ? isListLine(lines[look]) : null;
      if (
        nextParsed &&
        nextParsed.indent >= baseIndent &&
        (nextParsed.indent > baseIndent || nextParsed.ordered === block.ordered)
      ) {
        i = look;
        continue;
      }
      break;
    }
    const parsed = isListLine(line);
    if (!parsed) {
      break;
    }
    if (parsed.indent < baseIndent) {
      break;
    }
    if (parsed.indent > baseIndent) {
      const child = parseNestedList(lines, i, parsed.indent);
      if (block.items.length > 0) {
        block.items[block.items.length - 1].children.push(child.block);
      } else {
        block.items.push({ text: "", children: [child.block] });
      }
      i = child.nextIdx;
      continue;
    }
    if (parsed.ordered !== block.ordered) {
      break;
    }
    block.items.push({ text: parsed.text, children: [] });
    i += 1;
  }

  return { block, nextIdx: i };
}

function renderListBlock(
  block: ListBlockNode,
  keyPrefix: string,
  opts: InlineOptions,
  compact: boolean,
): ReactNode {
  const Tag = block.ordered ? "ol" : "ul";
  return (
    <Tag
      key={keyPrefix}
      start={block.ordered && block.start && block.start !== 1 ? block.start : undefined}
      style={{
        margin: compact ? "3px 0" : "4px 0",
        paddingLeft: block.ordered ? 20 : 18,
        listStyleType: block.ordered ? "decimal" : "disc",
        display: "flex",
        flexDirection: "column",
        gap: compact ? 2 : 3,
      }}
    >
      {block.items.map((item, idx) => (
        <li key={`${keyPrefix}-${idx}`} style={{ color: "var(--ink-primary, inherit)" }}>
          {item.text ? renderInlineMarkdown(item.text, `${keyPrefix}-i-${idx}`, opts) : null}
          {item.children.map((child, ci) =>
            renderListBlock(child, `${keyPrefix}-i-${idx}-c-${ci}`, opts, compact),
          )}
        </li>
      ))}
    </Tag>
  );
}

/**
 * 跨端安全 Markdown 渲染原语：零外部依赖、零 dangerouslySetInnerHTML，
 * 支持标题/列表/引用/表格/围栏代码块词法高亮/行内代码/文件引用胶囊与 HTTPS 链接。
 */
export const AgentMarkdown: FC<AgentMarkdownProps> = ({
  content,
  onOpenFileLink,
  onOpenExternalLink,
  onCopyText,
  compact = false,
  className,
}) => {
  const opts: InlineOptions = { onOpenFileLink, onOpenExternalLink, onCopyText };
  const normalized = (content ?? "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const lines = normalized.split("\n");
  const blocks: ReactNode[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];

    if (line.trim().length === 0) {
      i += 1;
      continue;
    }

    const fenceMatch = /^```([^\s`]*)\s*$/.exec(line.trim());
    if (fenceMatch) {
      const lang = fenceMatch[1] || "";
      const codeLines: string[] = [];
      i += 1;
      while (i < lines.length && !/^```\s*$/.test(lines[i].trim())) {
        codeLines.push(lines[i]);
        i += 1;
      }
      if (i < lines.length) {
        i += 1;
      }
      blocks.push(
        <CodeBlock
          key={`code-${i}`}
          lang={lang}
          code={codeLines.join("\n")}
          onCopyText={onCopyText}
          compact={compact}
        />,
      );
      continue;
    }

    if (/^(?:---+|___+|\*\*\*+)$/.test(line.trim())) {
      blocks.push(
        <hr
          key={`hr-${i}`}
          style={{
            border: "none",
            borderTop: "1px solid var(--border-hairline, rgba(148,163,184,0.22))",
            margin: compact ? "6px 0" : "8px 0",
          }}
        />,
      );
      i += 1;
      continue;
    }

    const headingMatch = /^(#{1,4})\s+(.+)$/.exec(line);
    if (headingMatch) {
      const level = headingMatch[1].length;
      const text = headingMatch[2];
      const sizeMap: Record<number, number> = compact
        ? { 1: 14.5, 2: 13.5, 3: 13, 4: 12.5 }
        : { 1: 16, 2: 14.5, 3: 13.5, 4: 13 };
      blocks.push(
        <div
          key={`h-${i}`}
          role="heading"
          aria-level={level}
          style={{
            fontSize: sizeMap[level],
            fontWeight: 650,
            lineHeight: 1.4,
            margin: compact ? "6px 0 2px" : "8px 0 3px",
            color: "var(--ink-primary, inherit)",
          }}
        >
          {renderInlineMarkdown(text, `h-${i}`, opts)}
        </div>,
      );
      i += 1;
      continue;
    }

    if (/^>\s?/.test(line)) {
      const quoteLines: string[] = [];
      while (i < lines.length && /^>\s?/.test(lines[i])) {
        quoteLines.push(lines[i].replace(/^>\s?/, ""));
        i += 1;
      }
      blocks.push(
        <blockquote
          key={`q-${i}`}
          style={{
            margin: compact ? "5px 0" : "6px 0",
            padding: compact ? "5px 10px" : "6px 12px",
            borderLeft: "2.5px solid var(--selection-border, rgba(245, 184, 0, 0.55))",
            background: "var(--bg-surface, rgba(148,163,184,0.08))",
            borderRadius: "0 6px 6px 0",
            color: "var(--ink-secondary, #6b7280)",
          }}
        >
          {quoteLines.map((qLine, qi) => (
            <div key={qi}>{renderInlineMarkdown(qLine, `q-${i}-${qi}`, opts)}</div>
          ))}
        </blockquote>,
      );
      continue;
    }

    if (
      line.includes("|") &&
      i + 1 < lines.length &&
      isTableSeparatorLine(lines[i + 1])
    ) {
      const headers = parseTableRow(line);
      i += 2;
      const rows: string[][] = [];
      while (i < lines.length && lines[i].includes("|") && lines[i].trim().length > 0) {
        rows.push(parseTableRow(lines[i]));
        i += 1;
      }
      blocks.push(
        <div
          key={`tbl-${i}`}
          style={{
            margin: compact ? "5px 0" : "8px 0",
            overflowX: "auto",
            borderRadius: 8,
            border: "1px solid var(--border-hairline, rgba(148,163,184,0.22))",
          }}
        >
          <table
            style={{
              width: "100%",
              borderCollapse: "collapse",
              fontSize: compact ? 11.5 : 12,
              lineHeight: 1.45,
            }}
          >
            <thead>
              <tr style={{ background: "var(--bg-elevated, rgba(148,163,184,0.1))" }}>
                {headers.map((h, hi) => (
                  <th
                    key={hi}
                    style={{
                      textAlign: "left",
                      padding: compact ? "5px 8px" : "6px 10px",
                      fontWeight: 600,
                      borderBottom: "1px solid var(--border-hairline, rgba(148,163,184,0.22))",
                      color: "var(--ink-primary, inherit)",
                      whiteSpace: "nowrap",
                    }}
                  >
                    {renderInlineMarkdown(h, `th-${i}-${hi}`, opts)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map((r, ri) => (
                <tr
                  key={ri}
                  style={{
                    borderTop:
                      ri > 0
                        ? "1px solid var(--border-hairline, rgba(148,163,184,0.15))"
                        : "none",
                  }}
                >
                  {headers.map((_, ci) => (
                    <td
                      key={ci}
                      style={{
                        padding: compact ? "4px 8px" : "5px 10px",
                        color: "var(--ink-secondary, inherit)",
                        verticalAlign: "top",
                      }}
                    >
                      {renderInlineMarkdown(r[ci] ?? "", `td-${i}-${ri}-${ci}`, opts)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>,
      );
      continue;
    }

    const listStart = isListLine(line);
    if (listStart) {
      const { block, nextIdx } = parseNestedList(lines, i, listStart.indent);
      blocks.push(renderListBlock(block, `list-${i}`, opts, compact));
      i = nextIdx;
      continue;
    }

    const paraLines: string[] = [];
    while (
      i < lines.length &&
      lines[i].trim().length > 0 &&
      !/^```/.test(lines[i].trim()) &&
      !/^(#{1,4})\s+/.test(lines[i]) &&
      !/^>\s?/.test(lines[i]) &&
      !/^(?:---+|___+|\*\*\*+)$/.test(lines[i].trim()) &&
      !isListLine(lines[i]) &&
      !(lines[i].includes("|") && i + 1 < lines.length && isTableSeparatorLine(lines[i + 1]))
    ) {
      paraLines.push(lines[i]);
      i += 1;
    }
    blocks.push(
      <p
        key={`p-${i}`}
        style={{
          margin: 0,
          lineHeight: compact ? 1.55 : 1.62,
          color: "var(--ink-primary, inherit)",
          wordBreak: "break-word",
        }}
      >
        {paraLines.map((pLine, pi) => (
          <span key={pi}>
            {renderInlineMarkdown(pLine, `p-${i}-${pi}`, opts)}
            {pi < paraLines.length - 1 ? <br /> : null}
          </span>
        ))}
      </p>,
    );
  }

  return (
    <div
      className={className}
      style={{
        display: "flex",
        flexDirection: "column",
        gap: compact ? 4 : 6,
        fontSize: compact ? 12.5 : 13.5,
        lineHeight: compact ? 1.55 : 1.62,
        minWidth: 0,
        whiteSpace: "normal",
      }}
    >
      {blocks}
    </div>
  );
};

import { useEffect, useRef, useState } from "react";
import {
  Activity,
  AlertTriangle,
  BarChart3,
  Check,
  CircleDot,
  Code2,
  Copy,
  ExternalLink,
  FileText,
  GitCommitHorizontal,
  GitCompareArrows,
  GitPullRequest,
  Layers,
  Sparkles,
} from "lucide-react";
import { BotBrandIcon, resolveBotIconPreset } from "../primitives/BotIcons";
import {
  AgentChangesSummaryBar,
  AgentStepsDisclosure,
} from "../primitives/AgentActivityBars";
import {
  AgentMarkdown,
  type FileLinkTarget,
} from "../primitives/AgentMarkdown";
import {
  parseSafeCardLines,
  type CardTemplate,
  type CardTone,
  type CiStatus,
  type DiffSource,
  type ParsedDevLink,
  type ParsedDevShareMessage,
  type SafeCardSegment,
} from "../utils/devShareCards";

const TONE_PALETTE: Record<
  CardTone,
  { accent: string; bannerBg: string; pillBg: string; pillBorder: string }
> = {
  amber: {
    accent: "#f5b800",
    bannerBg: "linear-gradient(90deg, rgba(245, 184, 0, 0.14) 0%, rgba(245, 184, 0, 0.02) 100%)",
    pillBg: "rgba(245, 184, 0, 0.14)",
    pillBorder: "rgba(245, 184, 0, 0.36)",
  },
  emerald: {
    accent: "#10b981",
    bannerBg: "linear-gradient(90deg, rgba(16, 185, 129, 0.14) 0%, rgba(16, 185, 129, 0.02) 100%)",
    pillBg: "rgba(16, 185, 129, 0.14)",
    pillBorder: "rgba(16, 185, 129, 0.36)",
  },
  rose: {
    accent: "#ef4444",
    bannerBg: "linear-gradient(90deg, rgba(239, 68, 68, 0.14) 0%, rgba(239, 68, 68, 0.02) 100%)",
    pillBg: "rgba(239, 68, 68, 0.14)",
    pillBorder: "rgba(239, 68, 68, 0.36)",
  },
  sky: {
    accent: "#0ea5e9",
    bannerBg: "linear-gradient(90deg, rgba(14, 165, 233, 0.14) 0%, rgba(14, 165, 233, 0.02) 100%)",
    pillBg: "rgba(14, 165, 233, 0.14)",
    pillBorder: "rgba(14, 165, 233, 0.36)",
  },
  violet: {
    accent: "#8b5cf6",
    bannerBg: "linear-gradient(90deg, rgba(139, 92, 246, 0.14) 0%, rgba(139, 92, 246, 0.02) 100%)",
    pillBg: "rgba(139, 92, 246, 0.14)",
    pillBorder: "rgba(139, 92, 246, 0.36)",
  },
  slate: {
    accent: "#64748b",
    bannerBg: "linear-gradient(90deg, rgba(100, 116, 139, 0.14) 0%, rgba(100, 116, 139, 0.02) 100%)",
    pillBg: "rgba(100, 116, 139, 0.14)",
    pillBorder: "rgba(100, 116, 139, 0.36)",
  },
};

const CI_STATUS_META: Record<
  CiStatus,
  { label: string; tone: CardTone; color: string }
> = {
  failed: { label: "失败", tone: "rose", color: "var(--status-danger)" },
  recovered: { label: "已恢复", tone: "emerald", color: "var(--status-ok)" },
  succeeded: { label: "通过", tone: "emerald", color: "var(--status-ok)" },
  running: { label: "运行中", tone: "amber", color: "var(--selection-ink)" },
  cancelled: { label: "已取消", tone: "slate", color: "var(--ink-secondary)" },
};

function CardTemplateIcon({
  template,
  color,
}: {
  template: CardTemplate;
  color: string;
}) {
  switch (template) {
    case "alert":
      return <AlertTriangle size={14} strokeWidth={1.5} className="shrink-0" style={{ color }} />;
    case "release":
      return <Sparkles size={14} strokeWidth={1.5} className="shrink-0" style={{ color }} />;
    case "digest":
      return <BarChart3 size={14} strokeWidth={1.5} className="shrink-0" style={{ color }} />;
    case "custom":
    default:
      return <Layers size={14} strokeWidth={1.5} className="shrink-0" style={{ color }} />;
  }
}

function renderSafeSegments(segments: SafeCardSegment[]) {
  return segments.map((seg, idx) => {
    if (seg.kind === "bold") {
      return (
        <strong key={idx} className="font-semibold" style={{ color: "var(--ink-primary)" }}>
          {seg.text}
        </strong>
      );
    }
    if (seg.kind === "code") {
      return (
        <code
          key={idx}
          className="px-1 py-0.5 rounded-[4px] font-mono text-[11.5px]"
          style={{
            background: "var(--bg-elevated)",
            border: "1px solid var(--border-hairline)",
            color: "var(--ink-primary)",
          }}
        >
          {seg.text}
        </code>
      );
    }
    return <span key={idx}>{seg.text}</span>;
  });
}

const DIFF_SOURCE_LABELS: Record<DiffSource, string> = {
  working: "工作树",
  staged: "暂存区",
  commits: "提交对比",
};

const CODE_VARIANT_LABELS = {
  commit: "提交",
  snapshot: "工作区快照",
  snippet: "仅片段",
} as const;

function useCopyFeedback() {
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        clearTimeout(timerRef.current);
      }
    };
  }, []);

  const copy = async (value: string) => {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      if (timerRef.current !== null) {
        clearTimeout(timerRef.current);
      }
      timerRef.current = setTimeout(() => {
        setCopied(false);
        timerRef.current = null;
      }, 1200);
    } catch {
      // 忽略剪贴板权限拒绝，保持按钮可重试状态
    }
  };

  return { copied, copy };
}

function CopyIconButton({
  value,
  label,
  title,
}: {
  value: string;
  label: string;
  title: string;
}) {
  const { copied, copy } = useCopyFeedback();

  return (
    <button
      type="button"
      aria-label={copied ? "已复制" : label}
      title={copied ? "已复制" : title}
      onClick={(e) => {
        e.stopPropagation();
        void copy(value);
      }}
      className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded-[5px] text-[11px] font-medium shrink-0 transition-colors cursor-pointer"
      style={{
        background: copied ? "var(--status-ok-bg)" : "var(--bg-elevated)",
        color: copied ? "var(--status-ok)" : "var(--ink-secondary)",
        border: "1px solid var(--border-hairline)",
      }}
    >
      {copied ? (
        <Check size={12} strokeWidth={1.5} />
      ) : (
        <Copy size={12} strokeWidth={1.5} />
      )}
      <span>{copied ? "已复制" : label}</span>
    </button>
  );
}

function CardPill({
  children,
  accent = false,
}: {
  children: string;
  accent?: boolean;
}) {
  return (
    <span
      className="inline-flex items-center px-1.5 py-0.5 rounded-[5px] text-[10.5px] font-medium shrink-0 leading-none"
      style={{
        background: accent ? "var(--selection-bg)" : "var(--bg-elevated)",
        color: accent ? "var(--selection-ink)" : "var(--ink-secondary)",
        border: accent
          ? "1px solid var(--selection-border)"
          : "1px solid var(--border-hairline)",
      }}
    >
      {children}
    </span>
  );
}

const PERM_CMD_RE = /^\/agent\s+perm\s+(\S+)\s+(\S+)\s+(once|session|deny)$/i;

function getPermCommandLabel(cmd: string, fallback: string): string {
  const m = PERM_CMD_RE.exec(cmd.trim());
  if (!m) return fallback;
  const decision = m[3].toLowerCase();
  if (decision === "once") return "允许一次";
  if (decision === "session") return "本会话始终允许";
  if (decision === "deny") return "拒绝";
  return fallback;
}

export interface DevShareCardProps {
  parsed: ParsedDevShareMessage;
  onExecuteCommand?: (command: string) => void;
  onOpenFileLink?: (target: FileLinkTarget) => void;
  onOpenExternalLink?: (url: string) => void;
  onCopyText?: (text: string) => void;
  onReviewChanges?: () => void;
  onCommitChanges?: () => void;
  onMergeChanges?: () => void;
  onCleanupChanges?: () => void;
}

/**
 * 跨端只读研发分享卡片（Obsidian Amber / Warm Amber 语义 Token）。
 */
export function DevShareCard({
  parsed,
  onExecuteCommand,
  onOpenFileLink,
  onOpenExternalLink,
  onCopyText,
  onReviewChanges,
  onCommitChanges,
  onMergeChanges,
  onCleanupChanges,
}: DevShareCardProps) {
  const [confirmCmd, setConfirmCmd] = useState<string | null>(null);
  const [sentCmd, setSentCmd] = useState<string | null>(null);
  if (parsed.kind === "code") {
    const locationText =
      parsed.variant === "snippet"
        ? null
        : `${parsed.repo} · ${parsed.path} · ${parsed.displayLines}`;

    return (
      <div
        className="w-full min-w-[260px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
        style={{
          background: "var(--bg-surface)",
          border: "1px solid var(--border-hairline)",
        }}
      >
        <div
          className="px-2.5 py-1.5 flex items-center justify-between gap-2"
          style={{
            background: "var(--bg-elevated)",
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          <div className="min-w-0 flex items-center gap-1.5 flex-wrap">
            <Code2
              size={13}
              strokeWidth={1.5}
              className="shrink-0"
              style={{ color: "var(--selection-ink)" }}
            />
            <CardPill accent>{CODE_VARIANT_LABELS[parsed.variant]}</CardPill>
            <CardPill>{parsed.lang}</CardPill>
            {parsed.variant === "commit" && (
              <span
                className="text-[10.5px] font-mono tabular-nums"
                style={{ color: "var(--ink-tertiary)" }}
              >
                {parsed.rev.slice(0, 8)}
              </span>
            )}
          </div>
          <CopyIconButton value={parsed.body} label="复制" title="复制代码" />
        </div>
        {locationText && (
          <div
            className="px-2.5 py-1 text-[11px] font-mono truncate"
            title={locationText}
            style={{
              color: "var(--ink-tertiary)",
              borderBottom: "1px solid var(--border-hairline)",
            }}
          >
            {locationText}
          </div>
        )}
        <pre
          className="m-0 px-3 py-2 text-[12px] leading-[1.55] font-mono max-h-64 overflow-x-auto overflow-y-auto whitespace-pre"
          style={{ color: "var(--ink-primary)" }}
        >
          {parsed.body}
        </pre>
      </div>
    );
  }

  if (parsed.kind === "log") {
    return (
      <div
        className="w-full min-w-[260px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
        style={{
          background: "var(--bg-surface)",
          border: "1px solid var(--border-hairline)",
        }}
      >
        <div
          className="px-2.5 py-1.5 flex items-center justify-between gap-2"
          style={{
            background: "var(--bg-elevated)",
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          <div className="min-w-0 flex items-center gap-1.5">
            <FileText
              size={13}
              strokeWidth={1.5}
              className="shrink-0"
              style={{ color: "var(--selection-ink)" }}
            />
            <CardPill accent>Log</CardPill>
          </div>
          <CopyIconButton value={parsed.body} label="复制" title="复制日志" />
        </div>
        <pre
          className="m-0 px-3 py-2 text-[12px] leading-[1.55] font-mono max-h-64 overflow-x-auto overflow-y-auto whitespace-pre"
          style={{ color: "var(--ink-primary)" }}
        >
          {parsed.body}
        </pre>
      </div>
    );
  }

  if (parsed.kind === "commit") {
    const shortSha = parsed.rev.slice(0, 8);
    return (
      <div
        className="w-full min-w-[240px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
        style={{
          background: "var(--bg-surface)",
          border: "1px solid var(--border-hairline)",
        }}
      >
        <div
          className="px-2.5 py-1.5 flex items-center justify-between gap-2"
          style={{
            background: "var(--bg-elevated)",
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          <div className="min-w-0 flex items-center gap-1.5">
            <GitCommitHorizontal
              size={14}
              strokeWidth={1.5}
              className="shrink-0"
              style={{ color: "var(--selection-ink)" }}
            />
            <CardPill accent>Commit</CardPill>
            <span
              className="text-[11px] font-mono tabular-nums shrink-0"
              title={parsed.rev}
              style={{ color: "var(--ink-secondary)" }}
            >
              {shortSha}
            </span>
          </div>
          <CopyIconButton
            value={parsed.rev}
            label="SHA"
            title={`复制完整 SHA (${parsed.rev})`}
          />
        </div>
        <div className="px-3 py-2 space-y-1">
          <div
            className="text-[11px] font-mono truncate"
            title={parsed.repo}
            style={{ color: "var(--ink-tertiary)" }}
          >
            {parsed.repo}
          </div>
          <div
            className="text-[13px] font-medium leading-snug break-words"
            style={{ color: "var(--ink-primary)" }}
          >
            {parsed.subject}
          </div>
        </div>
      </div>
    );
  }

  if (parsed.kind === "ci") {
    const statusMeta = CI_STATUS_META[parsed.status];
    const palette = TONE_PALETTE[statusMeta.tone];
    const copyPayload = [
      `${parsed.pipeline} (${parsed.project}) · ${statusMeta.label}${parsed.version ? ` v${parsed.version}` : ""}`,
      parsed.body,
    ]
      .filter(Boolean)
      .join("\n");

    const metaCells = [
      { label: "分支", value: parsed.branch || "-" },
      { label: "提交", value: parsed.rev ? parsed.rev.slice(0, 8) : "-" },
      { label: "耗时", value: parsed.duration || "-" },
      { label: "版本", value: parsed.version !== undefined ? `v${parsed.version}` : "-" },
    ];

    return (
      <div
        className="w-full min-w-[270px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
        style={{
          background: "var(--bg-surface)",
          border: "1px solid var(--border-hairline)",
          borderLeft: `3px solid ${palette.accent}`,
        }}
      >
        <div
          className="px-3 py-2 flex items-center justify-between gap-2"
          style={{
            background: palette.bannerBg,
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          <div className="min-w-0 flex items-center gap-1.5 flex-wrap">
            {parsed.source ? (
              <span
                className="inline-flex items-center shrink-0"
                title={parsed.source}
                style={{ color: palette.accent }}
              >
                <BotBrandIcon
                  preset={resolveBotIconPreset({ source: parsed.source })}
                  size={14}
                />
              </span>
            ) : (
              <Activity
                size={14}
                strokeWidth={1.5}
                className="shrink-0"
                style={{ color: palette.accent }}
              />
            )}
            <span
              className="inline-flex items-center px-1.5 py-0.5 rounded-[5px] text-[10.5px] font-medium shrink-0 leading-none"
              style={{
                background: palette.pillBg,
                color: statusMeta.color,
                border: `1px solid ${palette.pillBorder}`,
              }}
            >
              {statusMeta.label}
            </span>
            <span
              className="text-[12.5px] font-semibold truncate"
              style={{ color: "var(--ink-primary)" }}
            >
              {parsed.pipeline}
            </span>
          </div>
          <div className="flex items-center gap-1.5 shrink-0">
            {parsed.url && (
              <a
                href={parsed.url}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded-[5px] text-[11px] font-medium no-underline shrink-0"
                style={{
                  background: palette.pillBg,
                  color: statusMeta.color,
                  border: `1px solid ${palette.pillBorder}`,
                }}
              >
                <span>查看构建</span>
                <ExternalLink size={11} strokeWidth={1.5} />
              </a>
            )}
            <CopyIconButton value={copyPayload} label="复制" title="复制摘要" />
          </div>
        </div>
        <div
          className="px-3 py-1.5 text-[11px] font-mono truncate"
          title={parsed.project}
          style={{
            color: "var(--ink-tertiary)",
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          {parsed.project}
        </div>
        <div
          className="px-3 py-2 grid grid-cols-2 gap-x-4 gap-y-1.5 text-[11.5px]"
          style={{
            borderBottom: parsed.body ? "1px solid var(--border-hairline)" : "none",
          }}
        >
          {metaCells.map((cell) => (
            <div key={cell.label} className="flex items-center justify-between gap-2 min-w-0">
              <span style={{ color: "var(--ink-tertiary)" }}>{cell.label}</span>
              <span
                className="font-mono tabular-nums truncate"
                style={{ color: "var(--ink-secondary)" }}
              >
                {cell.value}
              </span>
            </div>
          ))}
        </div>
        {parsed.body && (
          <pre
            className="m-0 px-3 py-2 text-[12px] leading-[1.55] font-mono max-h-64 overflow-x-auto overflow-y-auto whitespace-pre"
            style={{ color: "var(--ink-primary)" }}
          >
            {parsed.body}
          </pre>
        )}
      </div>
    );
  }

  if (parsed.kind === "card") {
    if (parsed.taskId) {
      const taskStatus = parsed.status ?? "succeeded";
      const cancelAction = parsed.actions.find(
        (a) => a.command && /^\/agent\s+cancel\b/i.test(a.command),
      );

      if (taskStatus === "running") {
        const taskSteps = parsed.steps ?? [];
        if (taskSteps.length > 0) {
          return (
            <div
              className="w-full flex flex-col gap-1 px-3 py-1.5 rounded-[10px] whitespace-normal"
              style={{
                background: "var(--selection-bg, rgba(245, 184, 0, 0.10))",
                border: "1px solid var(--selection-border, rgba(245, 184, 0, 0.30))",
              }}
            >
              <div className="w-full flex items-center justify-between gap-2.5">
                <div className="min-w-0 flex-1">
                  <AgentStepsDisclosure steps={taskSteps} running compact />
                </div>
                {cancelAction?.command && onExecuteCommand && (
                  <button
                    type="button"
                    onClick={() => {
                      const cmd = cancelAction.command!;
                      setSentCmd(cmd);
                      onExecuteCommand(cmd);
                    }}
                    className="px-2 py-0.5 rounded-[5px] text-[11px] font-medium shrink-0 cursor-pointer"
                    style={{
                      background: "var(--bg-elevated)",
                      color: "var(--ink-secondary)",
                      border: "1px solid var(--border-hairline)",
                    }}
                  >
                    {sentCmd === cancelAction.command ? "已取消" : "取消"}
                  </button>
                )}
              </div>
            </div>
          );
        }

        return (
          <div
            className="w-full flex items-center justify-between gap-2.5 px-3 py-1.5 rounded-[10px] whitespace-normal"
            style={{
              background: "var(--selection-bg, rgba(245, 184, 0, 0.10))",
              border: "1px solid var(--selection-border, rgba(245, 184, 0, 0.30))",
            }}
          >
            <div className="min-w-0 flex items-center gap-2">
              <span
                className="w-2 h-2 rounded-full shrink-0 animate-pulse"
                style={{ background: "#f5b800" }}
              />
              <span
                className="text-[12.5px] font-medium truncate"
                style={{ color: "var(--ink-primary)" }}
              >
                {parsed.title}
              </span>
              {parsed.subtitle && (
                <span
                  className="text-[11.5px] truncate hidden sm:inline"
                  style={{ color: "var(--ink-tertiary)" }}
                >
                  {parsed.subtitle}
                </span>
              )}
            </div>
            {cancelAction?.command && onExecuteCommand && (
              <button
                type="button"
                onClick={() => {
                  const cmd = cancelAction.command!;
                  setSentCmd(cmd);
                  onExecuteCommand(cmd);
                }}
                className="px-2 py-0.5 rounded-[5px] text-[11px] font-medium shrink-0 cursor-pointer"
                style={{
                  background: "var(--bg-elevated)",
                  color: "var(--ink-secondary)",
                  border: "1px solid var(--border-hairline)",
                }}
              >
                {sentCmd === cancelAction.command ? "已取消" : "取消"}
              </button>
            )}
          </div>
        );
      }

      const statusDotColor =
        taskStatus === "failed" || taskStatus === "timed_out"
          ? "#ef4444"
          : taskStatus === "cancelled"
            ? "#64748b"
            : taskStatus === "waiting_approval"
              ? "#f5b800"
              : "#10b981";
      const statusText =
        taskStatus === "failed"
          ? "失败"
          : taskStatus === "timed_out"
            ? "超时"
            : taskStatus === "cancelled"
              ? "已取消"
              : taskStatus === "waiting_approval"
                ? "等待确认"
                : "完成";

      return (
        <div
          className="w-full min-w-[260px] max-w-full rounded-[12px] px-3.5 py-2.5 whitespace-normal space-y-2"
          style={{
            background: "var(--bg-surface)",
            border: "1px solid var(--border-hairline)",
            boxShadow: "var(--shadow-subtle, 0 1px 2px rgba(0, 0, 0, 0.06))",
            color: "var(--ink-primary)",
          }}
        >
          <div
            className="flex items-center justify-between gap-2 pb-2"
            style={{ borderBottom: "1px solid var(--border-hairline)" }}
          >
            <div className="min-w-0 flex items-center gap-1.5">
              <span
                className="w-1.5 h-1.5 rounded-full shrink-0"
                style={{ background: statusDotColor }}
              />
              <span
                className="text-[12px] font-medium truncate"
                style={{ color: "var(--ink-secondary)" }}
              >
                {parsed.title}
              </span>
              <span
                className="text-[10.5px] shrink-0"
                style={{ color: "var(--ink-tertiary)" }}
              >
                {statusText}
                {parsed.subtitle ? ` · ${parsed.subtitle}` : ""}
              </span>
            </div>
          </div>

          {parsed.steps && parsed.steps.length > 0 && (
            <AgentStepsDisclosure steps={parsed.steps} />
          )}

          {parsed.body && (
            <div className="text-[13.5px] leading-[1.6]">
              <AgentMarkdown
                content={parsed.body}
                onOpenFileLink={onOpenFileLink}
                onOpenExternalLink={onOpenExternalLink}
                onCopyText={onCopyText}
              />
            </div>
          )}

          {parsed.changes && parsed.changes.length > 0 && (
            <AgentChangesSummaryBar
              changes={parsed.changes}
              onOpenFile={
                onOpenFileLink
                  ? (path) =>
                      onOpenFileLink({
                        label: path.split("/").pop() || path,
                        rawHref: path,
                        path,
                        ext: path.split(".").pop()?.toLowerCase() || "file",
                      })
                  : undefined
              }
              onReviewAll={onReviewChanges ? () => onReviewChanges() : undefined}
              onCommit={onCommitChanges}
              onMerge={onMergeChanges}
              onCleanup={onCleanupChanges}
            />
          )}

          {taskStatus === "waiting_approval" && parsed.actions.length > 0 && (
            <div
              className="flex items-center gap-2 flex-wrap px-2.5 py-2 rounded-[8px]"
              style={{
                background: "var(--selection-bg, rgba(245, 184, 0, 0.10))",
                border: "1px solid var(--selection-border, rgba(245, 184, 0, 0.32))",
              }}
            >
              {parsed.actions.map((action, idx) => {
                if (action.command) {
                  const permMatch = PERM_CMD_RE.exec(action.command.trim());
                  const permDecision = permMatch ? permMatch[3].toLowerCase() : null;
                  const isApprove = !permMatch && /^\/agent\s+approve\b/i.test(action.command);
                  const isDeny = permDecision === "deny";
                  const isSession = permDecision === "session";
                  const isOnce = permDecision === "once";
                  const isConfirming = confirmCmd === action.command;
                  const displayLabel = getPermCommandLabel(action.command, action.label);
                  return (
                    <button
                      key={`${action.command}-${idx}`}
                      type="button"
                      disabled={!onExecuteCommand}
                      onClick={() => {
                        if (!onExecuteCommand) return;
                        const cmd = action.command!;
                        if (isApprove && confirmCmd !== cmd) {
                          setConfirmCmd(cmd);
                          window.setTimeout(() => {
                            setConfirmCmd((prev) => (prev === cmd ? null : prev));
                          }, 4000);
                          return;
                        }
                        setConfirmCmd(null);
                        setSentCmd(cmd);
                        onExecuteCommand(cmd);
                        window.setTimeout(() => {
                          setSentCmd((prev) => (prev === cmd ? null : prev));
                        }, 2000);
                      }}
                      className="inline-flex items-center gap-1 px-2.5 py-1 rounded-[6px] text-[11.5px] font-medium cursor-pointer disabled:opacity-50"
                      style={
                        isDeny
                          ? {
                              background: "var(--status-danger-bg, rgba(239, 68, 68, 0.12))",
                              color: "var(--status-danger, #dc2626)",
                              border: "1px solid rgba(239, 68, 68, 0.28)",
                            }
                          : isOnce || isApprove || isConfirming
                            ? {
                                background: "var(--selection-bg)",
                                color: "var(--selection-ink)",
                                border: "1px solid var(--selection-border)",
                              }
                            : isSession
                              ? {
                                  background: "var(--status-ok-bg, rgba(16, 185, 129, 0.12))",
                                  color: "var(--status-ok, #15803d)",
                                  border: "1px solid rgba(16, 185, 129, 0.30)",
                                }
                              : {
                                  background: "var(--bg-elevated)",
                                  color: "var(--ink-primary)",
                                  border: "1px solid var(--border-hairline)",
                                }
                      }
                    >
                      {sentCmd === action.command
                        ? "已发送"
                        : isConfirming
                          ? `确认${displayLabel}?`
                          : displayLabel}
                    </button>
                  );
                }
                return (
                  <a
                    key={`${action.url}-${idx}`}
                    href={action.url}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 px-2.5 py-1 rounded-[6px] text-[11.5px] font-medium no-underline"
                    style={{
                      background: "var(--bg-elevated)",
                      color: "var(--ink-primary)",
                      border: "1px solid var(--border-hairline)",
                    }}
                  >
                    <span>{action.label}</span>
                    <ExternalLink size={11} strokeWidth={1.5} />
                  </a>
                );
              })}
            </div>
          )}
        </div>
      );
    }

    const palette = TONE_PALETTE[parsed.tone];
    const bodyLines = parseSafeCardLines(parsed.body);
    const copyPayload = [
      parsed.title,
      parsed.subtitle,
      ...parsed.metrics.map((m) => `${m.label}: ${m.value}`),
      ...parsed.fields.map((f) => `${f.key}: ${f.value}`),
      parsed.body,
    ]
      .filter(Boolean)
      .join("\n");

    return (
      <div
        className="w-full min-w-[270px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
        style={{
          background: "var(--bg-surface)",
          border: "1px solid var(--border-hairline)",
          borderLeft: `3px solid ${palette.accent}`,
        }}
      >
        <div
          className="px-3 py-2 flex items-start justify-between gap-2"
          style={{
            background: palette.bannerBg,
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          <div className="min-w-0 flex-1 space-y-0.5">
            <div className="flex items-center gap-1.5 flex-wrap">
              <CardTemplateIcon template={parsed.template} color={palette.accent} />
              <span
                className="text-[13px] font-semibold leading-snug break-words"
                style={{ color: "var(--ink-primary)" }}
              >
                {parsed.title}
              </span>
              {parsed.badge && (
                <span
                  className="inline-flex items-center px-1.5 py-0.5 rounded-[5px] text-[10px] font-medium shrink-0 leading-none"
                  style={{
                    background: palette.pillBg,
                    color: palette.accent,
                    border: `1px solid ${palette.pillBorder}`,
                  }}
                >
                  {parsed.badge}
                </span>
              )}
            </div>
            {parsed.subtitle && (
              <div
                className="text-[11px] font-mono truncate"
                title={parsed.subtitle}
                style={{ color: "var(--ink-tertiary)" }}
              >
                {parsed.subtitle}
              </div>
            )}
          </div>
          <CopyIconButton value={copyPayload} label="复制" title="复制卡片内容" />
        </div>

        {parsed.metrics.length > 0 && (
          <div
            className="px-3 py-2 flex items-stretch gap-2 flex-wrap"
            style={{ borderBottom: "1px solid var(--border-hairline)" }}
          >
            {parsed.metrics.map((m, idx) => (
              <div
                key={`${m.label}-${idx}`}
                className="flex-1 min-w-[72px] px-2 py-1.5 rounded-[6px]"
                style={{
                  background: "var(--bg-elevated)",
                  border: "1px solid var(--border-hairline)",
                }}
              >
                <div className="text-[10px] leading-tight" style={{ color: "var(--ink-tertiary)" }}>
                  {m.label}
                </div>
                <div
                  className="text-[12.5px] font-semibold font-mono tabular-nums mt-0.5 truncate"
                  style={{ color: "var(--ink-primary)" }}
                >
                  {m.value}
                </div>
              </div>
            ))}
          </div>
        )}

        {parsed.fields.length > 0 && (
          <div
            className="px-3 py-2 grid grid-cols-2 gap-x-4 gap-y-1.5 text-[11.5px]"
            style={{ borderBottom: bodyLines.length > 0 || parsed.actions.length > 0 ? "1px solid var(--border-hairline)" : "none" }}
          >
            {parsed.fields.map((f, idx) => (
              <div key={`${f.key}-${idx}`} className="min-w-0">
                <div className="text-[10px] leading-tight" style={{ color: "var(--ink-tertiary)" }}>
                  {f.key}
                </div>
                <div
                  className="font-mono truncate mt-0.5"
                  title={f.value}
                  style={{ color: "var(--ink-secondary)" }}
                >
                  {f.value}
                </div>
              </div>
            ))}
          </div>
        )}

        {bodyLines.length > 0 && (
          <div
            className="px-3 py-2 text-[12.5px] leading-[1.55] space-y-1"
            style={{
              color: "var(--ink-secondary)",
              borderBottom: parsed.actions.length > 0 ? "1px solid var(--border-hairline)" : "none",
            }}
          >
            {bodyLines.map((line, idx) => {
              if (line.kind === "spacer") {
                return <div key={idx} className="h-1" />;
              }
              if (line.kind === "bullet") {
                return (
                  <div key={idx} className="flex items-start gap-1.5">
                    <span
                      className="mt-[7px] w-1 h-1 rounded-full shrink-0"
                      style={{ background: palette.accent }}
                    />
                    <span className="min-w-0 break-words">{renderSafeSegments(line.segments)}</span>
                  </div>
                );
              }
              return (
                <div key={idx} className="break-words">
                  {renderSafeSegments(line.segments)}
                </div>
              );
            })}
          </div>
        )}

        {parsed.actions.length > 0 && (
          <div className="px-3 py-2 flex items-center gap-2 flex-wrap">
            {parsed.actions.map((action, idx) => {
              if (action.command) {
                const isApprove = /^\/agent\s+approve\b/i.test(action.command);
                const isConfirming = confirmCmd === action.command;
                const emphasized = isApprove || isConfirming;
                return (
                  <button
                    key={`${action.command}-${idx}`}
                    type="button"
                    disabled={!onExecuteCommand}
                    onClick={() => {
                      if (!onExecuteCommand) return;
                      const cmd = action.command!;
                      if (isApprove && confirmCmd !== cmd) {
                        setConfirmCmd(cmd);
                        window.setTimeout(() => {
                          setConfirmCmd((prev) => (prev === cmd ? null : prev));
                        }, 4000);
                        return;
                      }
                      setConfirmCmd(null);
                      setSentCmd(cmd);
                      onExecuteCommand(cmd);
                      window.setTimeout(() => {
                        setSentCmd((prev) => (prev === cmd ? null : prev));
                      }, 2000);
                    }}
                    title={action.command}
                    className="inline-flex items-center gap-1 px-2.5 py-1 rounded-[6px] text-[11.5px] font-medium cursor-pointer transition-colors disabled:opacity-50"
                    style={
                      emphasized
                        ? {
                            background: "var(--selection-bg)",
                            color: "var(--selection-ink)",
                            border: "1px solid var(--selection-border)",
                          }
                        : {
                            background: "var(--bg-elevated)",
                            color: "var(--ink-primary)",
                            border: "1px solid var(--border-hairline)",
                          }
                    }
                  >
                    <span>
                      {sentCmd === action.command
                        ? "已发送"
                        : isConfirming
                          ? `确认${action.label}?`
                          : action.label}
                    </span>
                  </button>
                );
              }
              return (
                <a
                  key={`${action.url}-${idx}`}
                  href={action.url}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex items-center gap-1 px-2.5 py-1 rounded-[6px] text-[11.5px] font-medium no-underline transition-colors"
                  style={{
                    background: "var(--bg-elevated)",
                    color: "var(--ink-primary)",
                    border: "1px solid var(--border-hairline)",
                  }}
                >
                  <span>{action.label}</span>
                  <ExternalLink size={11} strokeWidth={1.5} />
                </a>
              );
            })}
          </div>
        )}
      </div>
    );
  }

  const pathLabel =
    parsed.oldPath === parsed.newPath
      ? parsed.newPath
      : `${parsed.oldPath} -> ${parsed.newPath}`;
  const hunkHeader = `@@ -${parsed.oldStart},${parsed.oldLines} +${parsed.newStart},${parsed.newLines} @@`;
  const copyPayload = `${hunkHeader}\n${parsed.body}`;

  return (
    <div
      className="w-full min-w-[260px] max-w-full rounded-[10px] overflow-hidden whitespace-normal"
      style={{
        background: "var(--bg-surface)",
        border: "1px solid var(--border-hairline)",
      }}
    >
      <div
        className="px-2.5 py-1.5 flex items-center justify-between gap-2"
        style={{
          background: "var(--bg-elevated)",
          borderBottom: "1px solid var(--border-hairline)",
        }}
      >
        <div className="min-w-0 flex items-center gap-1.5 flex-wrap">
          <GitCompareArrows
            size={13}
            strokeWidth={1.5}
            className="shrink-0"
            style={{ color: "var(--selection-ink)" }}
          />
          <CardPill accent>Diff</CardPill>
          <CardPill>{DIFF_SOURCE_LABELS[parsed.source]}</CardPill>
          {parsed.repo && (
            <span
              className="text-[11px] font-mono truncate max-w-[180px]"
              title={parsed.repo}
              style={{ color: "var(--ink-tertiary)" }}
            >
              {parsed.repo}
            </span>
          )}
        </div>
        <CopyIconButton value={copyPayload} label="复制" title="复制 Diff" />
      </div>
      <div
        className="px-2.5 py-1 flex items-center justify-between gap-2 text-[11px] font-mono"
        style={{
          color: "var(--ink-secondary)",
          borderBottom: "1px solid var(--border-hairline)",
        }}
      >
        <span className="truncate" title={pathLabel}>
          {pathLabel}
        </span>
        <span className="shrink-0 tabular-nums" style={{ color: "var(--ink-tertiary)" }}>
          {hunkHeader}
        </span>
      </div>
      <div className="max-h-64 overflow-x-auto overflow-y-auto py-1 font-mono text-[12px] leading-[1.5]">
        {parsed.body.split("\n").map((line, idx) => {
          const isAdd = line.startsWith("+");
          const isDel = line.startsWith("-");
          return (
            <div
              key={idx}
              className="px-3 whitespace-pre min-w-max"
              style={{
                background: isAdd
                  ? "var(--status-ok-bg)"
                  : isDel
                    ? "var(--status-danger-bg)"
                    : "transparent",
                color: isAdd
                  ? "var(--status-ok)"
                  : isDel
                    ? "var(--status-danger)"
                    : "var(--ink-primary)",
              }}
            >
              {line}
            </div>
          );
        })}
      </div>
    </div>
  );
}

export interface DevLinkCardListProps {
  links: readonly ParsedDevLink[];
}

/**
 * 纯文本消息下方渲染的受信任 PR / MR / Issue 链接卡片列表。
 */
export function DevLinkCardList({ links }: DevLinkCardListProps) {
  if (links.length === 0) {
    return null;
  }

  return (
    <div className="mt-2 flex flex-col gap-1.5 whitespace-normal">
      {links.map((link) => {
        const isIssue = link.kind === "issue";
        return (
          <div
            key={link.url}
            className="flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-[8px]"
            style={{
              background: "var(--bg-surface)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            <a
              href={link.url}
              target="_blank"
              rel="noopener noreferrer"
              className="min-w-0 flex-1 flex items-center gap-2 no-underline"
              style={{ color: "var(--ink-primary)" }}
            >
              {isIssue ? (
                <CircleDot
                  size={14}
                  strokeWidth={1.5}
                  className="shrink-0"
                  style={{ color: "var(--selection-ink)" }}
                />
              ) : (
                <GitPullRequest
                  size={14}
                  strokeWidth={1.5}
                  className="shrink-0"
                  style={{ color: "var(--selection-ink)" }}
                />
              )}
              <CardPill accent>{link.label}</CardPill>
              <span
                className="text-[11.5px] font-mono truncate"
                title={link.repoKey}
                style={{ color: "var(--ink-secondary)" }}
              >
                {link.repoKey}
              </span>
              <ExternalLink
                size={12}
                strokeWidth={1.5}
                className="shrink-0 ml-auto"
                style={{ color: "var(--ink-tertiary)" }}
              />
            </a>
            <CopyIconButton value={link.url} label="复制" title="复制链接" />
          </div>
        );
      })}
    </div>
  );
}

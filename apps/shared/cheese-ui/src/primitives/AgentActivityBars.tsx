import { useState, type FC, type ReactNode } from "react";

export type AgentStepKind =
  | "think"
  | "read"
  | "search"
  | "exec"
  | "edit"
  | "done"
  | "error";

export interface AgentStepItem {
  kind: AgentStepKind;
  label: string;
}

export interface AgentFileChange {
  path: string;
  additions: number;
  deletions: number;
}

export interface AgentStepsDisclosureProps {
  steps: AgentStepItem[];
  running?: boolean;
  compact?: boolean;
}

export interface AgentChangesSummaryBarProps {
  changes: AgentFileChange[];
  onOpenFile?: (path: string) => void;
  onReviewAll?: (changes: AgentFileChange[]) => void;
  onCommit?: () => void;
  onMerge?: () => void;
  onCleanup?: () => void;
  compact?: boolean;
}

const STEP_COLOR: Record<AgentStepKind, string> = {
  think: "#8b5cf6",
  read: "#0ea5e9",
  search: "#f59e0b",
  exec: "#64748b",
  edit: "#10b981",
  done: "#10b981",
  error: "#ef4444",
};

function StepIcon({ kind }: { kind: AgentStepKind }) {
  const color = STEP_COLOR[kind] ?? "#64748b";
  let shape: ReactNode;

  switch (kind) {
    case "think":
      shape = <circle cx="8" cy="8" r="4.5" stroke={color} strokeWidth="1.4" fill="none" />;
      break;
    case "read":
      shape = (
        <path
          d="M4 3h5.5L12 5.5V13H4V3Z"
          stroke={color}
          strokeWidth="1.4"
          strokeLinejoin="round"
          fill="none"
        />
      );
      break;
    case "search":
      shape = (
        <>
          <circle cx="7" cy="7" r="3.4" stroke={color} strokeWidth="1.4" fill="none" />
          <path d="M9.6 9.6L12.5 12.5" stroke={color} strokeWidth="1.4" strokeLinecap="round" />
        </>
      );
      break;
    case "exec":
      shape = (
        <path
          d="M4 5.2L7 8l-3 2.8M8.2 10.8H12"
          stroke={color}
          strokeWidth="1.4"
          strokeLinecap="round"
          strokeLinejoin="round"
          fill="none"
        />
      );
      break;
    case "edit":
      shape = (
        <path
          d="M4 11.8l2-.4 5.4-5.4a1.1 1.1 0 0 0-1.6-1.6L4.4 9.8 4 11.8Z"
          stroke={color}
          strokeWidth="1.4"
          strokeLinejoin="round"
          fill="none"
        />
      );
      break;
    case "done":
      shape = (
        <path
          d="M3.8 8.3l2.7 2.7 5.7-6"
          stroke={color}
          strokeWidth="1.5"
          strokeLinecap="round"
          strokeLinejoin="round"
          fill="none"
        />
      );
      break;
    case "error":
      shape = (
        <path
          d="M4.8 4.8l6.4 6.4M11.2 4.8l-6.4 6.4"
          stroke={color}
          strokeWidth="1.5"
          strokeLinecap="round"
          fill="none"
        />
      );
      break;
  }

  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 16 16"
      aria-hidden="true"
      style={{ flexShrink: 0, display: "block" }}
    >
      {shape}
    </svg>
  );
}

function Chevron({ open }: { open: boolean }) {
  return (
    <svg
      width="12"
      height="12"
      viewBox="0 0 16 16"
      aria-hidden="true"
      style={{
        flexShrink: 0,
        display: "block",
        transform: open ? "rotate(90deg)" : "rotate(0deg)",
        transition: "transform 140ms ease",
      }}
    >
      <path
        d="M6 3.5L10.5 8 6 12.5"
        stroke="currentColor"
        strokeWidth="1.5"
        strokeLinecap="round"
        strokeLinejoin="round"
        fill="none"
      />
    </svg>
  );
}

/**
 * Agent 步骤折叠条：运行态展示最新一步并可展开历史，完成态默认折叠为单行摘要。
 * 零外部依赖，仅使用内联样式与语义 CSS 变量。
 */
export const AgentStepsDisclosure: FC<AgentStepsDisclosureProps> = ({
  steps,
  running = false,
  compact = false,
}) => {
  const [open, setOpen] = useState(false);

  if (!Array.isArray(steps) || steps.length === 0) {
    return null;
  }

  const latest = steps[steps.length - 1];
  const canExpand = steps.length > 1 || !running;
  const labelText = running ? latest.label : `已执行 ${steps.length} 个步骤`;

  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        gap: compact ? 3 : 4,
        minWidth: 0,
        whiteSpace: "normal",
      }}
    >
      <button
        type="button"
        onClick={() => {
          if (canExpand) {
            setOpen((prev) => !prev);
          }
        }}
        aria-expanded={canExpand ? open : undefined}
        style={{
          display: "inline-flex",
          alignItems: "center",
          gap: 6,
          width: "fit-content",
          maxWidth: "100%",
          padding: compact ? "2px 6px 2px 4px" : "3px 8px 3px 6px",
          borderRadius: 6,
          border: "none",
          background: open ? "var(--bg-surface, rgba(148,163,184,0.10))" : "transparent",
          color: running ? "var(--ink-primary, inherit)" : "var(--ink-tertiary, #6b7280)",
          fontSize: compact ? 11.5 : 12,
          lineHeight: 1.4,
          cursor: canExpand ? "pointer" : "default",
          textAlign: "left",
        }}
      >
        {running ? (
          <span
            aria-hidden="true"
            style={{
              width: 6,
              height: 6,
              borderRadius: "50%",
              background: "#f5b800",
              flexShrink: 0,
              boxShadow: "0 0 0 3px rgba(245, 184, 0, 0.22)",
            }}
          />
        ) : (
          <StepIcon kind={latest.kind === "error" ? "error" : "done"} />
        )}
        <span
          style={{
            overflow: "hidden",
            textOverflow: "ellipsis",
            whiteSpace: "nowrap",
            maxWidth: 360,
          }}
        >
          {labelText}
        </span>
        {running && steps.length > 1 && (
          <span
            style={{
              fontSize: 10.5,
              color: "var(--ink-tertiary, #6b7280)",
              flexShrink: 0,
            }}
          >
            {steps.length}
          </span>
        )}
        {canExpand && <Chevron open={open} />}
      </button>

      {open && (
        <div
          style={{
            marginLeft: compact ? 8 : 10,
            paddingLeft: compact ? 8 : 10,
            borderLeft: "1.5px solid var(--border-hairline, rgba(148,163,184,0.24))",
            display: "flex",
            flexDirection: "column",
            gap: compact ? 3 : 4,
          }}
        >
          {steps.map((step, idx) => (
            <div
              key={`${step.kind}-${idx}`}
              style={{
                display: "flex",
                alignItems: "center",
                gap: 6,
                fontSize: compact ? 11.5 : 12,
                lineHeight: 1.45,
                color:
                  step.kind === "error"
                    ? "var(--status-danger, #dc2626)"
                    : "var(--ink-secondary, #6b7280)",
                minWidth: 0,
              }}
            >
              <StepIcon kind={step.kind} />
              <span
                style={{
                  overflow: "hidden",
                  textOverflow: "ellipsis",
                  whiteSpace: "nowrap",
                }}
                title={step.label}
              >
                {step.label}
              </span>
            </div>
          ))}
        </div>
      )}
    </div>
  );
};

/**
 * Agent 文件变更汇总底条：展示变更文件数与增删行数，可展开逐文件列表或触发 Review。
 * 零外部依赖，仅使用内联样式与语义 CSS 变量。
 */
export const AgentChangesSummaryBar: FC<AgentChangesSummaryBarProps> = ({
  changes,
  onOpenFile,
  onReviewAll,
  onCommit,
  onMerge,
  onCleanup,
  compact = false,
}) => {
  const [open, setOpen] = useState(false);

  if (!Array.isArray(changes) || changes.length === 0) {
    return null;
  }

  let totalAdd = 0;
  let totalDel = 0;
  for (const item of changes) {
    totalAdd += Math.max(0, item.additions);
    totalDel += Math.max(0, item.deletions);
  }

  const fileLabel = changes.length === 1 ? "1 file changed" : `${changes.length} files changed`;

  return (
    <div
      style={{
        borderRadius: 8,
        border: "1px solid var(--border-hairline, rgba(148,163,184,0.24))",
        background: "var(--bg-surface, rgba(148,163,184,0.06))",
        overflow: "hidden",
        minWidth: 0,
        whiteSpace: "normal",
      }}
    >
      <div
        style={{
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          gap: 8,
          padding: compact ? "5px 8px" : "6px 10px",
        }}
      >
        <button
          type="button"
          onClick={() => setOpen((prev) => !prev)}
          aria-expanded={open}
          style={{
            display: "inline-flex",
            alignItems: "center",
            gap: 6,
            minWidth: 0,
            flex: 1,
            border: "none",
            background: "transparent",
            padding: 0,
            cursor: "pointer",
            fontSize: compact ? 11.5 : 12,
            color: "var(--ink-secondary, #6b7280)",
            textAlign: "left",
          }}
        >
          <span
            style={{
              fontWeight: 500,
              color: "var(--ink-primary, inherit)",
              overflow: "hidden",
              textOverflow: "ellipsis",
              whiteSpace: "nowrap",
            }}
          >
            {fileLabel}
          </span>
          <span
            style={{
              fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
              fontVariantNumeric: "tabular-nums",
              fontSize: compact ? 11 : 11.5,
              color: "var(--status-ok, #15803d)",
              flexShrink: 0,
            }}
          >
            +{totalAdd}
          </span>
          <span
            style={{
              fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
              fontVariantNumeric: "tabular-nums",
              fontSize: compact ? 11 : 11.5,
              color: "var(--status-danger, #dc2626)",
              flexShrink: 0,
            }}
          >
            -{totalDel}
          </span>
          <Chevron open={open} />
        </button>

        <div style={{ display: "flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
          {onCommit && (
            <button
              type="button"
              onClick={onCommit}
              style={{
                flexShrink: 0,
                padding: compact ? "2px 7px" : "3px 8px",
                borderRadius: 6,
                border: "1px solid var(--border-hairline, rgba(148,163,184,0.28))",
                background: "transparent",
                color: "var(--ink-secondary, #6b7280)",
                fontSize: compact ? 11 : 11.5,
                fontWeight: 500,
                cursor: "pointer",
                lineHeight: 1.45,
              }}
            >
              提交
            </button>
          )}
          {onMerge && (
            <button
              type="button"
              onClick={onMerge}
              style={{
                flexShrink: 0,
                padding: compact ? "2px 7px" : "3px 8px",
                borderRadius: 6,
                border: "1px solid var(--border-hairline, rgba(148,163,184,0.28))",
                background: "transparent",
                color: "var(--ink-secondary, #6b7280)",
                fontSize: compact ? 11 : 11.5,
                fontWeight: 500,
                cursor: "pointer",
                lineHeight: 1.45,
              }}
            >
              合并
            </button>
          )}
          {onCleanup && (
            <button
              type="button"
              onClick={onCleanup}
              style={{
                flexShrink: 0,
                padding: compact ? "2px 7px" : "3px 8px",
                borderRadius: 6,
                border: "1px solid var(--border-hairline, rgba(148,163,184,0.28))",
                background: "transparent",
                color: "var(--status-danger, #dc2626)",
                fontSize: compact ? 11 : 11.5,
                fontWeight: 500,
                cursor: "pointer",
                lineHeight: 1.45,
              }}
            >
              清理
            </button>
          )}
          <button
            type="button"
            onClick={() => {
              if (onReviewAll) {
                onReviewAll(changes);
              } else {
                setOpen((prev) => !prev);
              }
            }}
            style={{
              flexShrink: 0,
              padding: compact ? "2px 8px" : "3px 10px",
              borderRadius: 6,
              border: "1px solid var(--border-hairline, rgba(148,163,184,0.32))",
              background: "var(--bg-elevated, rgba(255,255,255,0.06))",
              color: "var(--ink-primary, inherit)",
              fontSize: compact ? 11 : 11.5,
              fontWeight: 500,
              cursor: "pointer",
              lineHeight: 1.45,
            }}
          >
            Review
          </button>
        </div>
      </div>

      {open && (
        <div
          style={{
            borderTop: "1px solid var(--border-hairline, rgba(148,163,184,0.20))",
            padding: compact ? "3px 0" : "4px 0",
            display: "flex",
            flexDirection: "column",
          }}
        >
          {changes.map((item) => {
            const content = (
              <>
                <span
                  style={{
                    fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                    overflow: "hidden",
                    textOverflow: "ellipsis",
                    whiteSpace: "nowrap",
                    minWidth: 0,
                    flex: 1,
                    textAlign: "left",
                  }}
                  title={item.path}
                >
                  {item.path}
                </span>
                <span
                  style={{
                    fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                    fontVariantNumeric: "tabular-nums",
                    color: "var(--status-ok, #15803d)",
                    flexShrink: 0,
                  }}
                >
                  +{Math.max(0, item.additions)}
                </span>
                <span
                  style={{
                    fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                    fontVariantNumeric: "tabular-nums",
                    color: "var(--status-danger, #dc2626)",
                    flexShrink: 0,
                  }}
                >
                  -{Math.max(0, item.deletions)}
                </span>
              </>
            );

            if (onOpenFile) {
              return (
                <button
                  key={item.path}
                  type="button"
                  onClick={() => onOpenFile(item.path)}
                  style={{
                    display: "flex",
                    alignItems: "center",
                    gap: 8,
                    padding: compact ? "3px 8px" : "4px 10px",
                    border: "none",
                    background: "transparent",
                    color: "var(--ink-secondary, inherit)",
                    fontSize: compact ? 11 : 11.5,
                    cursor: "pointer",
                    minWidth: 0,
                  }}
                >
                  {content}
                </button>
              );
            }

            return (
              <div
                key={item.path}
                style={{
                  display: "flex",
                  alignItems: "center",
                  gap: 8,
                  padding: compact ? "3px 8px" : "4px 10px",
                  color: "var(--ink-secondary, inherit)",
                  fontSize: compact ? 11 : 11.5,
                  minWidth: 0,
                }}
              >
                {content}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
};

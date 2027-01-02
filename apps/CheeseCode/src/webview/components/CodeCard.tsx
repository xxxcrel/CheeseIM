import React, { useMemo, useState } from "react";
import type { MessageProjection } from "../../shared/events";
import { formatDiffHunkHeader, parseShareMessage } from "../../shared/shareFormat";
import { highlightCode } from "../highlighter";

export interface CodeCardProps {
  message: MessageProjection;
  onLocate: (ref: { serverMsgId?: string; localId: string }) => void;
}

const VARIANT_LABELS: Record<"commit" | "snapshot" | "snippet", string> = {
  commit: "提交",
  snapshot: "工作区快照",
  snippet: "仅片段",
};

const DIFF_SOURCE_LABELS: Record<"working" | "staged" | "commits", string> = {
  working: "工作树",
  staged: "暂存区",
  commits: "提交对比",
};

async function copyToClipboard(text: string): Promise<boolean> {
  try {
    if (
      typeof navigator !== "undefined" &&
      navigator.clipboard &&
      typeof navigator.clipboard.writeText === "function"
    ) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall through to execCommand fallback.
  }

  try {
    const textarea = document.createElement("textarea");
    textarea.value = text;
    textarea.setAttribute("readonly", "true");
    textarea.style.position = "fixed";
    textarea.style.left = "-9999px";
    textarea.style.opacity = "0";
    document.body.appendChild(textarea);
    textarea.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(textarea);
    return ok;
  } catch {
    return false;
  }
}

export const CodeCard: React.FC<CodeCardProps> = ({ message, onLocate }) => {
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  const parsed = useMemo(() => {
    if (message.revoked) {
      return null;
    }
    return parseShareMessage(message.text);
  }, [message.revoked, message.text]);

  const highlightedLines = useMemo(() => {
    if (!parsed || parsed.kind !== "code") {
      return null;
    }
    return highlightCode(parsed.body, parsed.lang);
  }, [parsed]);

  if (!parsed) {
    return null;
  }

  const handleCopy = async (key: string, text: string) => {
    const ok = await copyToClipboard(text);
    if (ok) {
      setCopiedKey(key);
      window.setTimeout(() => {
        setCopiedKey((prev) => (prev === key ? null : prev));
      }, 1500);
    }
  };

  const handleLocate = () => {
    const ref: { serverMsgId?: string; localId: string } = {
      localId: message.localId,
    };
    if (message.serverMsgId) {
      ref.serverMsgId = message.serverMsgId;
    }
    onLocate(ref);
  };

  if (parsed.kind === "code") {
    const canLocate = parsed.variant === "commit" || parsed.variant === "snapshot";
    const startLineNum = canLocate ? parsed.range.startLine : 1;
    const shortRev = parsed.variant === "commit" ? parsed.rev.slice(0, 7) : null;

    return (
      <div className="share-card code-card" data-variant={parsed.variant}>
        <div className="share-card-header">
          <div className="share-card-badges">
            <span className="badge badge-lang">{parsed.lang}</span>
            <span className={`badge badge-variant badge-variant-${parsed.variant}`}>
              {VARIANT_LABELS[parsed.variant]}
            </span>
            {shortRev && <span className="badge badge-rev">{shortRev}</span>}
          </div>
          {canLocate && (
            <div className="share-card-meta">
              <span className="share-card-repo" title={parsed.repo}>
                {parsed.repo}
              </span>
              <span className="share-card-sep">·</span>
              <span className="share-card-path" title={parsed.path}>
                {parsed.path}
              </span>
              <span className="share-card-sep">·</span>
              <span className="share-card-lines">{parsed.displayLines}</span>
            </div>
          )}
        </div>

        <pre className="code-card-pre">
          <code className="code-card-code">
            {highlightedLines?.map((tokens, lineIdx) => (
              <div className="code-line" key={lineIdx}>
                <span className="code-line-num" aria-hidden="true">
                  {startLineNum + lineIdx}
                </span>
                <span className="code-line-content">
                  {tokens.map((tok, tokIdx) => (
                    <span className={`tok-${tok.type}`} key={tokIdx}>
                      {tok.text}
                    </span>
                  ))}
                  {tokens.length === 0 ? "\n" : null}
                </span>
              </div>
            ))}
          </code>
        </pre>

        <div className="share-card-actions">
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={() => handleCopy("snippet", parsed.body)}
          >
            {copiedKey === "snippet" ? "已复制" : "复制片段"}
          </button>
          {canLocate && (
            <button
              type="button"
              className="btn-secondary btn-xs"
              onClick={handleLocate}
            >
              定位代码
            </button>
          )}
        </div>
      </div>
    );
  }

  if (parsed.kind === "commit") {
    const shortRev = parsed.rev.slice(0, 7);
    return (
      <div className="share-card commit-card">
        <div className="share-card-header">
          <div className="share-card-badges">
            <span className="badge badge-variant badge-variant-commit">提交</span>
            <span className="badge badge-rev">{shortRev}</span>
          </div>
          <div className="share-card-meta">
            <span className="share-card-repo" title={parsed.repo}>
              {parsed.repo}
            </span>
          </div>
        </div>
        <div className="commit-card-subject">{parsed.subject}</div>
        <div className="share-card-actions">
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={() => handleCopy("rev", parsed.rev)}
          >
            {copiedKey === "rev" ? "已复制 ID" : "复制完整 ID"}
          </button>
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={handleLocate}
          >
            查看提交
          </button>
        </div>
      </div>
    );
  }

  if (parsed.kind === "diff") {
    const hunkHeader = formatDiffHunkHeader(
      parsed.oldStart,
      parsed.oldLines,
      parsed.newStart,
      parsed.newLines,
    );
    const pathLabel =
      parsed.oldPath === parsed.newPath
        ? parsed.newPath
        : `${parsed.oldPath} -> ${parsed.newPath}`;
    const revLabel =
      parsed.baseRev && parsed.headRev
        ? `${parsed.baseRev.slice(0, 7)}..${parsed.headRev.slice(0, 7)}`
        : parsed.baseRev
          ? parsed.baseRev.slice(0, 7)
          : null;
    const diffLines = parsed.body.split("\n");

    return (
      <div className="share-card diff-card" data-source={parsed.source}>
        <div className="share-card-header">
          <div className="share-card-badges">
            <span className="badge badge-diff">Diff</span>
            <span className="badge">{DIFF_SOURCE_LABELS[parsed.source]}</span>
            {revLabel && <span className="badge badge-rev">{revLabel}</span>}
          </div>
          <div className="share-card-meta">
            {parsed.repo && (
              <>
                <span className="share-card-repo" title={parsed.repo}>
                  {parsed.repo}
                </span>
                <span className="share-card-sep">·</span>
              </>
            )}
            <span className="share-card-path" title={pathLabel}>
              {pathLabel}
            </span>
          </div>
        </div>

        <pre className="code-card-pre diff-card-pre">
          <code className="code-card-code">
            <div className="diff-line diff-hunk-header">{hunkHeader}</div>
            {diffLines.map((line, idx) => {
              const cls = line.startsWith("+")
                ? "diff-line diff-line-add"
                : line.startsWith("-")
                  ? "diff-line diff-line-del"
                  : "diff-line diff-line-ctx";
              return (
                <div className={cls} key={idx}>
                  {line}
                </div>
              );
            })}
          </code>
        </pre>

        <div className="share-card-actions">
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={() => handleCopy("diff", `${hunkHeader}\n${parsed.body}`)}
          >
            {copiedKey === "diff" ? "已复制" : "复制 Diff"}
          </button>
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={handleLocate}
          >
            查看对比
          </button>
        </div>
      </div>
    );
  }

  // kind === "log"
  return (
    <div className="share-card log-card">
      <div className="share-card-header">
        <div className="share-card-badges">
          <span className="badge badge-log">脱敏日志</span>
        </div>
      </div>
      <pre className="code-card-pre log-card-pre">
        <code className="code-card-code">{parsed.body}</code>
      </pre>
      <div className="share-card-actions">
        <button
          type="button"
          className="btn-secondary btn-xs"
          onClick={() => handleCopy("log", parsed.body)}
        >
          {copiedKey === "log" ? "已复制" : "复制日志"}
        </button>
      </div>
    </div>
  );
};

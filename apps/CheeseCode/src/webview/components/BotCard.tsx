import React, { useMemo, useState } from "react";
import {
  AgentChangesSummaryBar,
  AgentMarkdown,
  AgentStepsDisclosure,
  type AgentFileChange,
  type FileLinkTarget,
} from "@cheeseim/ui/primitives";
import {
  parseBotCardMessage,
  parseSafeCardLines,
  type CardTemplate,
  type InlineCardToken,
} from "../../shared/cardFormat";
import {
  isTrustedCiSender,
  normalizeTrustedBotUserIds,
} from "../../shared/ciFormat";
import { parseTrustedHostingUrl } from "../../shared/linkParser";
import type { MessageProjection } from "../../shared/events";
import {
  IconAlertTriangle,
  IconBarChart,
  IconCheck,
  IconCopy,
  IconExternalLink,
  IconLayers,
  IconSparkles,
} from "./Icons";

export interface BotCardProps {
  message: MessageProjection;
  trustedBotUserIds?: string[];
  trustedDomains?: string[];
  onOpenExternalLink: (url: string) => void;
  onOpenFileLink?: (target: FileLinkTarget) => void;
  onReviewAgentChanges?: (paths: string[]) => void;
  onExecuteCommand?: (command: string, replyToServerMsgId?: string) => void;
  onCopyText: (text: string) => void;
}

function renderTemplateIcon(template: CardTemplate) {
  switch (template) {
    case "alert":
      return <IconAlertTriangle size={14} />;
    case "release":
      return <IconSparkles size={14} />;
    case "digest":
      return <IconBarChart size={14} />;
    case "custom":
    default:
      return <IconLayers size={14} />;
  }
}

function renderInlineTokens(tokens: InlineCardToken[]) {
  return tokens.map((tok, idx) => {
    if (tok.type === "bold") {
      return <strong key={idx}>{tok.text}</strong>;
    }
    if (tok.type === "code") {
      return (
        <code key={idx} className="bot-card-inline-code">
          {tok.text}
        </code>
      );
    }
    return <React.Fragment key={idx}>{tok.text}</React.Fragment>;
  });
}

/**
 * 渲染可信 `[CheeseIM Card v1]` 通知卡片；带 `taskId` 的 Agent 消息采用原生轻排版与 `AgentMarkdown`。
 */
export const BotCard: React.FC<BotCardProps> = ({
  message,
  trustedBotUserIds,
  trustedDomains,
  onOpenExternalLink,
  onOpenFileLink,
  onReviewAgentChanges,
  onExecuteCommand,
  onCopyText,
}) => {
  const [copied, setCopied] = useState(false);
  const [confirmCmd, setConfirmCmd] = useState<string | null>(null);
  const [sentCmd, setSentCmd] = useState<string | null>(null);

  const allowlist = useMemo(
    () => normalizeTrustedBotUserIds(trustedBotUserIds),
    [trustedBotUserIds],
  );
  const parsed = useMemo(() => {
    if (message.revoked) return null;
    return parseBotCardMessage(message.text);
  }, [message.revoked, message.text]);

  const trusted = useMemo(
    () => isTrustedCiSender(message.senderId, allowlist),
    [message.senderId, allowlist],
  );

  const safeActions = useMemo(() => {
    if (!parsed) return [];
    const out: Array<
      | { kind: "url"; label: string; url: string }
      | { kind: "command"; label: string; command: string }
    > = [];
    for (const action of parsed.actions) {
      if (action.command) {
        out.push({ kind: "command", label: action.label, command: action.command });
        continue;
      }
      const checked = parseTrustedHostingUrl(action.url, trustedDomains);
      if (checked) {
        out.push({ kind: "url", label: action.label, url: checked.url });
      }
    }
    return out;
  }, [parsed, trustedDomains]);

  const bodyLines = useMemo(
    () => (parsed?.body ? parseSafeCardLines(parsed.body) : []),
    [parsed?.body],
  );

  const handleCommandClick = (command: string) => {
    if (!onExecuteCommand) return;
    const isHighRisk = /^\/agent\s+approve\b/i.test(command);
    if (isHighRisk && confirmCmd !== command) {
      setConfirmCmd(command);
      window.setTimeout(() => {
        setConfirmCmd((prev) => (prev === command ? null : prev));
      }, 4000);
      return;
    }
    setConfirmCmd(null);
    setSentCmd(command);
    onExecuteCommand(command, message.serverMsgId);
    window.setTimeout(() => {
      setSentCmd((prev) => (prev === command ? null : prev));
    }, 2000);
  };

  if (!parsed) return null;
  if (allowlist.length > 0 && !trusted) {
    return null;
  }

  const handleCopy = () => {
    const content = [parsed.title, parsed.subtitle, parsed.body]
      .filter(Boolean)
      .join("\n");
    onCopyText(content);
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1200);
  };

  // Native AI Agent conversational rendering for cards carrying a taskId.
  if (parsed.taskId) {
    const status = parsed.status || "succeeded";
    if (status === "running") {
      return (
        <div className="agent-running-shell" data-agent-status="running">
          {parsed.steps.length > 0 ? (
            <AgentStepsDisclosure steps={parsed.steps} running compact />
          ) : (
            <div className="agent-running-bar">
              <span className="agent-pulse-dot" aria-hidden="true" />
              <span className="agent-running-title">{parsed.title}</span>
              {parsed.subtitle && (
                <span className="agent-running-sub" title={parsed.subtitle}>
                  {parsed.subtitle}
                </span>
              )}
            </div>
          )}
          {safeActions
            .filter((a) => a.kind === "command")
            .map((act) => (
              <button
                key={act.command}
                type="button"
                className="btn-secondary btn-xs"
                disabled={!onExecuteCommand}
                onClick={() => handleCommandClick(act.command)}
              >
                {sentCmd === act.command ? "已发送" : act.label}
              </button>
            ))}
        </div>
      );
    }

    const openFileByPath = onOpenFileLink
      ? (filePath: string) =>
          onOpenFileLink({
            label: filePath,
            rawHref: filePath,
            path: filePath,
            ext: filePath.includes(".")
              ? filePath.split(".").pop()?.toLowerCase() || ""
              : "",
          })
      : undefined;
    const handleReviewAll = onReviewAgentChanges
      ? (changes: AgentFileChange[]) =>
          onReviewAgentChanges(changes.map((c) => c.path))
      : undefined;

    return (
      <div className="agent-reply-shell" data-agent-status={status}>
        <div className="agent-reply-meta">
          <span
            className={`agent-status-dot agent-status-${status}`}
            aria-hidden="true"
          />
          <span className="agent-reply-title">{parsed.title}</span>
          {parsed.subtitle && (
            <span className="agent-reply-elapsed">{parsed.subtitle}</span>
          )}
        </div>

        {parsed.steps.length > 0 && (
          <AgentStepsDisclosure steps={parsed.steps} running={false} compact />
        )}

        {parsed.body && (
          <div className="agent-reply-body">
            <AgentMarkdown
              content={parsed.body}
              onOpenFileLink={onOpenFileLink}
              onOpenExternalLink={onOpenExternalLink}
              onCopyText={onCopyText}
              compact
            />
          </div>
        )}

        {parsed.changes.length > 0 && (
          <AgentChangesSummaryBar
            changes={parsed.changes}
            onOpenFile={openFileByPath}
            onReviewAll={handleReviewAll}
            compact
          />
        )}

        {(status === "waiting_approval" || safeActions.length > 0) && (
          <div className="agent-approval-bar">
            {safeActions.map((act) =>
              act.kind === "command" ? (
                <button
                  key={act.command}
                  type="button"
                  className={
                    /^\/agent\s+approve\b/i.test(act.command) ||
                    confirmCmd === act.command
                      ? "btn-primary btn-xs rich-card-cmd-btn"
                      : "btn-secondary btn-xs rich-card-cmd-btn"
                  }
                  disabled={!onExecuteCommand}
                  onClick={() => handleCommandClick(act.command)}
                  title={act.command}
                >
                  <span>
                    {sentCmd === act.command
                      ? "已发送"
                      : confirmCmd === act.command
                        ? `确认${act.label}?`
                        : act.label}
                  </span>
                </button>
              ) : (
                <button
                  key={act.url}
                  type="button"
                  className="btn-secondary btn-xs link-card-btn"
                  onClick={() => onOpenExternalLink(act.url)}
                  title={act.url}
                >
                  <IconExternalLink size={12} />
                  <span>{act.label}</span>
                </button>
              ),
            )}
          </div>
        )}
      </div>
    );
  }

  return (
    <div
      className={`rich-card rich-card-tone-${parsed.tone}`}
      data-card-template={parsed.template}
      data-card-tone={parsed.tone}
    >
      <div className="rich-card-header">
        <div className="rich-card-title-row">
          <span className="rich-card-icon" aria-hidden="true">
            {renderTemplateIcon(parsed.template)}
          </span>
          <span className="rich-card-title">{parsed.title}</span>
          {parsed.badge && (
            <span className="badge rich-card-badge">{parsed.badge}</span>
          )}
          {allowlist.length === 0 && (
            <span className="badge ci-unverified-badge">未配置可信 Bot</span>
          )}
        </div>
        {parsed.subtitle && (
          <div className="rich-card-subtitle">{parsed.subtitle}</div>
        )}
      </div>

      {parsed.metrics.length > 0 && (
        <div className="rich-card-metrics">
          {parsed.metrics.map((m, idx) => (
            <div className="rich-card-metric" key={idx}>
              <span className="rich-card-metric-value">{m.value}</span>
              <span className="rich-card-metric-label">{m.label}</span>
            </div>
          ))}
        </div>
      )}

      {parsed.fields.length > 0 && (
        <div className="rich-card-fields">
          {parsed.fields.map((f, idx) => (
            <div className="rich-card-field" key={idx}>
              <span className="rich-card-field-key">{f.key}</span>
              <span className="rich-card-field-val" title={f.value}>
                {f.value}
              </span>
            </div>
          ))}
        </div>
      )}

      {bodyLines.length > 0 && (
        <div className="rich-card-body">
          {bodyLines.map((line, idx) => {
            if (line.kind === "empty") {
              return <div className="rich-card-spacer" key={idx} />;
            }
            if (line.kind === "bullet") {
              return (
                <div className="rich-card-bullet" key={idx}>
                  <span className="rich-card-bullet-dot" aria-hidden="true">
                    •
                  </span>
                  <span>{renderInlineTokens(line.tokens)}</span>
                </div>
              );
            }
            return (
              <div className="rich-card-line" key={idx}>
                {renderInlineTokens(line.tokens)}
              </div>
            );
          })}
        </div>
      )}

      <div className="rich-card-actions">
        <button
          type="button"
          className="btn-secondary btn-xs link-card-btn"
          onClick={handleCopy}
        >
          {copied ? <IconCheck size={12} /> : <IconCopy size={12} />}
          <span>{copied ? "已复制" : "复制内容"}</span>
        </button>
        {safeActions.map((act) =>
          act.kind === "command" ? (
            <button
              key={act.command}
              type="button"
              className={
                /^\/agent\s+approve\b/i.test(act.command) || confirmCmd === act.command
                  ? "btn-primary btn-xs rich-card-cmd-btn"
                  : "btn-secondary btn-xs rich-card-cmd-btn"
              }
              disabled={!onExecuteCommand}
              onClick={() => handleCommandClick(act.command)}
              title={act.command}
            >
              <span>
                {sentCmd === act.command
                  ? "已发送"
                  : confirmCmd === act.command
                    ? `确认${act.label}?`
                    : act.label}
              </span>
            </button>
          ) : (
            <button
              key={act.url}
              type="button"
              className="btn-secondary btn-xs link-card-btn"
              onClick={() => onOpenExternalLink(act.url)}
              title={act.url}
            >
              <IconExternalLink size={12} />
              <span>{act.label}</span>
            </button>
          ),
        )}
      </div>
    </div>
  );
};

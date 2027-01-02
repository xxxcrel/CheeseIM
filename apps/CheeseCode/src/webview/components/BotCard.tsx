import React, { useMemo, useState } from "react";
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
 * 渲染可信 `[CheeseIM Card v1]` 富文本通知卡片（纯文本节点渲染，零 raw HTML）。
 */
export const BotCard: React.FC<BotCardProps> = ({
  message,
  trustedBotUserIds,
  trustedDomains,
  onOpenExternalLink,
  onCopyText,
}) => {
  const [copied, setCopied] = useState(false);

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
    const out: Array<{ label: string; url: string }> = [];
    for (const action of parsed.actions) {
      const checked = parseTrustedHostingUrl(action.url, trustedDomains);
      if (checked) {
        out.push({ label: action.label, url: checked.url });
      }
    }
    return out;
  }, [parsed, trustedDomains]);

  const bodyLines = useMemo(
    () => (parsed?.body ? parseSafeCardLines(parsed.body) : []),
    [parsed?.body],
  );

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
        {safeActions.map((act) => (
          <button
            key={act.url}
            type="button"
            className="btn-secondary btn-xs rich-card-action-btn"
            onClick={() => onOpenExternalLink(act.url)}
            title={act.url}
          >
            <IconExternalLink size={12} />
            <span>{act.label}</span>
          </button>
        ))}
      </div>
    </div>
  );
};

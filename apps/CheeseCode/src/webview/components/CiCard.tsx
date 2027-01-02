import React, { useMemo, useState } from "react";
import {
  BotBrandIcon,
  resolveBotIconPreset,
} from "@cheeseim/ui/primitives";
import {
  isTrustedCiSender,
  normalizeTrustedBotUserIds,
  parseCiMessage,
  type CiStatus,
} from "../../shared/ciFormat";
import { parseTrustedHostingLink } from "../../shared/linkParser";
import type { MessageProjection } from "../../shared/events";
import {
  IconActivity,
  IconCheck,
  IconCopy,
  IconExternalLink,
} from "./Icons";

export const CI_STATUS_LABELS: Record<CiStatus, string> = {
  failed: "失败",
  recovered: "已恢复",
  succeeded: "通过",
  running: "运行中",
  cancelled: "已取消",
};

const CI_STATUS_TONE: Record<CiStatus, string> = {
  failed: "rose",
  recovered: "emerald",
  succeeded: "emerald",
  running: "amber",
  cancelled: "slate",
};

export interface CiCardProps {
  message: MessageProjection;
  trustedBotUserIds?: string[];
  trustedDomains?: string[];
  onOpenExternalLink: (url: string) => void;
  onCopyText: (text: string) => void;
}

/**
 * 渲染可信 `[CheeseIM CI v1]` 通知卡片（左侧 3px 语义色条 + 柔和顶部 Banner + 2×2 元数据网格）。
 * 当配置了 `trustedBotUserIds` 且发送者不在白名单时返回 null，由上层按普通文本展示。
 */
export const CiCard: React.FC<CiCardProps> = ({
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
    return parseCiMessage(message.text);
  }, [message.revoked, message.text]);

  const trusted = useMemo(
    () => isTrustedCiSender(message.senderId, allowlist),
    [message.senderId, allowlist],
  );

  const verifiedUrl = useMemo(() => {
    if (!parsed?.url) return null;
    return parseTrustedHostingLink(parsed.url, trustedDomains)?.url ?? null;
  }, [parsed?.url, trustedDomains]);

  if (!parsed) return null;
  if (allowlist.length > 0 && !trusted) {
    return null;
  }

  const handleCopy = () => {
    const summary = parsed.body || `${parsed.pipeline} · ${CI_STATUS_LABELS[parsed.status]}`;
    onCopyText(summary);
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1200);
  };

  const tone = CI_STATUS_TONE[parsed.status];
  const hasGrid = Boolean(
    parsed.branch || parsed.rev || parsed.duration || parsed.version !== undefined,
  );

  return (
    <div
      className={`rich-card ci-card rich-card-tone-${tone}`}
      data-ci-status={parsed.status}
    >
      <div className="rich-card-header">
        <div className="rich-card-title-row">
          <span className={`badge ci-status-badge ci-status-${parsed.status}`}>
            <IconActivity size={11} />
            <span>{CI_STATUS_LABELS[parsed.status]}</span>
          </span>
          <span className="rich-card-title">{parsed.pipeline}</span>
          <span className="badge ci-source-badge">
            <BotBrandIcon
              preset={resolveBotIconPreset({
                source: parsed.source,
                userId: message.senderId,
                displayName: message.senderName,
              })}
              size={11}
            />
            <span>{parsed.source}</span>
          </span>
          {allowlist.length === 0 && (
            <span className="badge ci-unverified-badge">未配置可信 Bot</span>
          )}
        </div>
        <div className="rich-card-subtitle" title={parsed.project}>
          {parsed.project} · {parsed.run}
        </div>
      </div>

      {hasGrid && (
        <div className="rich-card-fields ci-meta-grid">
          <div className="rich-card-field">
            <span className="rich-card-field-key">分支</span>
            <span className="rich-card-field-val">{parsed.branch || "—"}</span>
          </div>
          <div className="rich-card-field">
            <span className="rich-card-field-key">提交</span>
            <span className="rich-card-field-val rich-card-mono">
              {parsed.rev ? parsed.rev.slice(0, 7) : "—"}
            </span>
          </div>
          <div className="rich-card-field">
            <span className="rich-card-field-key">耗时</span>
            <span className="rich-card-field-val">{parsed.duration || "—"}</span>
          </div>
          <div className="rich-card-field">
            <span className="rich-card-field-key">版本</span>
            <span className="rich-card-field-val rich-card-mono">
              {parsed.version !== undefined ? `v${parsed.version}` : "—"}
            </span>
          </div>
        </div>
      )}

      {parsed.body && (
        <pre className="code-card-pre ci-card-pre">
          <code className="code-card-code">{parsed.body}</code>
        </pre>
      )}

      <div className="rich-card-actions">
        <button
          type="button"
          className="btn-secondary btn-xs link-card-btn"
          onClick={handleCopy}
        >
          {copied ? <IconCheck size={12} /> : <IconCopy size={12} />}
          <span>{copied ? "已复制" : "复制摘要"}</span>
        </button>
        {verifiedUrl && (
          <button
            type="button"
            className="btn-secondary btn-xs rich-card-action-btn"
            onClick={() => onOpenExternalLink(verifiedUrl)}
            title={verifiedUrl}
          >
            <IconExternalLink size={12} />
            <span>查看构建</span>
          </button>
        )}
      </div>
    </div>
  );
};

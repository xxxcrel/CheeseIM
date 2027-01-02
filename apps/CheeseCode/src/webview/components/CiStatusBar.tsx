import React, { useMemo } from "react";
import {
  aggregateCiPipelines,
  type CiPipelineSummary,
} from "../../shared/ciFormat";
import { parseTrustedHostingLink } from "../../shared/linkParser";
import type { MessageProjection } from "../../shared/events";
import { CI_STATUS_LABELS } from "./CiCard";

export interface CiStatusBarProps {
  messages: MessageProjection[];
  trustedBotUserIds?: string[];
  trustedDomains?: string[];
  onJumpToMessage: (localId: string) => void;
  onOpenExternalLink: (url: string) => void;
}

/**
 * 会话顶部流水线聚合状态条；仅展示包含可靠正整数 `version` 的可信 CI 状态。
 */
export const CiStatusBar: React.FC<CiStatusBarProps> = ({
  messages,
  trustedBotUserIds,
  trustedDomains,
  onJumpToMessage,
  onOpenExternalLink,
}) => {
  const pipelines = useMemo(
    () => aggregateCiPipelines(messages, trustedBotUserIds),
    [messages, trustedBotUserIds],
  );

  if (pipelines.length === 0) {
    return null;
  }

  const handleClick = (p: CiPipelineSummary) => {
    const verifiedUrl = p.url
      ? parseTrustedHostingLink(p.url, trustedDomains)?.url
      : null;
    if (verifiedUrl) {
      onOpenExternalLink(verifiedUrl);
      return;
    }
    onJumpToMessage(p.localId);
  };

  return (
    <div className="ci-status-bar" aria-label="CI 流水线状态">
      {pipelines.map((p) => (
        <button
          key={p.key}
          type="button"
          className={`ci-status-chip ci-chip-${p.currentStatus}`}
          onClick={() => handleClick(p)}
          title={`${p.project} · ${p.pipeline} · ${CI_STATUS_LABELS[p.currentStatus]} v${p.version}`}
        >
          <span className="ci-chip-dot" aria-hidden="true" />
          <span className="ci-chip-name">{p.pipeline}</span>
          <span className="ci-chip-meta">
            {CI_STATUS_LABELS[p.currentStatus]} v{p.version}
          </span>
        </button>
      ))}
    </div>
  );
};

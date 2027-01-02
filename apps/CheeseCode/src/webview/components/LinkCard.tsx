import React, { useMemo, useState } from "react";
import {
  extractTrustedHostingLinks,
  type TrustedHostingLink,
} from "../../shared/linkParser";
import {
  IconCheck,
  IconCopy,
  IconExternalLink,
  IconGitPullRequest,
  IconCircleDot,
} from "./Icons";

export interface LinkCardListProps {
  text: string;
  trustedDomains?: string[];
  activeRepoKey?: string;
  onOpenExternalLink: (url: string) => void;
  onCopyText: (text: string) => void;
}

const LinkCardItem: React.FC<{
  link: TrustedHostingLink;
  isCurrentRepo: boolean;
  onOpenExternalLink: (url: string) => void;
  onCopyText: (text: string) => void;
}> = ({ link, isCurrentRepo, onOpenExternalLink, onCopyText }) => {
  const [copied, setCopied] = useState(false);

  const handleCopy = () => {
    onCopyText(link.url);
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1200);
  };

  const isIssue = link.kind === "issue";

  return (
    <div className="link-card" data-link-kind={link.kind}>
      <div className="link-card-main">
        <span className="link-card-icon" aria-hidden="true">
          {isIssue ? (
            <IconCircleDot size={14} />
          ) : (
            <IconGitPullRequest size={14} />
          )}
        </span>
        <div className="link-card-meta">
          <div className="link-card-title-row">
            <span className="badge badge-link-kind">{link.label}</span>
            {isCurrentRepo && (
              <span className="badge badge-amber-soft">当前项目</span>
            )}
          </div>
          <span className="link-card-repo" title={link.url}>
            {link.repoKey}
          </span>
        </div>
      </div>
      <div className="link-card-actions">
        <button
          type="button"
          className="btn-secondary btn-xs link-card-btn"
          onClick={handleCopy}
          title="复制链接"
        >
          {copied ? <IconCheck size={12} /> : <IconCopy size={12} />}
          <span>{copied ? "已复制" : "复制链接"}</span>
        </button>
        <button
          type="button"
          className="btn-secondary btn-xs link-card-btn link-card-open-btn"
          onClick={() => onOpenExternalLink(link.url)}
          title={link.url}
        >
          <IconExternalLink size={12} />
          <span>打开链接</span>
        </button>
      </div>
    </div>
  );
};

/**
 * 渲染消息正文下方识别到的受信任托管平台 PR / MR / Issue 卡片。
 */
export const LinkCardList: React.FC<LinkCardListProps> = ({
  text,
  trustedDomains,
  activeRepoKey,
  onOpenExternalLink,
  onCopyText,
}) => {
  const links = useMemo(
    () => extractTrustedHostingLinks(text, trustedDomains),
    [text, trustedDomains],
  );
  if (links.length === 0) {
    return null;
  }
  return (
    <div className="link-card-list" aria-label="关联 PR / Issue 链接">
      {links.map((link) => (
        <LinkCardItem
          key={link.url}
          link={link}
          isCurrentRepo={Boolean(activeRepoKey && activeRepoKey === link.repoKey)}
          onOpenExternalLink={onOpenExternalLink}
          onCopyText={onCopyText}
        />
      ))}
    </div>
  );
};

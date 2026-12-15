import React from 'react';
import { translate } from '@docusaurus/Translate';

export type DocStatus = 'implemented' | 'validated' | 'experimental' | 'planned';

interface StatusBadgeProps {
  status: DocStatus;
  label?: string;
}

const STATUS_META: Record<DocStatus, { id: string; message: string }> = {
  implemented: { id: 'status.implemented', message: '已实现' },
  validated: { id: 'status.validated', message: '已验证' },
  experimental: { id: 'status.experimental', message: '实验性' },
  planned: { id: 'status.planned', message: '规划中' },
};

/**
 * 统一标注文档对应能力的工程成熟度，明确区分已实现、已实测验证、实验性与规划中。
 */
export default function StatusBadge({ status, label }: StatusBadgeProps): React.JSX.Element {
  const displayLabel = label ?? translate(STATUS_META[status]);
  return (
    <span className={`cheese-status-badge cheese-status-badge--${status}`}>
      <span className="cheese-status-dot" aria-hidden="true" />
      {displayLabel}
    </span>
  );
}

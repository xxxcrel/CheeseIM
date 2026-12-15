import React from 'react';

export type DocStatus = 'implemented' | 'validated' | 'experimental' | 'planned';

interface StatusBadgeProps {
  status: DocStatus;
  label?: string;
}

const DEFAULT_LABELS: Record<DocStatus, string> = {
  implemented: 'Implemented',
  validated: 'Validated',
  experimental: 'Experimental',
  planned: 'Planned',
};

/**
 * 统一标注文档对应能力的工程成熟度，明确区分已实现、已实测验证、实验性与规划中。
 */
export default function StatusBadge({ status, label }: StatusBadgeProps): React.JSX.Element {
  return (
    <span className={`cheese-status-badge cheese-status-badge--${status}`}>
      <span className="cheese-status-dot" aria-hidden="true" />
      {label ?? DEFAULT_LABELS[status]}
    </span>
  );
}

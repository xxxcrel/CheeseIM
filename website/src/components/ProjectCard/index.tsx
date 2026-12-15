import React from 'react';
import Link from '@docusaurus/Link';
import StatusBadge, { type DocStatus } from '../StatusBadge';

export interface ProjectCardProps {
  badge?: string;
  status?: DocStatus;
  title: string;
  description: string;
  to: string;
  linkLabel?: string;
}

export default function ProjectCard({
  badge,
  status,
  title,
  description,
  to,
  linkLabel = '查看文档 →',
}: ProjectCardProps): React.JSX.Element {
  return (
    <article className="home-card">
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.5rem' }}>
        {badge ? <span className="home-card__icon">{badge}</span> : <span />}
        {status ? <StatusBadge status={status} /> : null}
      </div>
      <h3 className="home-card__title">{title}</h3>
      <p className="home-card__desc">{description}</p>
      <Link className="home-card__link" to={to}>
        {linkLabel}
      </Link>
    </article>
  );
}

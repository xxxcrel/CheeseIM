import React from 'react';
import { translate } from '@docusaurus/Translate';

interface ChildrenProps {
  children: React.ReactNode;
}

interface TitleChildrenProps {
  title?: string;
  children: React.ReactNode;
}

export function Intro({ children }: ChildrenProps): React.JSX.Element {
  return <div className="cheese-intro">{children}</div>;
}

export function YouWillLearn({
  title,
  children,
}: TitleChildrenProps): React.JSX.Element {
  const heading = title ?? translate({ id: 'doc.youWillLearn', message: '本页你将了解' });
  return (
    <section className="cheese-learn-card" aria-label={heading}>
      <h3 className="cheese-learn-card__title">{heading}</h3>
      {children}
    </section>
  );
}

export function DeepDive({
  title,
  children,
}: {
  title: string;
  children: React.ReactNode;
}): React.JSX.Element {
  return (
    <details className="cheese-deepdive">
      <summary>
        <span>{title}</span>
        <span className="cheese-deepdive__tag">
          {translate({ id: 'doc.deepDiveTag', message: '深入解析' })}
        </span>
      </summary>
      <div className="cheese-deepdive__body">{children}</div>
    </details>
  );
}

export function Pitfall({
  title,
  children,
}: TitleChildrenProps): React.JSX.Element {
  const heading = title ?? translate({ id: 'doc.pitfall', message: '注意边界' });
  return (
    <aside className="cheese-pitfall" role="note">
      <div className="cheese-pitfall__title">{heading}</div>
      <div>{children}</div>
    </aside>
  );
}

export function Recap({
  title,
  children,
}: TitleChildrenProps): React.JSX.Element {
  const heading = title ?? translate({ id: 'doc.recap', message: '要点回顾' });
  return (
    <section className="cheese-recap-card" aria-label={heading}>
      <h3 className="cheese-recap-card__title">{heading}</h3>
      {children}
    </section>
  );
}

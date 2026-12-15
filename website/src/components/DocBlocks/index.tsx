import React from 'react';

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
  title = '本页你将了解',
  children,
}: TitleChildrenProps): React.JSX.Element {
  return (
    <section className="cheese-learn-card" aria-label={title}>
      <h3 className="cheese-learn-card__title">{title}</h3>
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
        <span className="cheese-deepdive__tag">Deep Dive</span>
      </summary>
      <div className="cheese-deepdive__body">{children}</div>
    </details>
  );
}

export function Pitfall({
  title = '注意边界',
  children,
}: TitleChildrenProps): React.JSX.Element {
  return (
    <aside className="cheese-pitfall" role="note">
      <div className="cheese-pitfall__title">{title}</div>
      <div>{children}</div>
    </aside>
  );
}

export function Recap({
  title = '要点回顾',
  children,
}: TitleChildrenProps): React.JSX.Element {
  return (
    <section className="cheese-recap-card" aria-label={title}>
      <h3 className="cheese-recap-card__title">{title}</h3>
      {children}
    </section>
  );
}

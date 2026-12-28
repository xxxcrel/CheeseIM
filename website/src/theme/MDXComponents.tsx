import React from 'react';
import { translate } from '@docusaurus/Translate';
import MDXComponents from '@theme-original/MDXComponents';
import StatusBadge from '@site/src/components/StatusBadge';
import ProjectCard from '@site/src/components/ProjectCard';
import { Intro, YouWillLearn, DeepDive, Pitfall, Recap } from '@site/src/components/DocBlocks';

/** 表格独立滚动，键盘用户可以聚焦滚动区。 */
function DocTable(props: React.ComponentProps<'table'>): React.JSX.Element {
  return (
    <div
      className="cheese-table"
      tabIndex={0}
      role="region"
      aria-label={translate({ id: 'doc.table', message: '数据表格' })}>
      <table {...props} />
    </div>
  );
}

export default {
  ...MDXComponents,
  table: DocTable,
  StatusBadge,
  ProjectCard,
  Intro,
  YouWillLearn,
  DeepDive,
  Pitfall,
  Recap,
};

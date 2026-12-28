import React, { useEffect, useId, useState } from 'react';
import { translate } from '@docusaurus/Translate';
import DesktopTOC from '@theme-original/DocItem/TOC/Desktop';

/** 窄桌面优先给图表留出空间，手动切换后保留当前页面的选择。 */
export default function DocItemTOCDesktop(): React.JSX.Element {
  const id = useId();
  const [compact, setCompact] = useState(false);
  const [expanded, setExpanded] = useState<boolean>();
  useEffect(() => {
    const media = window.matchMedia('(max-width: 1399px)');
    const update = () => setCompact(media.matches);
    update();
    media.addEventListener('change', update);
    return () => media.removeEventListener('change', update);
  }, []);

  const open = expanded ?? !compact;
  const label = open
    ? translate({ id: 'doc.toc.collapse', message: '收起本页目录' })
    : translate({ id: 'doc.toc.expand', message: '展开本页目录' });

  return (
    <div className="cheese-toc">
      <button
        type="button"
        aria-label={label}
        title={label}
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setExpanded(!open)}>
        <svg width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor"
          strokeWidth="1.6" strokeLinecap="round" aria-hidden="true">
          <path d="M3 5h14M3 10h8M3 15h14" />
          <path d={open ? 'M14 8l2 2-2 2' : 'M16 8l-2 2 2 2'} />
        </svg>
        {open && translate({ id: 'doc.toc.title', message: '本页目录' })}
      </button>
      <div id={id} hidden={!open}>
        <DesktopTOC />
      </div>
    </div>
  );
}

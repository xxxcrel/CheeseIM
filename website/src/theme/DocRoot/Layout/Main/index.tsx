import React, { type ReactNode } from 'react';
import clsx from 'clsx';
import { useDocsSidebar } from '@docusaurus/plugin-content-docs/client';
import Footer from '@theme/Footer';
import type { Props } from '@theme/DocRoot/Layout/Main';
import styles from './styles.module.css';

/**
 * 文档右侧主列容器：将正文与 Footer 置于同一纵列，保持左侧栏在文档页中始终贯通至底部。
 */
export default function DocRootLayoutMain({
  hiddenSidebarContainer,
  children,
}: Props): ReactNode {
  const sidebar = useDocsSidebar();
  return (
    <div
      className={clsx(
        styles.docMainColumn,
        !sidebar && styles.docMainColumnNoSidebar,
        sidebar && hiddenSidebarContainer && styles.docMainColumnEnhanced,
      )}>
      <main className={styles.docMainContainer}>
        <div
          className={clsx(
            'container padding-top--md padding-bottom--lg',
            styles.docItemWrapper,
            hiddenSidebarContainer && styles.docItemWrapperEnhanced,
          )}>
          {children}
        </div>
      </main>
      <Footer />
    </div>
  );
}

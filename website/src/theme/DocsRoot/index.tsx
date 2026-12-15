import React, { type ReactNode } from 'react';
import clsx from 'clsx';
import { ThemeClassNames, HtmlClassNameProvider } from '@docusaurus/theme-common';
import renderRoutes from '@docusaurus/renderRoutes';
import Layout from '@theme/Layout';
import type { Props } from '@theme/DocVersionRoot';

/**
 * 文档路由根壳层：禁用全局通栏 Footer，改由右侧文档主列渲染，使左侧栏垂直贯通到底。
 */
export default function DocsRoot(props: Props): ReactNode {
  return (
    <HtmlClassNameProvider className={clsx(ThemeClassNames.wrapper.docsPages)}>
      <Layout noFooter>{renderRoutes(props.route.routes)}</Layout>
    </HtmlClassNameProvider>
  );
}

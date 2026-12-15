import { themes as prismThemes } from 'prism-react-renderer';
import type { Config } from '@docusaurus/types';
import type * as Preset from '@docusaurus/preset-classic';

const config: Config = {
  title: 'CheeseIM Docs',
  tagline: 'Build your own Instant Messaging Platform',
  favicon: 'img/logo.svg',

  url: 'https://xxxcrel.github.io',
  baseUrl: '/CheeseIM/',

  organizationName: 'xxxcrel',
  projectName: 'CheeseIM',

  trailingSlash: false,
  onBrokenLinks: 'throw',

  i18n: {
    defaultLocale: 'zh-CN',
    locales: ['zh-CN', 'en'],
    localeConfigs: {
      'zh-CN': {
        label: '简体中文',
        htmlLang: 'zh-CN',
      },
      en: {
        label: 'English',
        htmlLang: 'en-US',
      },
    },
  },

  markdown: {
    mermaid: true,
    hooks: {
      onBrokenMarkdownLinks: 'throw',
    },
  },

  themes: [
    '@docusaurus/theme-mermaid',
    [
      '@easyops-cn/docusaurus-search-local',
      {
        hashed: true,
        language: ['zh', 'en'],
        docsRouteBasePath: '/docs',
        indexBlog: false,
        highlightSearchTermsOnTargetPage: true,
        explicitSearchResultPath: true,
      },
    ],
  ],

  presets: [
    [
      'classic',
      {
        docs: {
          sidebarPath: './sidebars.ts',
          routeBasePath: 'docs',
          editUrl: 'https://github.com/xxxcrel/CheeseIM/tree/1.0.0/website/',
          showLastUpdateAuthor: false,
          showLastUpdateTime: false,
        },
        blog: false,
        theme: {
          customCss: './src/css/custom.css',
        },
      } satisfies Preset.Options,
    ],
  ],

  themeConfig: {
    colorMode: {
      defaultMode: 'dark',
      disableSwitch: false,
      respectPrefersColorScheme: true,
    },
    docs: {
      sidebar: {
        hideable: true,
        autoCollapseCategories: false,
      },
    },
    navbar: {
      title: 'CheeseIM',
      hideOnScroll: false,
      logo: {
        alt: 'CheeseIM Logo',
        src: 'img/logo.svg',
      },
      items: [
        {
          type: 'docSidebar',
          sidebarId: 'docsSidebar',
          position: 'left',
          label: '文档',
        },
        {
          to: '/docs/concepts/overall-architecture',
          label: '架构',
          position: 'left',
        },
        {
          to: '/docs/sdk/overview',
          label: 'SDK',
          position: 'left',
        },
        {
          to: '/docs/applications/overview',
          label: '多端应用',
          position: 'left',
        },
        {
          to: '/docs/examples/basic-messaging',
          label: '示例 Demo',
          position: 'left',
        },
        {
          type: 'localeDropdown',
          position: 'right',
        },
        {
          href: 'https://github.com/xxxcrel/CheeseIM',
          label: 'GitHub',
          position: 'right',
        },
      ],
    },
    footer: {
      style: 'dark',
      links: [
        {
          title: '文档导航',
          items: [
            { label: '快速开始', to: '/docs/getting-started/quick-start' },
            { label: '核心概念', to: '/docs/concepts/system-overview' },
            { label: '服务端架构', to: '/docs/server/overview' },
            { label: 'Go SDK 接入', to: '/docs/sdk/overview' },
          ],
        },
        {
          title: '生态与参考',
          items: [
            { label: '多端客户端', to: '/docs/applications/overview' },
            { label: 'HTTP API 参考', to: '/docs/reference/http-api' },
            { label: 'TCP / WS 协议', to: '/docs/reference/tcp-websocket' },
            { label: '部署与运维', to: '/docs/guides/cluster-deployment' },
          ],
        },
        {
          title: '项目与社区',
          items: [
            {
              label: 'GitHub Repository',
              href: 'https://github.com/xxxcrel/CheeseIM',
            },
            {
              label: '文档索引（仓库内）',
              href: 'https://github.com/xxxcrel/CheeseIM/blob/1.0.0/docs/INDEX.md',
            },
            {
              label: 'MIT License',
              href: 'https://github.com/xxxcrel/CheeseIM/blob/1.0.0/LICENSE',
            },
          ],
        },
      ],
      copyright: `Copyright © ${new Date().getFullYear()} CheeseIM. Built with Docusaurus.`,
    },
    prism: {
      theme: prismThemes.github,
      darkTheme: prismThemes.oneDark,
      additionalLanguages: ['java', 'go', 'bash', 'yaml', 'protobuf', 'sql', 'json', 'ini'],
    },
    mermaid: {
      theme: { light: 'neutral', dark: 'dark' },
    },
  } satisfies Preset.ThemeConfig,
};

export default config;

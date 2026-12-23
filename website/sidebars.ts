import type { SidebarsConfig } from '@docusaurus/plugin-content-docs';

const sidebars: SidebarsConfig = {
  docsSidebar: [
    'index',
    {
      type: 'category',
      label: '快速开始',
      collapsed: false,
      items: [
        'getting-started/introduction',
        'getting-started/quick-start',
        'getting-started/first-message',
      ],
    },
    {
      type: 'category',
      label: '核心架构与链路',
      collapsed: false,
      items: [
        'concepts/overall-architecture',
        'concepts/gateway-threading-heartbeat',
        'concepts/message-lifecycle',
        'concepts/message-send-pipeline',
        {
          type: 'category',
          label: '控制信令链路',
          collapsed: true,
          items: [
            'concepts/read-receipt-flow',
            'concepts/delivery-ack-flow',
            'concepts/message-revoke-flow',
            'concepts/typing-indicator-flow',
          ],
        },
        'concepts/storage-architecture',
      ],
    },
    {
      type: 'category',
      label: '服务端（Server）',
      items: [
        'server/overview',
        {
          type: 'category',
          label: '七大邮局服务',
          collapsed: true,
          items: [
            'server/postdesk',
            'server/postbook',
            'server/postdepot',
            'server/postoffice',
            'server/postmaster',
            'server/postman',
            'server/postbox',
          ],
        },
        {
          type: 'category',
          label: '基础设施与运行入口',
          collapsed: true,
          items: [
            'server/infrastructure',
            'server/storage',
            'server/runtime',
          ],
        },
      ],
    },
    {
      type: 'category',
      label: 'SDK 接入',
      items: [
        'sdk/overview',
        'sdk/go-sdk',
        'sdk/authentication-connection',
        'sdk/messaging-sync',
        'sdk/social-multidevice',
        'sdk/api-reference',
      ],
    },
    {
      type: 'category',
      label: '多端应用（Apps）',
      items: [
        'applications/overview',
        'applications/cheese-web',
        'applications/cheese-desk',
        'applications/cheese-box',
        'applications/cheese-ops',
        'applications/shared-ui',
      ],
    },
    {
      type: 'category',
      label: '部署与运维指南',
      items: [
        'guides/local-development',
        'guides/docker-kubernetes',
        'guides/cluster-deployment',
        'guides/storage-configuration',
        'guides/monitoring-benchmarks',
        'guides/troubleshooting-dr',
      ],
    },
    {
      type: 'category',
      label: '参考手册',
      items: [
        'reference/http-api',
        'reference/tcp-websocket',
        'reference/protobuf',
        'reference/error-codes',
        'reference/configuration-ports',
        'reference/database-schema',
      ],
    },
    {
      type: 'category',
      label: '示例与 Demo',
      items: [
        'examples/basic-messaging',
        'examples/group-messaging',
        'examples/multi-device-status',
        'examples/offline-recovery',
      ],
    },
  ],
};

export default sidebars;

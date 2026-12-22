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
      label: '核心概念',
      collapsed: false,
      items: [
        'concepts/system-overview',
        'concepts/overall-architecture',
        'concepts/postal-domain-model',
        'concepts/message-lifecycle',
        'concepts/message-send-pipeline',
        'concepts/gateway-threading-heartbeat',
        'concepts/message-sequence',
        'concepts/ack-mechanism',
        'concepts/read-receipt-flow',
        'concepts/typing-indicator-flow',
        'concepts/authentication',
        'concepts/storage-architecture',
      ],
    },
    {
      type: 'category',
      label: '服务端（Server）',
      items: [
        'server/overview',
        'server/postdesk',
        'server/postbook',
        'server/postdepot',
        'server/postoffice',
        'server/postmaster',
        'server/postman',
        'server/postbox',
        'server/infrastructure',
        'server/storage',
        'server/runtime',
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

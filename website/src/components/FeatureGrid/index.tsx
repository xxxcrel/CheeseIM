import React from 'react';
import StatusBadge, { type DocStatus } from '../StatusBadge';

interface FeatureItem {
  code: string;
  title: string;
  description: string;
  status: DocStatus;
}

const FEATURES: FeatureItem[] = [
  {
    code: '01',
    title: 'Modular Postal Architecture',
    description:
      '基于邮局域模型拆分 api-server、business、postoffice、postmaster、postman、postbox 六大服务，单 JVM 联调与多节点集群共享同一套代码基线。',
    status: 'validated',
  },
  {
    code: '02',
    title: 'Real-time Binary Messaging',
    description:
      'TCP (:5148) 与 WebSocket (:5147) 统一使用 message_protocol.proto 二进制帧，明确解耦 CHAT_SEND_ACK、CHAT_DELIVERY 与 CHAT_READ 三类语义。',
    status: 'validated',
  },
  {
    code: '03',
    title: 'Multi-device & Session Control',
    description:
      '支持同一账号多设备在线路由、设备级送达高水位确认、单设备踢下线、全端强制下线（FORCE_LOGOUT）与跨设备状态同步。',
    status: 'validated',
  },
  {
    code: '04',
    title: 'Monotonic Seq & Sync',
    description:
      '通过 ConversationSeqAllocator（Redis Lua + 存储层号段预留）保证会话 seq 严格单调递增，配合增量会话同步、按 seq 区间补洞与控制事件游标补偿。',
    status: 'validated',
  },
  {
    code: '05',
    title: 'Pluggable Storage & Go SDK',
    description:
      '以 PostgreSQL（jOOQ + 32 路分区/Citus）为主存储，经 SPI 扩展 MySQL / MongoDB；提供 Go 1.26 Client SDK 与通用 Engine 状态机。',
    status: 'validated',
  },
  {
    code: '06',
    title: 'Cross-platform Applications',
    description:
      '开箱即用 CheeseWeb（React 19）、CheeseDesk（Go Core + Wails v3 桌面端）与 CheeseBox（Bubble Tea TUI），共享 @cheeseim/ui 设计令牌。',
    status: 'validated',
  },
];

export default function FeatureGrid(): React.JSX.Element {
  return (
    <section className="home-section">
      <div className="container">
        <div className="home-section__header">
          <h2 className="home-section__title">核心工程能力</h2>
          <p className="home-section__subtitle">
            以下能力均对应仓库已落地实现，并配有单元测试、架构边界检查或端到端联调脚本验证。
          </p>
        </div>
        <div className="home-feature-grid">
          {FEATURES.map((item) => (
            <article key={item.code} className="home-card">
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <span className="home-card__icon">{item.code}</span>
                <StatusBadge status={item.status} />
              </div>
              <h3 className="home-card__title">{item.title}</h3>
              <p className="home-card__desc">{item.description}</p>
            </article>
          ))}
        </div>
      </div>
    </section>
  );
}

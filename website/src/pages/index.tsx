import React, { useState } from 'react';
import Layout from '@theme/Layout';
import Link from '@docusaurus/Link';
import useBaseUrl from '@docusaurus/useBaseUrl';
import HomeHero from '@site/src/components/HomeHero';
import FeatureGrid from '@site/src/components/FeatureGrid';
import ArchitectureOverview from '@site/src/components/ArchitectureOverview';
import ProjectCard from '@site/src/components/ProjectCard';

const QUICK_STEPS = [
  {
    step: 'Step 01',
    title: '理解架构与模型',
    desc: '了解邮局域六服务职责、规范会话 ID（s:/g:/n:/ng:）与三类回执语义。',
    to: '/docs/concepts/overall-architecture',
  },
  {
    step: 'Step 02',
    title: '启动服务端',
    desc: '运行 bootstrap-all 单 JVM 联调模式或一键 E2E 脚本拉起依赖。',
    to: '/docs/getting-started/quick-start',
  },
  {
    step: 'Step 03',
    title: '签发 IM Token',
    desc: '在业务后端调用 /api/server/tokens 签发无状态 HS256 IM Token。',
    to: '/docs/sdk/authentication-connection',
  },
  {
    step: 'Step 04',
    title: '初始化并建连',
    desc: '使用 Go SDK client.New + LoginWithToken 建立 TCP Binary 长连接。',
    to: '/docs/sdk/go-sdk',
  },
  {
    step: 'Step 05',
    title: '发送第一条消息',
    desc: '调用 SendText 发送消息，处理 CHAT_SEND_ACK、送达与已读同步。',
    to: '/docs/getting-started/first-message',
  },
];

interface AppPreview {
  id: string;
  label: string;
  title: string;
  imgPath: string;
  highlights: string[];
  to: string;
}

const APP_PREVIEWS: AppPreview[] = [
  {
    id: 'desk',
    label: 'CheeseDesk 桌面端',
    title: 'Go Core + Wails v3 跨平台轻内存桌面端',
    imgPath: '/img/demo/cheesedesk-chat.jpg',
    highlights: [
      '复用系统原生 WebView（WKWebView / WebView2 / WebKitGTK），无内置 Chromium 开销',
      'Go 侧持有 TCP 长连接、SQLite WAL + FTS5 全文检索与事务级 Delivery ACK',
      '支持托盘常驻销毁前端视图与独立会话副窗',
    ],
    to: '/docs/applications/cheese-desk',
  },
  {
    id: 'web',
    label: 'CheeseWeb 网页端',
    title: 'React 19 + WebSocket Binary Protobuf 网页端',
    imgPath: '/img/demo/cheeseweb-chat.jpg',
    highlights: [
      '基于 WebSocket Binary Frame 编解码统一 Protobuf 帧，与 TCP 端实时互通',
      'IndexedDB 分用户有界缓存 + Zustand 桥接与增量会话/控制事件追赶',
      '复用 @cheeseim/ui 的 Warm Alabaster / Obsidian Optics 主题体系',
    ],
    to: '/docs/applications/cheese-web',
  },
  {
    id: 'box',
    label: 'CheeseBox TUI',
    title: 'Bubble Tea 终端交互客户端',
    imgPath: '/img/demo/cheesebox-chat.jpg',
    highlights: [
      '纯终端细线分栏、送达/已读状态勾号与 Ctrl+K 全局命令面板',
      '直接复用于 sdks/go/engine 唯一状态机与按 userId 隔离的原子 JSON 存储',
      '支持 Quick Dev 联调与双端 E2E 自动化验证',
    ],
    to: '/docs/applications/cheese-box',
  },
];

export default function Home(): React.JSX.Element {
  const [activeApp, setActiveApp] = useState<string>('desk');
  const currentApp = APP_PREVIEWS.find((item) => item.id === activeApp) ?? APP_PREVIEWS[0];
  const currentImgUrl = useBaseUrl(currentApp.imgPath);

  return (
    <Layout
      title="CheeseIM Docs"
      description="CheeseIM 模块化即时通讯基础设施开发者文档：服务端架构、Go SDK、多端客户端与生产部署指南"
    >
      <HomeHero />
      <main>
        <FeatureGrid />
        <ArchitectureOverview />

        {/* 第四屏：开发者入口 */}
        <section className="home-section">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">按角色进入文档</h2>
              <p className="home-section__subtitle">
                无论你是研究分布式 IM 内核、接入 Go SDK 还是体验多端客户端，都可以从对应入口直达。
              </p>
            </div>
            <div className="home-portals">
              <ProjectCard
                badge="SRV"
                status="validated"
                title="Server 服务端"
                description="深入探索 Java 25 + Spring Boot 4 + Dubbo 3 六大微服务、分段 seq 定序、微批历史持久化与可插拔 PostgreSQL 存储层。"
                to="/docs/server/overview"
                linkLabel="探索 Server 架构 →"
              />
              <ProjectCard
                badge="SDK"
                status="validated"
                title="Go Client SDK"
                description="基于 Go 1.26 的官方客户端 SDK 与通用 Engine 状态机，覆盖 S2S Token 认证、TCP 长连接、消息收发、增量同步与可靠送达确认。"
                to="/docs/sdk/overview"
                linkLabel="开始接入 SDK →"
              />
              <ProjectCard
                badge="APP"
                status="validated"
                title="Applications 多端应用"
                description="查看 CheeseWeb、CheeseDesk、CheeseBox 与共享组件包 @cheeseim/ui 的架构边界、运行方式与端到端联调指南。"
                to="/docs/applications/overview"
                linkLabel="查看多端应用 →"
              />
            </div>
          </div>
        </section>

        {/* 第五屏：快速开始路径 */}
        <section className="home-section home-section--alt">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">5 步跑通第一条消息</h2>
              <p className="home-section__subtitle">
                从拉起单 JVM 联调服务到完成双端消息收发与已读同步，最短开发者上手路径。
              </p>
            </div>
            <div className="home-steps">
              {QUICK_STEPS.map((item) => (
                <Link key={item.step} className="home-step" to={item.to} style={{ textDecoration: 'none', color: 'inherit' }}>
                  <span className="home-step__num">{item.step}</span>
                  <div className="home-step__title">{item.title}</div>
                  <div className="home-step__desc">{item.desc}</div>
                </Link>
              ))}
            </div>
          </div>
        </section>

        {/* 第六屏：多端与 Demo Gallery */}
        <section className="home-section">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">多端演示与可验证示例</h2>
              <p className="home-section__subtitle">
                一套 Protobuf 协议驱动三端参考实现，并提供可运行的单聊、群聊、多端状态同步与断线恢复示例。
              </p>
            </div>

            <div className="home-demo-tabs" role="tablist" aria-label="客户端演示切换">
              {APP_PREVIEWS.map((item) => (
                <button
                  key={item.id}
                  type="button"
                  role="tab"
                  aria-selected={activeApp === item.id}
                  className={`home-demo-tab ${activeApp === item.id ? 'home-demo-tab--active' : ''}`}
                  onClick={() => setActiveApp(item.id)}
                >
                  {item.label}
                </button>
              ))}
            </div>

            <div className="home-demo-stage">
              <img src={currentImgUrl} alt={currentApp.title} />
              <div>
                <h3 style={{ marginBottom: '0.85rem' }}>{currentApp.title}</h3>
                <ul style={{ paddingLeft: '1.2rem', color: 'var(--cheese-muted)', lineHeight: 1.75 }}>
                  {currentApp.highlights.map((line) => (
                    <li key={line} style={{ marginBottom: '0.45rem' }}>
                      {line}
                    </li>
                  ))}
                </ul>
                <Link className="home-card__link" to={currentApp.to}>
                  查看 {currentApp.label} 详细文档 →
                </Link>
              </div>
            </div>

            <div className="home-demo-list">
              <ProjectCard
                status="validated"
                title="基础单聊收发"
                description="S2S 签发 Token、TCP 建连、SendText 与接收 CHAT_RECV 完整示例。"
                to="/docs/examples/basic-messaging"
                linkLabel="查看示例 →"
              />
              <ProjectCard
                status="validated"
                title="群组创建与群聊"
                description="通过 /api/server/groups 建群、普通群写扩散与超级群水位提示说明。"
                to="/docs/examples/group-messaging"
                linkLabel="查看示例 →"
              />
              <ProjectCard
                status="validated"
                title="多端同步与消息状态"
                description="设备送达 ACK、已读高水位、撤回 Tombstone 与同端踢线处理。"
                to="/docs/examples/multi-device-status"
                linkLabel="查看示例 →"
              />
              <ProjectCard
                status="validated"
                title="离线恢复与补洞"
                description="断线重连后通过增量会话、控制事件游标与按 seq 区间补拉恢复一致视图。"
                to="/docs/examples/offline-recovery"
                linkLabel="查看示例 →"
              />
            </div>
          </div>
        </section>
      </main>
    </Layout>
  );
}

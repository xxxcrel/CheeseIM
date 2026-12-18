import React, { useState } from 'react';
import Layout from '@theme/Layout';
import Link from '@docusaurus/Link';
import useBaseUrl from '@docusaurus/useBaseUrl';
import Translate, { translate } from '@docusaurus/Translate';
import HomeHero from '@site/src/components/HomeHero';
import FeatureGrid from '@site/src/components/FeatureGrid';
import ArchitectureOverview from '@site/src/components/ArchitectureOverview';
import ProjectCard from '@site/src/components/ProjectCard';

const QUICK_STEPS = [
  {
    stepId: 'home.quick.s1.step',
    step: '第 1 步',
    titleId: 'home.quick.s1.title',
    title: '理解架构与模型',
    descId: 'home.quick.s1.desc',
    desc: '了解邮局域七服务职责、规范会话 ID（s:/g:/n:/ng:）与三类回执语义。',
    to: '/docs/concepts/overall-architecture',
  },
  {
    stepId: 'home.quick.s2.step',
    step: '第 2 步',
    titleId: 'home.quick.s2.title',
    title: '启动服务端',
    descId: 'home.quick.s2.desc',
    desc: '运行 bootstrap-all 单 JVM 联调模式或一键 E2E 脚本拉起依赖。',
    to: '/docs/getting-started/quick-start',
  },
  {
    stepId: 'home.quick.s3.step',
    step: '第 3 步',
    titleId: 'home.quick.s3.title',
    title: '签发 IM Token',
    descId: 'home.quick.s3.desc',
    desc: '在业务后端调用 /api/server/tokens 签发无状态 HS256 IM Token。',
    to: '/docs/sdk/authentication-connection',
  },
  {
    stepId: 'home.quick.s4.step',
    step: '第 4 步',
    titleId: 'home.quick.s4.title',
    title: '初始化并建连',
    descId: 'home.quick.s4.desc',
    desc: '使用 Go SDK client.New + LoginWithToken 建立 TCP Binary 长连接。',
    to: '/docs/sdk/go-sdk',
  },
  {
    stepId: 'home.quick.s5.step',
    step: '第 5 步',
    titleId: 'home.quick.s5.title',
    title: '发送第一条消息',
    descId: 'home.quick.s5.desc',
    desc: '调用 SendText 发送消息，处理 CHAT_SEND_ACK、送达与已读同步。',
    to: '/docs/getting-started/first-message',
  },
];

interface AppPreview {
  id: string;
  labelId: string;
  label: string;
  titleId: string;
  title: string;
  imgPath: string;
  highlights: { id: string; message: string }[];
  linkId: string;
  linkLabel: string;
  to: string;
}

const APP_PREVIEWS: AppPreview[] = [
  {
    id: 'desk',
    labelId: 'home.apps.desk.tab',
    label: 'CheeseDesk 桌面端',
    titleId: 'home.apps.desk.title',
    title: 'Go Core + Wails v3 跨平台轻内存桌面端',
    imgPath: '/img/demo/cheesedesk-chat.jpg',
    highlights: [
      {
        id: 'home.apps.desk.h1',
        message: '复用系统原生 WebView（WKWebView / WebView2 / WebKitGTK），无内置 Chromium 开销',
      },
      {
        id: 'home.apps.desk.h2',
        message: 'Go 侧持有 TCP 长连接、SQLite WAL + FTS5 全文检索与事务级 Delivery ACK',
      },
      {
        id: 'home.apps.desk.h3',
        message: '支持托盘常驻销毁前端视图与独立会话副窗',
      },
    ],
    linkId: 'home.apps.desk.link',
    linkLabel: '查看 CheeseDesk 桌面端详细文档 →',
    to: '/docs/applications/cheese-desk',
  },
  {
    id: 'web',
    labelId: 'home.apps.web.tab',
    label: 'CheeseWeb 网页端',
    titleId: 'home.apps.web.title',
    title: 'React 19 + WebSocket Binary Protobuf 网页端',
    imgPath: '/img/demo/cheeseweb-chat.jpg',
    highlights: [
      {
        id: 'home.apps.web.h1',
        message: '基于 WebSocket Binary Frame 编解码统一 Protobuf 帧，与 TCP 端实时互通',
      },
      {
        id: 'home.apps.web.h2',
        message: 'IndexedDB 分用户有界缓存 + Zustand 桥接与增量会话/控制事件追赶',
      },
      {
        id: 'home.apps.web.h3',
        message: '复用 @cheeseim/ui 的 Warm Alabaster / Obsidian Optics 主题体系',
      },
    ],
    linkId: 'home.apps.web.link',
    linkLabel: '查看 CheeseWeb 网页端详细文档 →',
    to: '/docs/applications/cheese-web',
  },
  {
    id: 'box',
    labelId: 'home.apps.box.tab',
    label: 'CheeseBox TUI',
    titleId: 'home.apps.box.title',
    title: 'Bubble Tea 终端交互客户端',
    imgPath: '/img/demo/cheesebox-chat.jpg',
    highlights: [
      {
        id: 'home.apps.box.h1',
        message: '纯终端细线分栏、送达/已读状态勾号与 Ctrl+K 全局命令面板',
      },
      {
        id: 'home.apps.box.h2',
        message: '直接复用 sdks/go/engine 唯一状态机与按 userId 隔离的原子 JSON 存储',
      },
      {
        id: 'home.apps.box.h3',
        message: '支持 Quick Dev 联调与双端 E2E 自动化验证',
      },
    ],
    linkId: 'home.apps.box.link',
    linkLabel: '查看 CheeseBox TUI 详细文档 →',
    to: '/docs/applications/cheese-box',
  },
  {
    id: 'ops',
    labelId: 'home.apps.ops.tab',
    label: 'CheeseOps 运维控制台',
    titleId: 'home.apps.ops.title',
    title: '零传导内网运维管理中心（拓扑 / 热配置 / 排空 / 过滤）',
    imgPath: '/img/demo/cheeseops-overview.png',
    highlights: [
      {
        id: 'home.apps.ops.h1',
        message: '实时展示七服务数据流拓扑、多节点实际监听端口与网关连接分布，控制面停机对业务零传导',
      },
      {
        id: 'home.apps.ops.h2',
        message: '注解驱动 @RuntimeTunable 动态配置（多端策略/限流/熔断）与版本一键回滚，支持 Aho-Corasick/RE2J 内容过滤热下发',
      },
      {
        id: 'home.apps.ops.h3',
        message: '支持 SERVER_GOAWAY 优雅连接排空、队列消费启停、临时日志调级与零正文只读实体诊断',
      },
    ],
    linkId: 'home.apps.ops.link',
    linkLabel: '查看 CheeseOps 运维控制台详细文档 →',
    to: '/docs/applications/cheese-ops',
  },
];

export default function Home(): React.JSX.Element {
  const [activeApp, setActiveApp] = useState<string>('desk');
  const currentApp = APP_PREVIEWS.find((item) => item.id === activeApp) ?? APP_PREVIEWS[0];
  const currentImgUrl = useBaseUrl(currentApp.imgPath);

  return (
    <Layout
      title={translate({ id: 'home.meta.title', message: 'CheeseIM 文档' })}
      description={translate({
        id: 'home.meta.description',
        message: 'CheeseIM 模块化即时通讯基础设施开发者文档：服务端架构、Go SDK、多端客户端与生产部署指南',
      })}
    >
      <HomeHero />
      <main>
        <FeatureGrid />
        <ArchitectureOverview />

        {/* 第四屏：开发者入口 */}
        <section className="home-section">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">
                <Translate id="home.portals.heading">按角色进入文档</Translate>
              </h2>
              <p className="home-section__subtitle">
                <Translate id="home.portals.subheading">
                  无论你是研究分布式 IM 内核、接入 Go SDK 还是体验多端客户端，都可以从对应入口直达。
                </Translate>
              </p>
            </div>
            <div className="home-portals">
              <ProjectCard
                badge={translate({ id: 'home.portal.server.badge', message: '服务端' })}
                status="validated"
                title={translate({ id: 'home.portal.server.title', message: '服务端架构（Server）' })}
                description={translate({
                  id: 'home.portal.server.desc',
                  message:
                    '深入探索 Java 25 + Spring Boot 4 + Dubbo 3 七大微服务、分段 seq 定序、微批历史持久化与可插拔 PostgreSQL 存储层。',
                })}
                to="/docs/server/overview"
                linkLabel={translate({ id: 'home.portal.server.link', message: '探索服务端架构 →' })}
              />
              <ProjectCard
                badge="SDK"
                status="validated"
                title={translate({ id: 'home.portal.sdk.title', message: 'Go 客户端 SDK' })}
                description={translate({
                  id: 'home.portal.sdk.desc',
                  message:
                    '基于 Go 1.26 的官方客户端 SDK 与通用 Engine 状态机，覆盖 S2S Token 认证、TCP 长连接、消息收发、增量同步与可靠送达确认。',
                })}
                to="/docs/sdk/overview"
                linkLabel={translate({ id: 'home.portal.sdk.link', message: '开始接入 SDK →' })}
              />
              <ProjectCard
                badge={translate({ id: 'home.portal.apps.badge', message: '多端' })}
                status="validated"
                title={translate({ id: 'home.portal.apps.title', message: '多端应用（Apps）' })}
                description={translate({
                  id: 'home.portal.apps.desc',
                  message:
                    '查看 CheeseWeb、CheeseDesk、CheeseBox、CheeseOps 运维控制台与共享组件包 @cheeseim/ui 的架构边界与运行方式。',
                })}
                to="/docs/applications/overview"
                linkLabel={translate({ id: 'home.portal.apps.link', message: '查看多端应用 →' })}
              />
            </div>
          </div>
        </section>

        {/* 第五屏：快速开始路径 */}
        <section className="home-section home-section--alt">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">
                <Translate id="home.quick.heading">5 步跑通第一条消息</Translate>
              </h2>
              <p className="home-section__subtitle">
                <Translate id="home.quick.subheading">
                  从拉起单 JVM 联调服务到完成双端消息收发与已读同步，最短开发者上手路径。
                </Translate>
              </p>
            </div>
            <div className="home-steps">
              {QUICK_STEPS.map((item) => (
                <Link
                  key={item.stepId}
                  className="home-step"
                  to={item.to}
                  style={{ textDecoration: 'none', color: 'inherit' }}
                >
                  <span className="home-step__num">
                    {translate({ id: item.stepId, message: item.step })}
                  </span>
                  <div className="home-step__title">
                    {translate({ id: item.titleId, message: item.title })}
                  </div>
                  <div className="home-step__desc">
                    {translate({ id: item.descId, message: item.desc })}
                  </div>
                </Link>
              ))}
            </div>
          </div>
        </section>

        {/* 第六屏：多端与 Demo Gallery */}
        <section className="home-section">
          <div className="container">
            <div className="home-section__header">
              <h2 className="home-section__title">
                <Translate id="home.demo.heading">多端演示与可验证示例</Translate>
              </h2>
              <p className="home-section__subtitle">
                <Translate id="home.demo.subheading">
                  一套 Protobuf 协议驱动三端参考实现，并提供可运行的单聊、群聊、多端状态同步与断线恢复示例。
                </Translate>
              </p>
            </div>

            <div className="home-demo-tabs" role="tablist" aria-label="Client Demo">
              {APP_PREVIEWS.map((item) => (
                <button
                  key={item.id}
                  type="button"
                  role="tab"
                  aria-selected={activeApp === item.id}
                  className={`home-demo-tab ${activeApp === item.id ? 'home-demo-tab--active' : ''}`}
                  onClick={() => setActiveApp(item.id)}
                >
                  {translate({ id: item.labelId, message: item.label })}
                </button>
              ))}
            </div>

            <div className="home-demo-stage">
              <img
                src={currentImgUrl}
                alt={translate({ id: currentApp.titleId, message: currentApp.title })}
              />
              <div>
                <h3 style={{ marginBottom: '0.85rem' }}>
                  {translate({ id: currentApp.titleId, message: currentApp.title })}
                </h3>
                <ul style={{ paddingLeft: '1.2rem', color: 'var(--cheese-muted)', lineHeight: 1.75 }}>
                  {currentApp.highlights.map((line) => (
                    <li key={line.id} style={{ marginBottom: '0.45rem' }}>
                      {translate(line)}
                    </li>
                  ))}
                </ul>
                <Link className="home-card__link" to={currentApp.to}>
                  {translate({ id: currentApp.linkId, message: currentApp.linkLabel })}
                </Link>
              </div>
            </div>

            <div className="home-demo-list">
              <ProjectCard
                status="validated"
                title={translate({ id: 'home.example.basic.title', message: '基础单聊收发' })}
                description={translate({
                  id: 'home.example.basic.desc',
                  message: 'S2S 签发 Token、TCP 建连、SendText 与接收 CHAT_RECV 完整示例。',
                })}
                to="/docs/examples/basic-messaging"
                linkLabel={translate({ id: 'home.example.link', message: '查看示例 →' })}
              />
              <ProjectCard
                status="validated"
                title={translate({ id: 'home.example.group.title', message: '群组创建与群聊' })}
                description={translate({
                  id: 'home.example.group.desc',
                  message: '通过 /api/server/groups 建群、普通群写扩散与超级群水位提示说明。',
                })}
                to="/docs/examples/group-messaging"
                linkLabel={translate({ id: 'home.example.link', message: '查看示例 →' })}
              />
              <ProjectCard
                status="validated"
                title={translate({ id: 'home.example.multi.title', message: '多端同步与消息状态' })}
                description={translate({
                  id: 'home.example.multi.desc',
                  message: '设备送达 ACK、已读高水位、撤回 Tombstone 与同端踢线处理。',
                })}
                to="/docs/examples/multi-device-status"
                linkLabel={translate({ id: 'home.example.link', message: '查看示例 →' })}
              />
              <ProjectCard
                status="validated"
                title={translate({ id: 'home.example.offline.title', message: '离线恢复与补洞' })}
                description={translate({
                  id: 'home.example.offline.desc',
                  message: '断线重连后通过增量会话、控制事件游标与按 seq 区间补拉恢复一致视图。',
                })}
                to="/docs/examples/offline-recovery"
                linkLabel={translate({ id: 'home.example.link', message: '查看示例 →' })}
              />
            </div>
          </div>
        </section>
      </main>
    </Layout>
  );
}

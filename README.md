<div align="center">

# CheeseIM

**面向自托管与高并发演进的模块化即时通信系统**

分布式消息服务端 · Go / TypeScript Client SDK · CheeseWeb / CheeseDesk / CheeseCode / CheeseBox / CheeseBot / CheeseOps 全端应用

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[English](README.en.md) · [客户端演示](#客户端演示) · [运维管理控制台](#运维管理控制台) · [系统架构](#系统架构) · [快速开始](#快速开始) · [仓库与测试](#仓库与测试) · [文档地图](#文档地图)

</div>

---

- **邮局域模型**：将前台柜台（`postdesk`）、名录账簿（`postbook`）、包裹仓（`postdepot`）、接入大厅（`postoffice`）、历史定序与在线直推（`postmaster`）及离线推送（`postman`）六服务解耦，单进程开发与分布式集群共用同一代码基线。
- **统一长连接协议**：以 Protobuf 作为跨端二进制契约，同时提供 TCP 与 WebSocket 双通道接入，保障全端低延迟实时互通。
- **PostgreSQL 存储**：业务域与历史域使用 PostgreSQL，可配置独立历史库；当前主干不支持 MySQL 与 MongoDB。
- **独立运维控制台**：独立运行且不影响在线消息业务，提供集群状态观测、配置热更新与回滚、内容过滤管理、节点平滑下线及日常排查能力。

---

## 客户端演示

桌面端（CheeseDesk）、网页端（CheeseWeb）、IDE 研发协作扩展（CheeseCode）与终端客户端（CheeseBox）基于统一通信协议实时互通，提供一致的多端消息与研发协作体验。

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesecode-dark.jpg" alt="CheeseCode VS Code 扩展深色模式" />
      <br />
      <sub><strong>CheeseCode（VS Code 扩展 · 深色）</strong> · CI 状态聚合、声明式 Bot 富卡片与代码定位</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesecode-light.jpg" alt="CheeseCode VS Code 扩展浅色模式" />
      <br />
      <sub><strong>CheeseCode（VS Code 扩展 · 浅色）</strong> · 暖琥珀主题、群机器人分区与侧栏聊天</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesedesk-chat.jpg" alt="CheeseDesk 桌面端聊天视图" />
      <br />
      <sub><strong>CheeseDesk 桌面端</strong> · 沉浸式聊天、已读回执与撤回</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesedesk-contacts.png" alt="CheeseDesk 桌面端通讯录" />
      <br />
      <sub><strong>CheeseDesk 桌面端</strong> · 好友、群聊与黑名单通讯录</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseweb-chat.jpg" alt="CheeseWeb 网页端实时会话" />
      <br />
      <sub><strong>CheeseWeb 网页端</strong> · 静谧极光舞台与实时会话</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseweb-settings.jpg" alt="多端统一外观设置" />
      <br />
      <sub><strong>多端统一外观设置</strong> · 主题配色与静谧壁纸</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-chat.jpg" alt="CheeseBox TUI 终端会话" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · 细线分栏、送达/已读回执与浮动输入</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-palette.jpg" alt="CheeseBox TUI 全局命令面板" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · <code>Ctrl+K</code> 全局命令面板与快速跳转</sub>
    </td>
  </tr>
</table>

---

## 运维管理控制台

CheeseOps 是独立运行的运维管理控制台，与核心消息服务解耦，即使维护或停机也不会影响在线聊天业务，覆盖日常状态观测、配置调整与节点维护等需求。

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/assets/demo/cheeseops-overview.png" alt="CheeseOps 集群总览与消息数据流拓扑" />
      <br />
      <sub><strong>集群总览与拓扑</strong> · 六服务实时数据流、各服务与多节点监听端口一览及外部观测工具入口</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-config.jpg" alt="CheeseOps 注解驱动动态配置与版本回滚" />
      <br />
      <sub><strong>动态配置与回滚</strong> · <code>@RuntimeTunable</code> 自动发现、分组筛选、高风险二次确认与一键回滚</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-filter.png" alt="CheeseOps 消息内容过滤规则与热下发" />
      <br />
      <sub><strong>消息内容过滤</strong> · Aho-Corasick 关键词与 RE2J 正则规则热下发、<code>BLOCK/MARK</code> 处置与采样线索</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-connections.png" alt="CheeseOps 网关在线连接分布" />
      <br />
      <sub><strong>网关在线连接分布</strong> · 客户端平台占比、TCP / WebSocket 通道分布与多网关节点负载</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-nodes.png" alt="CheeseOps 节点目录、生命周期排空与日志调级" />
      <br />
      <sub><strong>节点排空与日志调级</strong> · <code>SERVER_GOAWAY</code> 优雅连接迁移与带 TTL 自动回滚的临时日志调级</sub>
    </td>
  </tr>
</table>

---

## 系统架构

![CheeseIM 服务总览](docs/assets/cheeseim-architecture.svg)

### 六服务边界

| 服务 | 职责 | 文档 |
| --- | --- | --- |
| `postdesk` | 前台柜台：HTTP 控制面入口、令牌鉴权、服务端管理接口与分级限流 | [`ARCH`](server/services/postdesk/ARCH.md) · [`DESIGN`](server/services/postdesk/docs/DESIGN.md) |
| `postbook` | 名录账簿：用户、好友、黑名单、群组关系、收件箱（`postbox`）的会话增量同步与实时权限校验 | [`ARCH`](server/services/postbook/ARCH.md) · [`DESIGN`](server/services/postbook/docs/DESIGN.md) |
| `postdepot` | 包裹仓：对象存储适配（S3 / 本地）、预签名直传直下、媒体鉴权与缩略图异步加工 | [`ARCH`](server/services/postdepot/ARCH.md) · [`DESIGN`](server/docs/architecture/MEDIA_STORAGE.md) |
| `postoffice` | 邮局大厅：高性能 TCP / WebSocket 长连接网关、在线路由维护与消息异步接入 | [`ARCH`](server/services/postoffice/ARCH.md) · [`DESIGN`](server/services/postoffice/docs/DESIGN.md) |
| `postmaster` | 邮局局长：会话内定序、历史提交、群扇出、在线直推与离线分流 | [`ARCH`](server/services/postmaster/ARCH.md) · [`DESIGN`](server/services/postmaster/docs/DESIGN.md) |
| `postman` | 邮递员：无状态离线推送服务、分布式推送租约调度与主流厂商通道隔离 | [`ARCH`](server/services/postman/ARCH.md) · [`DESIGN`](server/services/postman/docs/DESIGN.md) |

### 核心设计亮点

- **端到端回执语义解耦**：基于二进制 Protobuf 协议并在服务端强制校验发送方身份，将**受理回执**、**设备送达回执**与**用户已读回执**三阶段语义分离；群权限复核可能在受理后拒收，拒收由在线通知与历史查询补齐。
- **严格会话定序与微批持久化**：在历史库本地事务内按会话定序，跨会话批量提交消息、幂等映射与附件元数据。
- **普通群与超大群分级扩散**：普通群采用异步分页写扩散保障实时性，超大群切换为读扩散与节流游标同步，避免热点群写放大。
- **定向直推与多厂商离线推送**：单进程模式下进程内零开销直投，集群模式下通过内网长连接合帧直推并具备自适应熔断；离线消息自动汇聚至多厂商推送通道（APNs / FCM / 华为 / 小米 / 极光）。
- **PostgreSQL 存储**：业务域与历史域默认共用 PostgreSQL，也可将历史域拆至独立 PostgreSQL；扩展存储适配器不属于当前支持范围。架构评估与存储边界见 [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) 与 [STORAGE.md](server/docs/architecture/STORAGE.md)。

<details>
<summary><strong>展开：普通持久化消息端到端时序图</strong></summary>

```mermaid
sequenceDiagram
    participant S as Sender
    participant G as postoffice
    participant Q as Message Queue (Kafka / Chronicle)
    participant M as postmaster
    participant B as postman
    participant R as Redis
    participant DB as PostgreSQL
    participant Recv as Recipient

    Note over S,G: IM Token authentication completed
    S->>G: Send message (Protobuf)
    G->>G: Auth & permission pipeline
    G->>Q: Async publish ingress
    par Sender acceptance
        Q-->>G: Broker ACK
        G-->>S: Send ACK (accepted)
    and Asynchronous processing
        Q-->>M: Batch consume ingress
        M->>DB: commitBatch (identity, seq, message, mapping, attachment metadata)
        DB-->>M: Committed snapshot
        M->>M: Prepare conversation and update watermarks
        M->>R: Look up online routes
        M->>G: Direct push committed message
        G-->>Recv: Deliver message (Protobuf)
        opt Offline push eligible
            M->>Q: Publish OFFLINE_PUSH
            Q-->>B: Dispatch to multi-vendor push channels
        end
    end
```

图示为持久化单聊。发送 ACK 表示队列已受理。`postmaster` 提交历史事务后执行在线直推，并按策略发布离线推送，设备送达与已读各自确认。队列语义见 [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md) 与 [infra-queue/docs/DESIGN.md](server/infra/infra-queue/docs/DESIGN.md)。

</details>

---

## 快速开始

### 1. 一行脚本跑通双端 E2E

前置依赖：**JDK 25 · Go 1.26.0 · Docker & Docker Compose**。

```bash
./distro/docker/run-cheesebox-e2e.sh
```

自动拉起 PostgreSQL、Redis 与 `posthub`，跑通 **IM Token 签发 → TCP 鉴权 → 发送与 ACK → 对端接收 → 送达/已读回执 → 撤回 → 历史可见** 全链路。设置 `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` 可在退出后保留中间件供交互调试。

### 2. 本地启动服务端与客户端

在仓库根目录运行 `./start.py standalone` 启动 posthub，或用 `./start.py standard` 启动六个独立服务。`./start.py cluster` 额外激活集群配置。升级前检查[模式迁移表](docs/DEPLOYMENT.md#旧版本升级与回滚)。

以 **PostgreSQL** + Redis 为主运行配置（先导入 `distro/postgres/schema-{business,history}.sql`）：

```bash
# 初始化 PostgreSQL 表结构（含运维控制面 cheeseim_ops 表）
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-ops.sql

# 终端 1：启动 standalone 服务端
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres
cd server && ./gradlew :posthub:bootRun

# 终端 2：启动 CheeseBox TUI（默认 Quick Dev 模式直连）
cd apps/CheeseBox && go run ./cmd/cheesebox

# 可选：启动 CheeseWeb / CheeseDesk 三端联调
cd apps/CheeseWeb && npm run dev
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245

# 可选：启动运维控制面 ops-center 与 CheeseOps 控制台
cd server && ./gradlew :ops-center:bootRun
cd apps/CheeseOps && npm run dev
```

<details>
<summary><strong>展开：拆分 PostgreSQL 历史库与 S2S 签发 IM Token 示例</strong></summary>

主干仅支持 PostgreSQL，可通过 `CHEESEIM_HISTORY_POSTGRES_URL` 将历史域部署到独立 PostgreSQL；详见 [STORAGE.md](server/docs/architecture/STORAGE.md)：

```bash
# 可选：历史域使用独立 PostgreSQL
export CHEESEIM_HISTORY_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im_history'
```

通过服务端管理接口代签 IM Token：

```bash
curl -sS -X POST http://127.0.0.1:18079/api/server/tokens \
  -H 'Content-Type: application/json' \
  -H "X-IM-Server-Secret: ${CHEESEIM_SERVER_API_SECRET}" \
  -d '{"userId":"user-1","deviceId":"dev-user-1","platformId":1}'
```

</details>

| 本地入口 | 默认地址 | 协议 |
| --- | --- | --- |
| HTTP 控制面 | `http://127.0.0.1:18079` | REST JSON |
| TCP 长连接 | `127.0.0.1:5148` | TCP (Protobuf) |
| WebSocket 长连接 | `ws://127.0.0.1:5147/ws` | WebSocket (Protobuf) |
| 运维控制面 API | `http://127.0.0.1:18090` | REST JSON（内网回环） |
| CheeseOps 控制台 | `http://127.0.0.1:5180` | Web UI（代理至 `ops-center`） |

---

## 仓库与测试

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 分布式消息服务端与 ops-center / ops-agent
├── sdks/            跨平台 Go Client SDK（sdks/go）与 TypeScript SDK（sdks/ts，支持 Browser & Node.js）
├── apps/            CheeseDesk · CheeseWeb · CheeseCode（VS Code 扩展）· CheeseBot（CI/卡片桥接）· CheeseBox · CheeseOps 与 @cheeseim/ui 共享组件库
├── distro/          Docker Compose · Helm Chart · 多数据库建表脚本 · Prometheus/Grafana 运维规则与 E2E 脚本
└── docs/            全仓文档索引 · 通信协议 · IDE 协作方案 · 部署、观测与运维手册
```

```bash
cd server && ./gradlew check                              # Java 服务端测试 + 9 项架构边界与规范门禁
cd sdks/go && go test ./... && go build ./...             # Go SDK
cd sdks/ts && npm test && npm run build                   # TypeScript SDK
cd apps/CheeseBox && go test -race ./...                  # CheeseBox TUI
cd apps/CheeseBot && go test -race ./...                  # CheeseBot CI / Bot 富卡片桥接器
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/... # CheeseDesk Go Core
cd apps/CheeseWeb && npm test && npm run build            # CheeseWeb
cd apps && npm run typecheck -w cheeseim-vscode && npm test -w cheeseim-vscode && npm run build -w cheeseim-vscode # CheeseCode
cd apps && npm --workspace=@cheeseim/ops run build        # CheeseOps
```

---

## 文档地图

| 主题 | 入口 |
| --- | --- |
| 全仓文档总索引 | [docs/INDEX.md](docs/INDEX.md) |
| 架构全景、存储规范与压测基线 | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [STORAGE.md](server/docs/architecture/STORAGE.md) · [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md) |
| 协议与 TCP/WS 帧规范 | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| IDE 研发协作、CI 桥接与设计系统 | [VSCODE_EXTENSION.md](docs/VSCODE_EXTENSION.md) · [CheeseCode README](apps/CheeseCode/README.md) · [CheeseBot README](apps/CheeseBot/README.md) · [DESIGN_SYSTEM.md](apps/shared/cheese-ui/DESIGN_SYSTEM.md) |
| 部署、Helm Chart 与客户端联调 | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) · [docs/CLIENT_RUNBOOK.md](docs/CLIENT_RUNBOOK.md) |
| 可观测性、运维中心、DLT、灾备与压测 | [OPS_CENTER.md](server/docs/architecture/OPS_CENTER.md) · [OBSERVABILITY.md](docs/OBSERVABILITY.md) · [DLT_RUNBOOK.md](docs/DLT_RUNBOOK.md) · [DISASTER_RECOVERY.md](docs/DISASTER_RECOVERY.md) · [perf README](server/perf/README.md) |
| AI 编码代理规范 | [AGENTS.md](AGENTS.md) · [server/AGENTS.md](server/AGENTS.md) |

License: [MIT](LICENSE)

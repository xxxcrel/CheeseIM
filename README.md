<div align="center">

# CheeseIM

**面向自托管与高并发演进的模块化即时通信系统**

分布式消息服务端 · Go Client SDK · CheeseWeb / CheeseDesk / CheeseBox 全端客户端

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[English](README.en.md) · [客户端演示](#客户端演示) · [系统架构](#系统架构) · [快速开始](#快速开始) · [仓库与测试](#仓库与测试) · [文档地图](#文档地图)

</div>

---

- **邮局域模型**：将前台柜台（`postdesk`）、名录账簿（`postbook`）、包裹仓（`postdepot`）、接入大厅（`postoffice`）、定序落库（`postmaster`）、在线直推（`postman`）与离线信箱（`postbox`）七服务彻底解耦，单 JVM 开发与多节点集群共用同一代码基线。
- **单一 Protobuf 契约**：TCP 与 WebSocket 统一承载二进制 `message_protocol.proto` 帧，Web / 桌面 / 终端三端实时互通。
- **可扩展存储层**：以 **PostgreSQL** 为主实现（jOOQ 类型安全 DSL + 32 路分区/Citus），通过 `common-core` 存储端口与 `cheeseim.storage.type` SPI 扩展支持 MySQL 8.0+ 与 MongoDB，并支持业务库与历史库物理拆库。

---

## 客户端演示

CheeseDesk（Go Core + Wails v3）、CheeseWeb（React 19，共享 `@cheeseim/ui`）与 CheeseBox（Bubble Tea TUI）基于同一套 Protobuf 协议实时互通。

<table>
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
      <sub><strong>多端统一设置（<code>@cheeseim/ui</code>）</strong> · 主题配色与静谧壁纸</sub>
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

## 系统架构

![CheeseIM 服务总览](docs/assets/cheeseim-architecture.svg)

### 七服务边界

| 服务 | 职责 | 文档 |
| --- | --- | --- |
| `postdesk` | 前台柜台：HTTP 入口、无状态 HS256 Token 鉴权、`/api/server/**` S2S 管理面与验签后两级限流 | [`ARCH`](server/services/postdesk/ARCH.md) · [`DESIGN`](server/services/postdesk/docs/DESIGN.md) |
| `postbook` | 名录账簿：用户、好友、黑名单、群、会话增量同步、送达/已读高水位与零缓存实时权限 | [`ARCH`](server/services/postbook/ARCH.md) · [`DESIGN`](server/services/postbook/docs/DESIGN.md) |
| `postdepot` | 包裹仓：对象存储封装（S3 / Local）、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理 | [`ARCH`](server/services/postdepot/ARCH.md) · [`DESIGN`](server/docs/architecture/MEDIA_STORAGE.md) |
| `postoffice` | 邮局大厅：Netty TCP/WS 网关（Epoll/KQueue）、三池隔离、在线路由（600s TTL）与本地异步发送 | [`ARCH`](server/services/postoffice/ARCH.md) · [`DESIGN`](server/services/postoffice/docs/DESIGN.md) |
| `postmaster` | 邮局局长：分段 `seq` 分配、`INGRESS` 整批编排、微批 `HISTORY` 落库、`durableSeq` 与群扩散 | [`ARCH`](server/services/postmaster/ARCH.md) · [`DESIGN`](server/services/postmaster/docs/DESIGN.md) |
| `postman` | 邮递员：纯内网多通道合帧直推（`:5149`）、AIMD 熔断、控制事件分片补偿与批量 `OFFLINE_PUSH` | [`ARCH`](server/services/postman/ARCH.md) · [`DESIGN`](server/services/postman/docs/DESIGN.md) |
| `postbox` | 信箱：零 DB 独立离线推送服务、纯 Redis 租约状态机、单厂商 24 并发舱壁与五厂商 SDK 路由 | [`ARCH`](server/services/postbox/ARCH.md) · [`DESIGN`](server/services/postbox/docs/DESIGN.md) |

### 核心设计亮点

- **协议与回执边界**：TCP/WS 统一使用二进制 Protobuf，强制服务端覆写发送方身份；`CHAT_SEND_ACK`（入队受理）、`CHAT_DELIVERY`（设备落盘送达）与 `CHAT_READ`（用户已读）语义解耦。
- **单调定序与批量落库**：`ConversationSeqAllocator` 以 Redis Lua + 主存储分段预留保证会话 `seq` 严格递增；`postmaster` 微批跨会话合并写入历史并单调推进 `durableSeq`。
- **群聊分级扩散**：普通群走 keyset 分页异步写扩散，超级群走读扩散 + 节流游标轮转提示，避免热点群写放大与单点卡死。
- **直推韧性与离线舱壁**：单 JVM 零回环进程内直投，集群走 `:5149` 多路复用合帧直推与单探针熔断恢复；离线或不可达批量转交 `postbox` 五厂商推送（APNs / FCM / Huawei / Xiaomi / JPush）。
- **可扩展存储与百万 DAU 基线**：主实现为 PostgreSQL（`storage-jdbc` + `storage-postgres`），通过统一存储 SPI（`cheeseim.storage.type` + `enabled-domains`）可扩展切换 MySQL 8.0+ / MongoDB；架构评估、存储扩展规范与实测数据见 [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md)、[STORAGE.md](server/docs/architecture/STORAGE.md) 与 [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md)。

<details>
<summary><strong>展开：普通持久化消息端到端时序图</strong></summary>

```mermaid
sequenceDiagram
    participant S as Sender
    participant G as postoffice nodes
    participant Q as QueueAdapter (Kafka / Chronicle)
    participant M as postmaster
    participant P as postman
    participant B as postbox
    participant R as Redis
    participant DB as Storage (PostgreSQL / Pluggable)
    participant Recv as Recipient

    Note over S,G: Stateless HS256 IM Token authentication completed
    S->>G: CHAT_SEND (Protobuf)
    G->>G: LocalMessageSendService (MessageSendPipeline)
    G->>Q: sendAsync INGRESS
    par Sender acceptance
        Q-->>G: Broker ACK (async callback)
        G-->>S: CHAT_SEND_ACK / BROKER_ACCEPTED
    and Asynchronous processing
        Q-->>M: Consume INGRESS (full batch)
        M->>M: Claim inbox, prefetch mappings & bind monotonic seq
        M->>Q: Publish HISTORY
        M->>Q: Publish DELIVERY
        par Targeted online delivery
            Q-->>P: Consume DELIVERY (batch)
            P->>R: Batch read online:user:v2:{uid}
            P->>G: Multiplexed Netty direct push (:5149)
            G-->>Recv: CHAT_RECV (Protobuf)
            opt Recipient offline / unreachable
                P->>Q: Publish batch OFFLINE_PUSH
                Q-->>B: Consume OFFLINE_PUSH -> 5 vendor SDKs
            end
        and Batch history persistence
            Q-->>M: Consume HISTORY (batch)
            M->>DB: Cross-conversation batch write (history + mappings)
        end
    end
```

`HISTORY` 消费归属 `postmaster`，发送 ACK、历史批量落库与在线投递三条路径异步解耦。队列语义见 [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md) 与 [infra-queue/docs/DESIGN.md](server/infra/infra-queue/docs/DESIGN.md)。

</details>

---

## 快速开始

### 1. 一行脚本跑通双端 E2E

前置依赖：**JDK 25 · Go 1.26.0 · Docker & Docker Compose**。

```bash
./distro/docker/run-cheesebox-e2e.sh
```

自动拉起单节点 MongoDB 副本集、Redis 与 `bootstrap-all`，跑通 **IM Token 签发 → TCP 鉴权 → 发送与 ACK → 对端接收 → 送达/已读回执 → 撤回 → 历史可见** 全链路。设置 `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` 可在退出后保留中间件供交互调试。

### 2. 本地启动服务端与客户端

以 **PostgreSQL** + Redis 为主运行配置（先导入 `distro/postgres/schema-{business,history}.sql`）：

```bash
# 初始化 PostgreSQL 表结构
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql

# 终端 1：启动 all-in-one 服务端
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres
cd server && ./gradlew :bootstrap-all:bootRun

# 终端 2：启动 CheeseBox TUI（默认 Quick Dev 模式直连）
cd apps/CheeseBox && go run ./cmd/cheesebox

# 可选：启动 CheeseWeb / CheeseDesk 三端联调
cd apps/CheeseWeb && npm run dev
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245
```

<details>
<summary><strong>展开：切换其他存储扩展（MySQL / MongoDB）与 S2S 签发 IM Token 示例</strong></summary>

通过 `CHEESEIM_STORAGE_TYPE` 切换存储适配器（`postgres` / `mysql` / `mongo`），详见 [STORAGE.md](server/docs/architecture/STORAGE.md)：

```bash
# MySQL 8.0+（先执行 distro/mysql/schema-{business,history}.sql）
export CHEESEIM_STORAGE_TYPE=mysql
export CHEESEIM_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/cheese_im'

# MongoDB
export CHEESEIM_STORAGE_TYPE=mongo
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'
```

通过 S2S 管理面代签无状态 HS256 IM Token：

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
| TCP 长连接 | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket 长连接 | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

---

## 仓库与测试

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3（common / infra / services / runtime，20 子模块）
├── sdks/go/         通用 Go Client SDK（独立构建，零 Java 依赖）
├── apps/            CheeseBox (TUI) · CheeseDesk (Go Core + Wails v3) · CheeseWeb (React 19) · shared/cheese-ui
├── distro/          Docker Compose · Helm Chart · PostgreSQL（主实现）/ MySQL / Mongo 脚本 · E2E 脚本
└── docs/            全仓索引 · 协议契约 · 部署、观测、DLT 与灾备手册
```

```bash
cd server && ./gradlew check                              # Java 服务端测试 + 7 项架构边界与规范门禁
cd sdks/go && go test ./... && go build ./...             # Go SDK
cd apps/CheeseBox && go test -race ./...                  # CheeseBox TUI
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/... # CheeseDesk Go Core
cd apps/CheeseWeb && npm test && npm run build            # CheeseWeb
```

---

## 文档地图

| 主题 | 入口 |
| --- | --- |
| 全仓文档总索引 | [docs/INDEX.md](docs/INDEX.md) |
| 架构全景、存储规范与压测基线 | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [STORAGE.md](server/docs/architecture/STORAGE.md) · [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md) |
| 协议与 TCP/WS 帧规范 | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| 部署、Helm Chart 与客户端联调 | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) · [docs/CLIENT_RUNBOOK.md](docs/CLIENT_RUNBOOK.md) |
| 可观测性、DLT、灾备与压测 | [OBSERVABILITY.md](docs/OBSERVABILITY.md) · [DLT_RUNBOOK.md](docs/DLT_RUNBOOK.md) · [DISASTER_RECOVERY.md](docs/DISASTER_RECOVERY.md) · [perf README](server/perf/README.md) |
| AI 编码代理规范 | [AGENTS.md](AGENTS.md) · [server/AGENTS.md](server/AGENTS.md) |

License: [MIT](LICENSE)

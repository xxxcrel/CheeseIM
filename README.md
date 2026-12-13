<div align="center">

# CheeseIM

**面向自托管与高并发演进的模块化即时通信系统**

分布式消息服务端 · Go Client SDK · 网页 / 桌面 / 终端 全端客户端

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[English](README.en.md) · [客户端演示](#客户端演示) · [架构与不变量](#架构与不变量) · [高并发设计](#高并发热路径设计) · [快速开始](#快速开始) · [核心能力](#核心能力) · [模块与仓库](#模块与仓库) · [文档地图](#开发与文档)

</div>

---

### **邮局域模型**拆分实时通信链路：
- `postoffice` 负责长连接网关、本地异步发送接入与定向投递。
- `postmaster` 负责会话排序、历史读写归口、S2S 发送与群扩散。
- `postman` 负责纯内网批量在线路由投递与控制事件补偿。
- `postbox` 负责独立离线推送（信箱）服务与五厂商 SDK 适配。
- `bootstrap-all` 支持单 JVM 本地联调（进程内零回环在线直投）与零 MongoDB 运行，也支持独立服务 + Kafka + Redis Cluster + MongoDB / PostgreSQL / MySQL 8.0+ 的集群部署。

```text
Client ──TCP/WS (Protobuf)──> postoffice ──INGRESS (async)──> postmaster ──DELIVERY──> postman ──> postoffice ──> Client
                                                                  │                       │
                                                                  ├─ ConversationSeqAllocator (Lua + Storage atomic increment)
                                                                  ├─ HISTORY (batch) ──> Pluggable Storage (MongoDB / PostgreSQL / MySQL)
                                                                  ├─ GROUP_FANOUT ──> keyset paginated fanout
                                                                  └─ OFFLINE_PUSH ──> postbox ──> APNs/FCM/Huawei/Xiaomi/JPush
```

---

## 客户端演示

CheeseWeb、CheeseDesk与 CheeseBox（Bubble Tea 终端客户端）基于同一套 Protobuf 协议与服务端能力实现三端实时互通。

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
      <img src="docs/assets/demo/cheeseweb-settings.jpg" alt="CheeseWeb 与 CheeseDesk 统一外观设置" />
      <br />
      <sub><strong>多端统一设置（<code>@cheeseim/ui</code>）</strong> · 主题配色与静谧壁纸</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-chat.jpg" alt="CheeseBox TUI 终端会话" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · 极简细线分栏、送达/已读回执与浮动输入</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-palette.jpg" alt="CheeseBox TUI 全局命令面板" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · <code>Ctrl+K</code> 全局命令面板与快速跳转</sub>
    </td>
  </tr>
</table>

---

## 架构与不变量

### 核心工程不变量

| 维度 | 设计约束 | 实现位置 |
| --- | --- | --- |
| **唯一协议源** | TCP 与 WebSocket 共用 `message_protocol.proto` 二进制帧，无 JSON 命令体分支；网关强制覆写 `sender/source/platform` 并校验内容字节上限。 | [`message_protocol.proto`](server/common/common-api/src/main/proto/message_protocol.proto) · [`ChatMessageHandler`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatMessageHandler.java) |
| **单调序号与幂等** | 会话 `seq` 唯一走分段号段分配器（Redis Lua + 存储层原子递增）；`readSeq` / `deliveredSeq` 按单调推进批量落盘（Mongo 按 `_id` + `$max` 无序 `BulkOperations`，PostgreSQL / MySQL 走方言原子 `GREATEST` upsert），消除乱序回退与冲突重试。 | [`ConversationSeqAllocator`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/UserConversationSyncPointRepositoryImpl.java) |
| **可插拔存储引擎** | 在线运行态采用单一全局存储引擎 `cheeseim.storage.type`（`mongo` / `postgres` / `mysql`）并按进程域门控（`enabled-domains`）按需装配；关系型内核基于 `distro/` DDL 驱动的 jOOQ 类型安全 DSL 实现 PG/MySQL 共用，非 Mongo 运行时由 `StorageMongoAutoConfigurationFilter` 启动期过滤全部 Mongo 自动装配，Actuator `readiness` 统一探活 `storage`。 | [`StorageEngineType`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/storage/StorageEngineType.java) · [`StorageMongoAutoConfigurationFilter`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/storage/StorageMongoAutoConfigurationFilter.java) · [`SqlDialect`](server/infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/dialect/SqlDialect.java) |
| **热路径隔离与直推韧性** | Linux 自动启用 Netty Epoll + `SO_REUSEPORT`（macOS KQueue / 其余 NIO）并共享 EventLoop；租约有效内心跳直返 EventLoop；断连远端 Redis 清理移出分片锁；单 JVM 经 `LocalAwareGatewayPushTransport` 进程内直投，跨节点走 `NettyGatewayPushTransport` 多路复用直推，隔离链路快断、超时 AIMD 并发降载与 CAS 单探针 `HALF_OPEN` 恢复。 | [`NettyTransportSupport`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`LocalAwareGatewayPushTransport`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/LocalAwareGatewayPushTransport.java) · [`NettyGatewayPushTransport`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java) |
| **Redis Cluster 与有界内存** | 跨 slot 批操作统一经 Lettuce 异步批执行 + `EVALSHA`（`NOSCRIPT` 分片回退）；`uc:*` / `conv:maxSeq:*` 热状态默认 7 天 TTL、冷读回源存储层；`idem:*` 集群默认 15 分钟短 TTL。 | [`RedisClusterSafeBatchExecutor`](server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`GatewayPushServer`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/push/GatewayPushServer.java) |
| **零正授权缓存** | 会话访问权限按规范 ID（`s:/n:`）与实时群成员事实（多群单次 `findInGroups` 批查）判定，仓储异常严格 fail-closed，退出群立即生效。 | [`ConversationPermissionServiceImpl`](server/services/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **构建期边界门禁** | `./gradlew check` 强制执行 6 项架构边界校验（History / Queue / BusinessStorage / State / ModuleDependencyGraph / PackageOwnership）与代码规范校验，禁止业务模块越过 port 直连存储或驱动。 | [`server/build.gradle`](server/build.gradle) |

### 服务总览

![CheeseIM 服务总览](docs/assets/cheeseim-architecture.svg)

- **控制面**：`api-server` 承接 HTTP 入口，基于无状态 HS256 IM Token（`ImTokenAuthenticator` + Redis `TokenRevocationStore`）本地鉴权，并提供 `/api/server/**` S2S 管理面，委托 `business`（社交 / 权限 / 同步）；历史查询、撤回与 S2S 代发统一路由至 `postmaster`。
- **消息主干**：`postoffice → INGRESS → postmaster → DELIVERY → postman`，`postoffice` 经无状态 `MessageSendPipeline` 本地异步入队消除网关到接入层的额外 RPC 跳数；`postmaster` 负责整批 inbox 幂等、唯一 `seq` 分配、微批历史持久化与普通群扩散。
- **投递与离线解耦**：`postman` 仅运行于纯内网，批量直读 Redis 在线路由；单 JVM 模式经 `LocalAwareGatewayPushTransport` 直接走进程内异步投递，集群模式经 `NettyGatewayPushTransport` 多路复用并发直推至目标 `postoffice` 节点（`GatewayPushServer:5149`）；离线或全节点不可达时批量发布 `OFFLINE_PUSH`，由独立离线推送服务 `postbox` 消费并执行五厂商推送。

### 回执与送达语义

| 回执 / 状态 | 语义 | 边界 |
| --- | --- | --- |
| `CHAT_SEND_ACK / BROKER_ACCEPTED` | 发送入口已入队并返回稳定 `serverMsgId` | 与历史落库、对端在线接收解耦 |
| `CHAT_DELIVERY` | 接收端设备确认送达高水位（CheeseBox 落盘后回传） | 不等同于已读 |
| `CHAT_READ` | 用户会话已读水位单调推进 | 异步同步至其他在线端 |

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
    participant DB as Storage (Mongo / PG / MySQL)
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

`HISTORY` 消费归属 `postmaster`，发送 ACK、历史批量落库与在线投递三条路径异步解耦。Kafka 与 Chronicle 队列语义见 [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md)。

</details>

---

## 高并发热路径设计

详细演进路径、瓶颈消除明细与 1w 连接 PostgreSQL 17 实测基准见 [OPTIMIZATION_PATH_AND_BENCHMARKS.md](server/docs/architecture/OPTIMIZATION_PATH_AND_BENCHMARKS.md)、[MILLION_DAU_TRANSFORMATION_DESIGN.md](server/docs/architecture/MILLION_DAU_TRANSFORMATION_DESIGN.md) 与 [CODE_SIMPLIFICATION_DESIGN.md](server/docs/architecture/CODE_SIMPLIFICATION_DESIGN.md)：

| 模块 | 设计 |
| --- | --- |
| **Redis Cluster 批处理** | `RedisClusterSafeBatchExecutor` 替代跨槽 `executePipelined`；路由批量 `HGETALL`（`findByUsers`）、租约、缓存、inbox 批量统一走 `EVALSHA` + 分片 `NOSCRIPT` 回退 |
| **持久层与登录路径** | `HistoryEventListener` 微批（`batchSize=200`）跨会话合并落盘（Mongo 无序 `BulkOperations` / jOOQ 批量 upsert）并单调推进 `durableSeq`；PostgreSQL 生产 DDL 配置 `fillfactor=70`、`reWriteBatchedInserts=true` 与 32 路分区/Citus 模板；`IngressEventListener` 单管线整批预取已落盘映射；`ReadSeq` / `DeliverySeq` 分片多 worker 单调批量落盘；登录多群单次 `findInGroups` 批查 |
| **网关传输层** | 原生 Epoll/KQueue + 共享 EventLoop；`LocalConnectionRegistry` 隔离内存索引与 1024 分片锁，`ConnectionManager` 远端清理移出锁外并异步驱逐；`AuthAdmissionLimiter` 令牌桶 + `statusExecutor` 隔离防队头阻塞；`ShardedPeriodicBatchBuffer` 统一心跳与 Murmur3 抖动租约续期；本地异步发送（`sendAsync` + 单连接 `max-inflight-sends-per-conn=16` 429 背压）；`RedisDeliveryDedupStore` L1 终态短路 |
| **Kafka 与 Chronicle 吞吐** | Kafka 集群默认按主题配置分区（`ingress`/`history`/`group-fanout`/`offlinepush`=64、`delivery`=128，`.DLT` 自动继承），默认关闭 2PC 事务走幂等直发与 `AckMode.BATCH`，全面启用 `groupByKey=false` 批消费，支持按索引单条故障隔离与不可重试异常直达 `.DLT`、`SmartLifecycle` 优雅停机；Chronicle 支持分片消费与渐进退避重试 |
| **并发在线与离线信箱** | 单 JVM 经 `LocalAwareGatewayPushTransport` 零回环直投；跨节点走纯二进制 Protobuf `GatewayPushServer`（`:5149`）+ `NettyGatewayPushTransport`（64 条合帧、断链快断 + 超时 AIMD + 单探针 `HALF_OPEN`），不可达节点快退批量发布 `OFFLINE_PUSH`；独立服务 `postbox` 物理隔离批编排池与厂商派发池，按厂商 `Semaphore` 并发舱壁与 Android OEM 路由精准推送 |
| **热状态与公共原语** | 全仓 7 处 L1 驱逐缓存统一收敛至 `BoundedLocalCache`；`uc:*` / `conv:maxSeq:*` 配置 7 天 TTL；控制事件 16 桶并发与全离线首轮快速收敛；超级群 `SuperGroupSeqNudgeService` 节流在线提示；低基数 Micrometer 指标 |

---

## 快速开始

### 1. 一行脚本跑通真实双端 E2E

前置依赖：**JDK 25 · Go 1.26.0 · Docker & Docker Compose**。在仓库根目录执行：

```bash
./distro/docker/run-cheesebox-e2e.sh
```

脚本自动拉起 MongoDB 单节点副本集与 Redis、注入本地测试密钥、启动 `bootstrap-all` 并执行真实双用户端到端闭环：
**签发无状态 IM Token → TCP 鉴权 → 发消息与 broker ACK → 对端接收 → 送达/已读回执 → 撤回 → 历史最终可见。**

> 退出时默认停止中间件与服务端；设置 `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` 可保留中间件以便继续手工调试。

### 2. 启动服务端与多端客户端（CheeseBox / CheeseWeb / CheeseDesk）

默认使用 MongoDB（**副本集**，会话创建在开启事务时依赖副本集）+ Redis，也可通过 `CHEESEIM_STORAGE_TYPE=postgres` / `mysql` 零 MongoDB 运行：

**终端 1：启动 all-in-one 服务端（默认 MongoDB）**

```bash
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'

cd server && ./gradlew :bootstrap-all:bootRun
```

<details>
<summary><strong>展开：使用 PostgreSQL 零 MongoDB 启动 <code>bootstrap-all</code></strong></summary>

先初始化业务表与历史表 DDL（MySQL 8.0+ 对应脚本见 `distro/mysql/`）：

```bash
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql
```

启动 `bootstrap-all`（无需 MongoDB 进程，亦可通过 `cheeseim.storage.postgres.history-url` 将历史库物理拆分为独立同构实例）：

```bash
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres

cd server && ./gradlew :bootstrap-all:bootRun
```

</details>

**终端 2：启动 CheeseBox TUI**

```bash
cd apps/CheeseBox
go run ./cmd/cheesebox
```

默认以 **Quick Dev** 模式登录（输入用户 ID / 手机号与可选昵称即可直连）；按 `F2` / `Ctrl+E` 可切换 `IM Token` 模式，按 `F3` / `Ctrl+O` 可在登录页编辑 API / TCP 端点与 S2S Secret。登录后支持 `Ctrl+K` 全局命令面板、`/` 交互式命令补全、`f` 会话筛选与 `Ctrl+O` 会话详情栏。

**可选：同时启动 CheeseWeb 与 CheeseDesk 三端联调**

```bash
# CheeseWeb 浏览器端（默认 http://127.0.0.1:5173/）
cd apps/CheeseWeb && npm run dev

# CheeseDesk 桌面端（Go Core + Wails v3）
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245
```

| 本地服务入口 | 默认地址 | 协议 |
| --- | --- | --- |
| HTTP 控制面 | `http://127.0.0.1:18079` | REST JSON |
| TCP 实时通道 | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket 通道 | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

<details>
<summary><strong>展开：S2S 代签 IM Token 示例（curl）</strong></summary>

业务后端可通过 `/api/server/tokens`（携带 `X-IM-Server-Secret`）代签无状态 HS256 IM Token，客户端持同一 Token 直接访问 HTTP 控制面与 TCP/WS 网关：

```bash
curl -sS -X POST http://127.0.0.1:18079/api/server/tokens \
  -H 'Content-Type: application/json' \
  -H "X-IM-Server-Secret: ${CHEESEIM_SERVER_API_SECRET}" \
  -d '{"userId":"user-1","deviceId":"dev-user-1","platformId":1}'
```

更多环境排查与副本集初始化步骤见 [客户端联调手册](docs/client-runbook.md)。

</details>

---

## 核心能力

| 领域 | 架构与能力 |
| --- | --- |
| **鉴权与连接** | 无状态 HS256 IM Token（双密钥轮换）+ Redis 单 key 撤销态、S2S 管理面 `/api/server/**`、TCP/WS 统一 Protobuf、EventLoop 心跳快路径、Netty 直连定向踢线 |
| **消息与群聊** | 单聊、普通群异步 keyset 写扩散、超级群读扩散、稳定 `serverMsgId`、分段 `seq`、可插拔历史存储（Mongo 100 条/块或 PostgreSQL / MySQL 关系型表）、同 JVM 零回环快路径与跨节点直推 |
| **可插拔存储** | `MongoDB` / `PostgreSQL` / `MySQL 8.0+` 单一全局在线引擎切换与同构物理双库拆库、零 MongoDB 运行时自动过滤、统一 `storage` 就绪探针与双域权威 DDL 脚本 |
| **同步与控制流** | 会话列表/设置、seq 区间补拉、read snapshot、设备送达/已读/撤回/输入中通知、控制事件 cursor 增量同步 |
| **社交关系** | 好友申请与审批、好友列表、黑名单校验、群成员管理与实时权限聚合查询 |
| **离线推送** | APNs / FCM / Huawei / Xiaomi / JPush 五厂商适配（默认关闭）、日配额 Lua 原子预占 |
| **客户端** | Go Client SDK（含 `engine` 状态机与本地会话/昵称收敛）、CheeseBox TUI（True-Color 极简细线布局、`Ctrl+K` 命令面板、`/` 补全弹窗）、CheeseWeb 浏览器端与 CheeseDesk 跨平台桌面端（Go Core + Wails v3，共享 `@cheeseim/ui` 设计系统与静谧壁纸）、双端自动化 E2E |
| **云原生与运维** | Docker Compose / Helm Chart、Micrometer + Prometheus 指标、`ops-cli` DLT 受控 redrive、k6 / Chaos 压测与演练脚本 |

---

## 模块与仓库

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 · Gradle（17 个子模块，按 4 层归类）
│   ├── common/      common-api · common-core
│   ├── infra/       infra-queue · infra-state · storage-mongo · storage-jdbc · storage-postgres · storage-mysql · config
│   ├── services/    api-server · business · postoffice · postbox · postmaster · postman
│   └── runtime/     bootstrap-all · ops-cli
├── sdks/go/         通用 Go Client SDK（独立构建，零 Java 依赖）
├── apps/CheeseBox/  基于 Go SDK 的终端聊天客户端与本地 IM Token 签发工具
├── apps/CheeseDesk/ 跨平台轻内存桌面端（Go Core + Wails v3 + `@cheeseim/ui`）
├── apps/CheeseWeb/  浏览器客户端（React 19 + WebSocket Binary Protobuf + `@cheeseim/ui`）
├── apps/shared/     跨端共享 UI 设计系统与组件包（`@cheeseim/ui`）
├── distro/          Docker Compose · Helm Chart · Mongo / PostgreSQL / MySQL 脚本 · E2E 脚本
└── docs/            协议契约 · 部署运行 · 联调手册 · 架构评估与验收账本
```

### 6 个可独立部署的业务服务

| 服务 | 职责 | 架构快照 |
| --- | --- | --- |
| `api-server` | HTTP Controller / Facade、无状态 IM Token 鉴权、S2S 管理面、边缘限流与幂等 | [`ARCH.md`](server/services/api-server/ARCH.md) |
| `business` | 用户、好友、黑名单、群、会话、实时访问权限、同步点与控制事件 outbox | [`ARCH.md`](server/services/business/ARCH.md) |
| `postoffice` | Netty TCP/WS 网关、本地异步发送接入、连接生命周期、在线路由、登录租约与直连推流接收端 | [`ARCH.md`](server/services/postoffice/ARCH.md) |
| `postbox` | 独立离线推送（信箱）服务：`OFFLINE_PUSH` 消费、推送租约状态机、日配额与五厂商 SDK 适配 | [`ARCH.md`](server/services/postbox/ARCH.md) |
| `postmaster` | `INGRESS` 整批编排、唯一 seq 分配、微批 `HISTORY` 落库、历史查询、S2S `MessageSender` 与普通群 fanout | [`ARCH.md`](server/services/postmaster/ARCH.md) |
| `postman` | 纯内网在线投递服务：批量 Redis 路由查询、同 JVM 直投 / 跨节点多路复用 Netty 直推、控制事件补偿与批量 `OFFLINE_PUSH` 生产 | [`ARCH.md`](server/services/postman/ARCH.md) |

<details>
<summary><strong>展开：其余 11 个共享库、基础设施 adapter 与运行入口</strong></summary>

| 模块 | 角色 |
| --- | --- |
| `common/common-api` | 跨进程 RPC / 领域模型 / 事件 / 枚举与唯一 Protobuf 契约源 |
| `common/common-core` | Repository / Queue / Cache / State port、存储引擎 SPI 与零 Mongo 过滤器、无状态发送管线（`MessageSendPipeline`）、`LocalAwareGatewayPushTransport` / `NettyGatewayPushTransport`、无状态 IM Token 编解码与 `ConversationSeqAllocator` |
| `infra/infra-queue` | Kafka / Chronicle Queue 运行时 adapter、分区契约校验、渐进退避重试与 DLT 处理 |
| `infra/infra-state` | Redis 状态 adapter、`RedisClusterSafeBatchExecutor` 与撤销态/seq Lua |
| `infra/storage-mongo` | MongoDB 业务与消息历史双域适配器（`message_block` 分块历史、业务仓储与事务，受 `enabled-domains` 门控） |
| `infra/storage-jdbc` | 驱动无关关系型存储核心（jOOQ DDL 代码生成与强类型 SQL DSL、`SqlDialect` SPI、Hikari 生命周期管理、全量 business + history 仓储、保留期清理调度与契约 TCK） |
| `infra/storage-postgres` | PostgreSQL 方言实现、双域自动装配（共享连接池与独立历史库切换）及生产 HOT 调优 DDL |
| `infra/storage-mysql` | MySQL 8.0+ 方言实现、双域自动装配与双域 DDL |
| `infra/config` | 各模块与 profile（`all-in-one` / `cluster` / `redis-cluster`）YAML 配置与 `cheeseim.storage.*` 声明 |
| `runtime/bootstrap-all` | 单 JVM 本地开发入口（Chronicle + Dubbo injvm + 进程内直投；支持 Mongo / PostgreSQL / MySQL + Redis） |
| `runtime/ops-cli` | 独立 DLT 查询与受控单条 redrive 运维命令行工具（支持全存储引擎） |

</details>

### 运行模式

| 模式 | 队列与调用 | 适用场景 |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + 本地 Redis + Mongo / PostgreSQL / MySQL | 本地快速开发、双端联调与单机 1w 压测 |
| `standalone` | 可选 Chronicle/Kafka + Consul + Dubbo | 按模块拆分调试与服务边界验证 |
| `cluster` | Kafka + Consul + Dubbo + Redis Cluster/Sentinel + Mongo / PostgreSQL / MySQL | 多副本集群部署、容量压测与故障演练 |

---

## 开发与文档

### 全仓构建与验收命令

```bash
# Java 服务端全量测试 + 架构边界与代码规范门禁
cd server && ./gradlew check

# Go SDK 测试与构建
cd sdks/go && go test ./... && go build ./...

# CheeseBox TUI 测试与构建
cd apps/CheeseBox && go test -race ./... && go build ./...

# CheeseDesk Go Core 测试
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/...

# CheeseWeb 构建与测试
cd apps/CheeseWeb && npm test && npm run build
```

### 文档地图

| 主题 | 文档入口 |
| --- | --- |
| 全仓文档总索引与状态 | [docs/INDEX.md](docs/INDEX.md) |
| 架构评估、优化路径与压测报告 | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [OPTIMIZATION_PATH_AND_BENCHMARKS.md](server/docs/architecture/OPTIMIZATION_PATH_AND_BENCHMARKS.md) · [STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md](server/docs/architecture/STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md) · [MILLION_DAU_TRANSFORMATION_DESIGN.md](server/docs/architecture/MILLION_DAU_TRANSFORMATION_DESIGN.md) · [CODE_SIMPLIFICATION_DESIGN.md](server/docs/architecture/CODE_SIMPLIFICATION_DESIGN.md) |
| 缺陷审查与修复验收账本 | [review-remediation-plan-2026-09-30.md](docs/review-remediation-plan-2026-09-30.md) |
| 协议与 TCP/WS 帧规范 | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| 客户端联调与 E2E 手册 | [docs/client-runbook.md](docs/client-runbook.md) |
| 部署、运行模式与 Helm Chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| 可观测性、DLT、灾备与压测 | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) · [1w TCP 压测手册](server/perf/tcp-1w/README.md) |
| 系统架构图（中 / 英 / HTML 预览） | [cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg) · [cheeseim-architecture.en.svg](docs/assets/cheeseim-architecture.en.svg) · [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html) |
| AI 编码代理开发规范 | [AGENTS.md](AGENTS.md) |

License: [MIT](LICENSE)

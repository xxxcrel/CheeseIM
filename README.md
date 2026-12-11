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
- `postmaster` 负责会话排序、历史块读写归口、S2S 发送与群扩散。
- `postman` 负责纯内网批量在线路由投递与控制事件补偿。
- `postbox` 负责独立离线推送（信箱）服务与五厂商 SDK 适配。
- `bootstrap-all` 单 JVM 本地联调，也支持独立服务 + Kafka + Redis Cluster + MongoDB 的集群部署。

```text
Client ──TCP/WS (Protobuf)──> postoffice ──INGRESS (async)──> postmaster ──DELIVERY──> postman ──> postoffice ──> Client
                                                                  │                       │
                                                                  ├─ ConversationSeqAllocator (Lua + Mongo $inc)
                                                                  ├─ HISTORY (batch) ──> Mongo 100-msg block storage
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
| **单调序号与幂等** | 会话 `seq` 唯一走分段号段分配器（Redis Lua + Mongo `$inc`）；`readSeq` / `deliveredSeq` 仅按 `_id` + Mongo `$max` 无序 `BulkOperations` 推进，消除乱序回退与 E11000。 | [`ConversationSeqAllocator`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/infra/storage-business/src/main/java/com/cheeseocean/im/storage/business/mongo/impl/UserConversationSyncPointRepositoryImpl.java) |
| **热路径并发隔离** | Linux 自动启用 Netty Epoll + `SO_REUSEPORT`（macOS KQueue / 其余 NIO）并共享 EventLoop；租约有效内心跳直返 EventLoop；断连远端 Redis 清理移出分片锁；在线投递与跨节点 `KICKOFF` 统一走 Netty 多路复用直连推流通道。 | [`NettyTransportSupport`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`GatewayPushServer`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/push/GatewayPushServer.java) |
| **Redis Cluster 与有界内存** | 跨 slot 批操作统一经 Lettuce 异步批执行 + `EVALSHA`（`NOSCRIPT` 分片回退）；`uc:*` / `conv:maxSeq:*` 热状态默认 7 天 TTL、冷读回源 Mongo；`idem:*` 集群默认 15 分钟短 TTL。 | [`RedisClusterSafeBatchExecutor`](server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`NettyGatewayPushTransport`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java) |
| **零正授权缓存** | 会话访问权限按规范 ID（`s:/n:`）与实时群成员事实（多群单次 `findInGroups` 批查）判定，仓储异常严格 fail-closed，退出群立即生效。 | [`ConversationPermissionServiceImpl`](server/services/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **构建期边界门禁** | `./gradlew check` 强制执行 4 项架构边界校验（History / Queue / BusinessStorage / State）与代码规范校验，禁止业务模块越过 port 直连驱动。 | [`server/build.gradle`](server/build.gradle) |

### 服务总览

![CheeseIM 服务总览](docs/assets/cheeseim-architecture.svg)

- **控制面**：`api-server` 承接 HTTP 入口，基于无状态 HS256 IM Token（`ImTokenAuthenticator` + Redis `TokenRevocationStore`）本地鉴权，并提供 `/api/server/**` S2S 管理面，委托 `business`（社交 / 权限 / 同步）；历史查询、撤回与 S2S 代发统一路由至 `postmaster`。
- **消息主干**：`postoffice → INGRESS → postmaster → DELIVERY → postman`，`postoffice` 经无状态 `MessageSendPipeline` 本地异步入队消除网关到接入层的额外 RPC 跳数；`postmaster` 负责整批 inbox 幂等、唯一 `seq` 分配、微批历史落块与普通群扩散。
- **投递与离线解耦**：`postman` 仅运行于纯内网，批量直读 Redis 在线路由并经 `NettyGatewayPushTransport` 多路复用并发直推至目标 `postoffice` 节点（`GatewayPushServer:5149`）；离线或全节点不可达时批量发布 `OFFLINE_PUSH`，由独立离线推送服务 `postbox` 消费并执行五厂商推送。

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
    participant DB as MongoDB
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
        and Block history persistence
            Q-->>M: Consume HISTORY (batch)
            M->>DB: Cross-conversation Unordered BulkWrite (blocks + mappings)
        end
    end
```

`HISTORY` 消费归属 `postmaster`，发送 ACK、历史落块与在线投递三条路径异步解耦。Kafka 与 Chronicle 队列语义见 [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md)。

</details>

---

## 高并发热路径设计

详细设计见 [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md)：

| 模块 | 设计 |
| --- | --- |
| **Redis Cluster 批处理** | `RedisClusterSafeBatchExecutor` 替代跨槽 `executePipelined`；路由批量 `HGETALL`（`findByUsers`）、租约、缓存、inbox 批量统一走 `EVALSHA` + 分片 `NOSCRIPT` 回退 |
| **持久层与登录路径** | `HistoryEventListener` 微批（`batchSize=200`）跨会话合并 `BulkOperations` 落盘；`IngressEventListener` 整批预取已落盘映射；`updateReadSeq` 按 `_id` + `$max` 无序 BulkWrite；`ReadSeq` / `DeliverySeq` 分片多 worker 批量落盘；登录多群单次 `findInGroups` 批查 |
| **网关传输层** | 原生 Epoll/KQueue + 共享 EventLoop；本地异步发送（`sendAsync` + 独立回调池 + 单连接 `max-inflight-sends-per-conn=16` 429 背压）；OS 动态 socket 缓冲、`backlog=16384`、WS 默认关闭 zlib 压缩、15s 认证前超时、`@Sharable` 单例复用；断连远端清理队列 `120000`；心跳 EventLoop 快路径；Murmur3 抖动续租 |
| **Kafka 吞吐模型** | 按 topic 独立配置分区（集群默认 `ingress`/`delivery`/`history`=32，`group-fanout`/`offlinepush`=16，`.DLT` 自动继承）；默认关闭 2PC 事务走幂等直发与 `AckMode.BATCH`；`ingress` / `history` / `delivery` 全面启用 `groupByKey=false` 批消费 |
| **并发在线与离线隔离** | `GatewayPushServer`（`:5149`）+ `NettyGatewayPushTransport.pushDeliveryAsync` 持久多路复用并发直推；`postman` 纯内网批量查路由与直推，离线时批量投递 `OFFLINE_PUSH` 至独立服务 `postbox` 执行五厂商推送 |
| **热状态治理与指标** | `uc:*` / `conv:maxSeq:*` 配置 7 天 TTL；控制事件空扫指数退避；seq 分配抖动指数退避；低基数 Micrometer 网关与投递指标 |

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

准备已初始化的 MongoDB **副本集**与 Redis（会话创建依赖 Mongo 事务，单机非副本集不可替代）：

**终端 1：启动 all-in-one 服务端**

```bash
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'

cd server && ./gradlew :bootstrap-all:bootRun
```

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
| **消息与群聊** | 单聊、普通群异步 keyset 写扩散、超级群读扩散、稳定 `serverMsgId`、分段 `seq`、100 条/块历史存储、按 `gatewayNode` 直连投递 |
| **同步与控制流** | 会话列表/设置、seq 区间补拉、read snapshot、设备送达/已读/撤回/输入中通知、控制事件 cursor 增量同步 |
| **社交关系** | 好友申请与审批、好友列表、黑名单校验、群成员管理与实时权限聚合查询 |
| **离线推送** | APNs / FCM / Huawei / Xiaomi / JPush 五厂商适配（默认关闭）、日配额 Lua 原子预占 |
| **客户端** | Go Client SDK（含 `engine` 状态机与本地会话/昵称收敛）、CheeseBox TUI（True-Color 极简细线布局、`Ctrl+K` 命令面板、`/` 补全弹窗）、CheeseWeb 浏览器端与 CheeseDesk 跨平台桌面端（Go Core + Wails v3，共享 `@cheeseim/ui` 设计系统与静谧壁纸）、双端自动化 E2E |
| **云原生与运维** | Docker Compose / Helm Chart、Micrometer + Prometheus 指标、`ops-cli` DLT 受控 redrive、k6 / Chaos 压测与演练脚本 |

---

## 模块与仓库

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 · Gradle（15 个子模块，按 4 层归类）
│   ├── common/      common-api · common-core
│   ├── infra/       infra-queue · infra-state · storage-history · storage-business · config
│   ├── services/    api-server · business · postoffice · postbox · postmaster · postman
│   └── runtime/     bootstrap-all · ops-cli
├── sdks/go/         通用 Go Client SDK（独立构建，零 Java 依赖）
├── apps/CheeseBox/  基于 Go SDK 的终端聊天客户端与本地 IM Token 签发工具
├── apps/CheeseDesk/ 跨平台轻内存桌面端（Go Core + Wails v3 + `@cheeseim/ui`）
├── apps/CheeseWeb/  浏览器客户端（React 19 + WebSocket Binary Protobuf + `@cheeseim/ui`）
├── apps/shared/     跨端共享 UI 设计系统与组件包（`@cheeseim/ui`）
├── distro/          Docker Compose · Helm Chart · Mongo 迁移 · E2E 脚本
└── docs/            协议契约 · 部署运行 · 联调手册 · 架构评估与验收账本
```

### 6 个可独立部署的业务服务

| 服务 | 职责 | 架构快照 |
| --- | --- | --- |
| `api-server` | HTTP Controller / Facade、无状态 IM Token 鉴权、S2S 管理面、边缘限流与幂等 | [`ARCH.md`](server/services/api-server/ARCH.md) |
| `business` | 用户、好友、黑名单、群、会话、实时访问权限、同步点与控制事件 outbox | [`ARCH.md`](server/services/business/ARCH.md) |
| `postoffice` | Netty TCP/WS 网关、本地异步发送接入、连接生命周期、在线路由、登录租约与直连推流接收端 | [`ARCH.md`](server/services/postoffice/ARCH.md) |
| `postbox` | 独立离线推送（信箱）服务：`OFFLINE_PUSH` 消费、推送租约状态机、日配额与五厂商 SDK 适配 | [`ARCH.md`](server/services/postbox/ARCH.md) |
| `postmaster` | `INGRESS` 整批编排、唯一 seq 分配、微批 `HISTORY` 落块、历史查询、S2S `MessageSender` 与普通群 fanout | [`ARCH.md`](server/services/postmaster/ARCH.md) |
| `postman` | 纯内网在线投递服务：批量 Redis 路由查询、多路复用 Netty 并发直推、控制事件补偿与批量 `OFFLINE_PUSH` 生产 | [`ARCH.md`](server/services/postman/ARCH.md) |

<details>
<summary><strong>展开：其余 9 个共享库、基础设施 adapter 与运行入口</strong></summary>

| 模块 | 角色 |
| --- | --- |
| `common/common-api` | 跨进程 RPC / 领域模型 / 事件 / 枚举与唯一 Protobuf 契约源 |
| `common/common-core` | Repository / Queue / Cache / State port、无状态发送管线（`MessageSendPipeline`）、`OfflinePushEventFactory`、`AsyncGatewayPushTransport`、无状态 IM Token 编解码与 `ConversationSeqAllocator` |
| `infra/infra-queue` | Kafka / Chronicle Queue 运行时 adapter、分区契约校验与 DLT 处理 |
| `infra/infra-state` | Redis 状态 adapter、`RedisClusterSafeBatchExecutor` 与撤销态/seq Lua |
| `infra/storage-history` | 消息历史块（`message_block`）与 ID 映射（`message_id_mapping`）Mongo 实现 |
| `infra/storage-business` | 用户、好友、群、会话、同步位点与控制事件 Mongo 实现 |
| `infra/config` | 各模块与 profile（`all-in-one` / `cluster` / `redis-cluster`）YAML 配置 |
| `runtime/bootstrap-all` | 单 JVM 本地开发入口（Chronicle + Dubbo injvm；仍需 Mongo / Redis） |
| `runtime/ops-cli` | 独立 DLT 查询与受控单条 redrive 运维命令行工具 |

</details>

### 运行模式

| 模式 | 队列与调用 | 适用场景 |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + 单机 Redis/Mongo | 本地快速开发与双端功能联调 |
| `standalone` | 可选 Chronicle/Kafka + Consul + Dubbo | 按模块拆分调试与服务边界验证 |
| `cluster` | Kafka + Consul + Dubbo + Redis Cluster/Sentinel + Mongo 副本/分片 | 多副本集群部署、容量压测与故障演练 |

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
| 架构评估与演进方案 | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md) · [POSTBOX_RESHAPE_AND_HARDENING_PLAN.md](server/docs/architecture/POSTBOX_RESHAPE_AND_HARDENING_PLAN.md) · [NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md](server/docs/architecture/NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md) |
| 缺陷审查与修复验收账本 | [review-remediation-plan-2026-09-30.md](docs/review-remediation-plan-2026-09-30.md) |
| 协议与 TCP/WS 帧规范 | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| 客户端联调与 E2E 手册 | [docs/client-runbook.md](docs/client-runbook.md) |
| 部署、运行模式与 Helm Chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| 可观测性、DLT、灾备与压测 | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) |
| 系统架构图（中 / 英 / HTML 预览） | [cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg) · [cheeseim-architecture.en.svg](docs/assets/cheeseim-architecture.en.svg) · [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html) |
| AI 编码代理开发规范 | [AGENTS.md](AGENTS.md) |

License: [MIT](LICENSE)

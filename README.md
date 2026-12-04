<div align="center">

# CheeseIM

**面向自托管与高并发演进的模块化即时通信系统**

Java 17 分布式消息服务端 · Go Client SDK · CheeseBox TUI

[![Java](https://img.shields.io/badge/Java-17-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.4-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.2.8-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.24-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[English](README.en.md) · [架构与不变量](#架构与不变量) · [百万级设计](#百万级演进设计) · [快速开始](#快速开始) · [能力与边界](#能力与验收边界) · [模块与仓库](#模块与仓库) · [文档地图](#开发与文档)

</div>

---

CheeseIM 以**邮局域模型**拆分实时通信链路：`postoffice` 负责长连接网关与定向投递，`postbox` 负责消息接入与历史查询，`postmaster` 负责会话排序、历史落块与群扩散，`postman` 负责在线结果聚合与离线厂商推送。同一套代码既支持 `bootstrap-all` 单 JVM 本地联调，也支持独立服务 + Kafka + Redis Cluster + MongoDB 的集群部署。

```text
Client ──TCP/WS (Protobuf)──> postoffice ──> postbox ──INGRESS──> postmaster ──DELIVERY──> postman ──> postoffice ──> Client
                                                                       │                       │
                                                                       ├─ ConversationSeqAllocator (Lua + Mongo $inc)
                                                                       ├─ HISTORY ──> Mongo 100-msg block storage
                                                                       └─ GROUP_FANOUT ──> keyset paginated fanout
```

> **项目状态声明**：核心消息链路、百万级演进重设计（`M1M-01 ~ M1M-06`）与 4 项架构边界门禁均已在代码与确定性单测/本地 E2E 层落地；真实分布式集群下的百万连接长压与 Chaos 故障演练尚未执行，完整边界见 [架构评估](server/docs/architecture/ASSESSMENT.md) 与 [修复验收账本](docs/review-remediation-plan-2026-09-30.md)。

---

## 架构与不变量

### 核心工程不变量

| 维度 | 设计约束 | 实现位置 |
| --- | --- | --- |
| **唯一协议源** | TCP 与 WebSocket 共用 `message_protocol.proto` 二进制帧，无 JSON 命令体分支；网关强制覆写 `sender/source/platform` 并校验内容字节上限。 | [`message_protocol.proto`](server/common-api/src/main/proto/message_protocol.proto) · [`ChatMessageHandler`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatMessageHandler.java) |
| **单调序号与幂等** | 会话 `seq` 唯一走分段号段分配器（Redis Lua + Mongo `$inc`）；`readSeq` / `deliveredSeq` 仅按 `_id` + Mongo `$max` 无序 `BulkOperations` 推进，消除乱序回退与 E11000。 | [`ConversationSeqAllocator`](server/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/storage-business/src/main/java/com/cheeseocean/im/common/core/business/mongo/impl/UserConversationSyncPointRepositoryImpl.java) |
| **热路径并发隔离** | Linux 自动启用 Netty Epoll + `SO_REUSEPORT`（macOS KQueue / 其余 NIO）并共享 EventLoop；租约有效内心跳直返 EventLoop；断连远端 Redis 清理移出分片锁；`KICKOFF` 走控制优先队列避免队头阻塞。 | [`NettyTransportSupport`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`NodeDeliveryPoller`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/delivery/NodeDeliveryPoller.java) |
| **Redis Cluster 与有界内存** | 跨 slot 批操作统一经 Lettuce 异步批执行 + `EVALSHA`（`NOSCRIPT` 分片回退）；`delivery:pending` 终态立即 `HDEL event` 并缩至 10min TTL；`uc:*` 热状态默认 7 天 TTL、冷读回源 Mongo。 | [`RedisClusterSafeBatchExecutor`](server/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`RedisNodeDeliveryPendingStore`](server/postman/src/main/java/com/cheeseocean/im/postman/state/RedisNodeDeliveryPendingStore.java) |
| **零正授权缓存** | 会话访问权限按规范 ID（`s:/n:`）与实时群成员事实（多群单次 `findInGroups` 批查）判定，仓储异常严格 fail-closed，退出群立即生效。 | [`ConversationPermissionServiceImpl`](server/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **构建期边界门禁** | `./gradlew check` 强制执行 4 项源码边界校验（History / Queue / BusinessStorage / State），禁止业务模块越过 port 直连持久化或状态驱动。 | [`server/build.gradle`](server/build.gradle) |

### 服务总览

![CheeseIM 服务总览：HTTP 控制面、异步消息主干、定向在线投递与共享基础设施](docs/assets/cheeseim-architecture.svg)

> **读图说明**：实线表示同步传输 / RPC，虚线表示异步队列，灰色节点表示共享存储或外部推送厂商。此图为逻辑服务视图，不代表所有服务必须独立进程部署。

1. **控制面**：客户端经 `api-server` 登录、签发一次性 WS ticket、管理好友/群/会话与增量同步；鉴权归 `authcenter`，业务与访问权限归 `business`，历史与撤回分别路由至 `postbox` 与 `postmaster`。
2. **消息主干**：客户端经 `postoffice → postbox → INGRESS → postmaster → DELIVERY → postman`。`postmaster` 整批消费多会话消息，完成 inbox claim、唯一 seq 分配与水位推进。
3. **定向投递与离线兜底**：`postman` 优先通过 `DirectRedisOnlineRouteReader` 直读 Redis 在线路由（无 Redis 自动回退 Dubbo），按 `gatewayNode` 写入目标网关节点队列；`postoffice` 通过 `CLAIM_BATCH` 按用户分片并发投递，离线或全部节点失败时再触发五厂商离线推送。

### 消息成功意味着什么？

| 回执 / 状态 | 已经确认的语义 | 尚不代表 |
| --- | --- | --- |
| `CHAT_SEND_ACK / BROKER_ACCEPTED` | 发送入口已确认入队并返回稳定 `serverMsgId` | 历史已落库、接收端已在线收到 |
| 设备送达回执 `CHAT_DELIVERY` | 接收端设备显式确认送达高水位（CheeseBox 落盘后发送） | 用户已阅读 |
| 已读回执 `CHAT_READ` | 用户会话已读水位单调推进 | 所有在线端均已渲染该回执 |

<details>
<summary><strong>展开：普通持久化消息端到端时序图</strong></summary>

```mermaid
sequenceDiagram
    participant S as Sender
    participant G as postoffice nodes
    participant B as postbox
    participant Q as QueueAdapter (Kafka / Chronicle)
    participant M as postmaster
    participant P as postman
    participant R as Redis
    participant DB as MongoDB
    participant Recv as Recipient

    Note over S,G: One-time WS ticket authentication completed
    S->>G: CHAT_SEND (Protobuf)
    G->>B: MessageSender.sendMessage
    B->>Q: Publish INGRESS
    par Sender acceptance
        Q-->>B: Publish confirmed
        B-->>G: Stable serverMsgId
        G-->>S: CHAT_SEND_ACK / BROKER_ACCEPTED
    and Asynchronous processing
        Q-->>M: Consume INGRESS (full batch)
        M->>M: Claim inbox & bind monotonic conversation seq
        M->>Q: Publish HISTORY
        M->>Q: Publish DELIVERY
        par Targeted online delivery
            Q-->>P: Consume DELIVERY
            P->>R: Direct read online:user:v2:{uid}
            P->>R: Enqueue delivery:node:{gatewayNode}
            G->>R: CLAIM_BATCH (control priority -> ready)
            G-->>Recv: CHAT_RECV (Protobuf)
        and Block history persistence
            Q-->>M: Consume HISTORY
            M->>DB: Unordered BulkWrite (100-msg blocks + id mappings)
        end
    end
```

`HISTORY` consumer 属于 `postmaster`；发送 ACK、历史落库与在线投递彼此异步推进，时序图不承诺落库先于接收。Kafka 与 Chronicle 共享队列 port，但可靠性语义不同，见 [infra-queue/ARCH.md](server/infra-queue/ARCH.md)。

</details>

---

## 百万级演进设计

围绕百万级并发连接与高吞吐目标，已完成第一、二阶段核心代码重构与确定性单测验收（详细方案、审查记录与分层验收标准见 [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md)）：

| 主题 | 核心改动 | 代码级验收状态 |
| --- | --- | --- |
| **M1M-01 · Redis Cluster 批处理** | `RedisClusterSafeBatchExecutor` 替代跨槽 `executePipelined`，热路径路由/租约/缓存/inbox 批量全面 `EVALSHA` + `NOSCRIPT` 分片回退 | 已落地并单测通过 |
| **M1M-02 · 持久层与登录 N+1** | 修复 `updateReadSeq` E11000 死循环；`ReadSeq` / `DeliverySeq` 写入器多 worker + Mongo BulkWrite；送达控制事件确定性 `eventId` + 7 天 TTL；群扇出批量水位；登录态多群单次 `findInGroups` | 已落地并单测通过 |
| **M1M-03 · C100K+ 网关传输层** | 原生 Epoll/KQueue + 共享 EventLoop；OS 动态 socket 缓冲、`backlog=16384`、WS 默认关闭 zlib 压缩、15s 认证前超时、`@Sharable` 单例复用；锁外远端清理；心跳 EventLoop 快路径；Murmur3 抖动续租 | 已落地并单测通过 |
| **M1M-04 · Kafka 吞吐模型** | 支持按 topic 独立声明分区（`.DLT` 自动继承）、可配关闭 2PC 事务走幂等直发与单条 `AckMode.BATCH`、`IngressEventListener` 启用 `groupByKey=false` 整批消费 | 已落地并单测通过 |
| **M1M-05 · 并发在线投递面** | `KICKOFF` 独立控制优先队列、`CLAIM_BATCH`（64 条/批）+ 自适应退避（1–20ms）+ 独立控制线程与按 `userId` 分片多 worker；`postman` 直读 Redis 路由；`delivery:pending` 终态瘦身与 10min TTL | 已落地并单测通过 |
| **M1M-06 · 热状态治理与指标** | `uc:*` / `conv:maxSeq:*` 可配 7 天 TTL、控制事件空扫指数退避、seq 分配抖动指数退避、补齐网关与投递低基数 Micrometer 指标 | 已落地并单测通过 |

> **演进边界**：以上为 **A 类代码级确定性验收**。真实 3 主 3 从 Redis Cluster、MongoDB 分片集与 10 节点 Linux Epoll 1M 长压 / Chaos 演练（B 类验收）以及二期 `postman → postoffice` 直连推流仍需在多机环境中实测推进。

---

## 快速开始

### 1. 一行脚本跑通真实双端 E2E

前置依赖：**JDK 17 · Go 1.24.2 · Docker & Docker Compose**。在仓库根目录执行：

```bash
./distro/docker/run-cheesebox-e2e.sh
```

脚本自动拉起 MongoDB 单节点副本集与 Redis、注入本地测试密钥、启动 `bootstrap-all` 并执行真实双用户端到端闭环：
**登录 → 签发 WS ticket → TCP 鉴权 → 发消息与 broker ACK → 对端接收 → 送达/已读回执 → 撤回 → 历史最终可见。**

> 退出时默认停止中间件与服务端；设置 `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` 可保留中间件以便继续手工调试。

### 2. 使用 CheeseBox TUI 手工双端聊天

准备已初始化的 MongoDB **副本集**与 Redis（会话创建依赖 Mongo 事务，单机非副本集不可替代）：

**终端 1：启动 all-in-one 服务端**

```bash
export CHEESEIM_AUTH_JWT_SECRET='local-jwt-secret-at-least-32-bytes'
export CHEESEIM_LOGIN_ASSERTION_ENABLED=true
export CHEESEIM_LOGIN_ASSERTION_SECRET='local-integration-secret-at-least-32-bytes'
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'

cd server && ./gradlew :bootstrap-all:bootRun
```

**终端 2：签发一次性 assertion 并启动 CheeseBox**

```bash
export CHEESEIM_LOGIN_ASSERTION_SECRET='local-integration-secret-at-least-32-bytes'
cd apps/CheeseBox
go run ./cmd/dev-assertion -user user-1
go run ./cmd/cheesebox
```

在登录界面填入 `user-1` 与刚生成的 assertion（一次性使用、60 秒有效）；另开终端以 `user-2` 登录并输入 `/chat user-1` 即可实时收发消息。

| 本地服务入口 | 默认地址 | 协议 |
| --- | --- | --- |
| HTTP 控制面 | `http://127.0.0.1:18079` | REST JSON |
| TCP 实时通道 | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket 通道 | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

<details>
<summary><strong>展开：HTTP 登录与签发 WS ticket 示例（curl）</strong></summary>

服务端登录强制校验 `identityAssertion`，仅传 `userId` 会被拒绝：

```bash
curl -sS -X POST http://127.0.0.1:18079/api/auth/login \
  -H 'Content-Type: application/json' \
  -d "{\"userId\":\"user-1\",\"identityAssertion\":\"${IDENTITY_ASSERTION}\",\"platformId\":1,\"deviceId\":\"dev-user-1\",\"clientVersion\":\"dev\"}"

# 使用返回中的 accessToken 换取一次性长连接 ticket
curl -sS -X POST http://127.0.0.1:18079/api/im/ws-ticket \
  -H "Authorization: Bearer ${ACCESS_TOKEN}"
```

更多环境排查与副本集初始化步骤见 [客户端联调手册](docs/client-runbook.md)。

</details>

---

## 能力与验收边界

| 领域 | 当前已实现能力 | 已知边界 / 待继续完善 |
| --- | --- | --- |
| **鉴权与连接** | 可信 assertion + jti 防重放、refresh family 轮换与复用检测、一次性 WS ticket、TCP/WS 统一 Protobuf、心跳快路径、优先队列定向踢线 | 安全缓存单调版本、设备并发撤销与真实集群故障切换持续验收 |
| **消息与群聊** | 单聊 / 普通群异步 keyset 写扩散 / 超级群读扩散、稳定 `serverMsgId`、分段 `seq`、100 条/块历史存储、定向节点投递 | 精确未读冷恢复、存量 mapping 迁移与跨资源恢复持续推进 |
| **同步与控制流** | 会话列表/设置、seq range 补拉、read snapshot、设备送达/已读/撤回/输入中与控制事件 cursor 补拉 | SDK 事件溢出、连接代际与控制快照恢复持续打磨 |
| **社交关系** | 好友申请与审批、好友列表、黑名单校验、群成员与权限聚合查询 | 用户全局接收偏好写入接口待接通 |
| **离线推送** | APNs / FCM / Huawei / Xiaomi / JPush 五厂商真实 SDK 适配（默认关闭）、日配额 Lua 预占 | 各厂商真实凭据、canonical payload 与失败重试租约闭环需实测 |
| **客户端** | Go Client SDK、CheeseBox TUI 文本聊天与双端 E2E 自动化 | 富媒体上传凭证与 TUI 富媒体渲染待补齐 |
| **云原生与运维** | Docker / Helm 基线、Micrometer + Prometheus 指标、`ops-cli` DLT 受控 redrive、k6 / Chaos 脚本 | 部署与压测基线不代表 1M 真实集群容量已实测验收 |

---

## 模块与仓库

```text
CheeseIM/
├── server/          Java 17 · Spring Boot 3 · Dubbo 3 · Gradle（16 个子模块）
├── sdks/go/         通用 Go Client SDK（独立构建，零 Java 依赖）
├── apps/CheeseBox/  基于 Go SDK 的终端聊天客户端与本地 assertion 工具
├── distro/          Docker Compose · Helm Chart · Mongo 迁移 · E2E 脚本
└── docs/            协议契约 · 部署运行 · 联调手册 · 架构评估与验收账本
```

### 7 个可独立部署的业务服务

| 服务 | 职责 | 架构快照 |
| --- | --- | --- |
| `api-server` | HTTP Controller / Facade / 鉴权 Principal 与边缘限流幂等 | [`ARCH.md`](server/api-server/ARCH.md) |
| `authcenter` | assertion 登录、JWT / refresh family、session 状态与 WS ticket | [`ARCH.md`](server/authcenter/ARCH.md) |
| `business` | 用户、好友、黑名单、群、会话、实时访问权限、同步点与控制事件 outbox | [`ARCH.md`](server/business/ARCH.md) |
| `postoffice` | Netty TCP/WS 网关、连接生命周期、在线路由、登录租约与本节点投递 | [`ARCH.md`](server/postoffice/ARCH.md) |
| `postbox` | 消息发送接入、发送 inbox 幂等、`INGRESS` 发布与历史查询 | [`ARCH.md`](server/postbox/ARCH.md) |
| `postmaster` | `INGRESS` 整批编排、唯一 seq 分配、`HISTORY` 落块与普通群 fanout | [`ARCH.md`](server/postmaster/ARCH.md) |
| `postman` | 直读 Redis 路由分发、投递终态聚合、控制事件补偿与五厂商离线推送 | [`ARCH.md`](server/postman/ARCH.md) |

<details>
<summary><strong>展开：其余 9 个共享库、基础设施 adapter 与运行入口</strong></summary>

| 模块 | 角色 |
| --- | --- |
| `common-api` | 跨进程 RPC / 领域模型 / 事件 / 枚举与唯一 Protobuf 契约源 |
| `common-core` | Repository / Queue / Cache / State port、通用状态机与 `ConversationSeqAllocator` |
| `infra-queue` | Kafka / Chronicle Queue 运行时 adapter、分区契约校验与 DLT 处理 |
| `infra-state` | Redis / RocksDB 状态 adapter、`RedisClusterSafeBatchExecutor` 与节点队列 Lua |
| `storage-history` | 消息历史块（`message_block`）与 ID 映射（`message_id_mapping`）Mongo 实现 |
| `storage-business` | 用户、好友、群、会话、同步位点与控制事件 Mongo 实现 |
| `config` | 各模块与 profile（`all-in-one` / `cluster` / `redis-cluster`）YAML 配置 |
| `bootstrap-all` | 单 JVM 本地开发入口（Chronicle + Dubbo injvm；仍需 Mongo / Redis） |
| `ops-cli` | 独立 DLT 查询与受控单条 redrive 运维命令行工具 |

</details>

### 运行模式

| 模式 | 队列与调用 | 适用场景 |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + 单机 Redis/Mongo | 本地快速开发与双端功能联调 |
| `standalone` | 可选 Chronicle/Kafka + Nacos + Dubbo | 按模块拆分调试与服务边界验证 |
| `cluster` | Kafka + Nacos + Dubbo + Redis Cluster/Sentinel + Mongo 副本/分片 | 多副本集群部署、容量压测与故障演练 |

---

## 开发与文档

### 全仓构建与验收命令

```bash
# Java 服务端全量测试 + 4 项架构边界门禁
cd server && ./gradlew check

# Go SDK 测试与构建
cd sdks/go && go test ./... && go build ./...

# CheeseBox TUI 测试与构建
cd apps/CheeseBox && go test ./... && go build ./...
```

### 文档地图

| 主题 | 文档入口 |
| --- | --- |
| 全仓文档总索引与状态 | [docs/INDEX.md](docs/INDEX.md) |
| 架构评估与百万级重设计方案 | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md) |
| 缺陷审查与修复验收账本 | [review-remediation-plan-2026-09-30.md](docs/review-remediation-plan-2026-09-30.md) |
| 协议与 TCP/WS 帧规范 | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/postoffice/docs/TCP_PROTOCOL.md) |
| 客户端联调与 E2E 手册 | [docs/client-runbook.md](docs/client-runbook.md) |
| 部署、运行模式与 Helm Chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| 可观测性、DLT、灾备与压测 | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) |
| AI 编码代理开发规范 | [AGENTS.md](AGENTS.md) |

架构图源文件位于 [docs/assets/cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg)（离线预览见 [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html)）。本项目基于 [MIT License](LICENSE) 开源。

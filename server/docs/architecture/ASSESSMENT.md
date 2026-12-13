# CheeseIM 服务端架构评估与演进路线

> 评估对象：`server/` 全模块（17 个子模块，Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + MongoDB / PostgreSQL / MySQL 8.0+ + Redis + Kafka + Consul）
> 事实基准：2026-12 完成存储同构收敛、百万 DAU 全链路加固、四批代码减法及 `bootstrap-all` + PostgreSQL 17 1w TCP 实测后的当前实现；**不含独立多机 1M 连接生产集群压测证据**。
> 维护原则：与代码冲突时以代码为准；各模块契约见对应 `server/*/*/ARCH.md`，缺陷修复账本见 `docs/review-remediation-plan-2026-09-30.md`，近期优化脉络与基准实测见 [OPTIMIZATION_PATH_AND_BENCHMARKS.md](OPTIMIZATION_PATH_AND_BENCHMARKS.md)、[STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md](STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md)、[MILLION_DAU_TRANSFORMATION_DESIGN.md](MILLION_DAU_TRANSFORMATION_DESIGN.md) 与 [CODE_SIMPLIFICATION_DESIGN.md](CODE_SIMPLIFICATION_DESIGN.md)。

---

## 一、综合判定

CheeseIM 的**分层骨架、邮局六服务边界与可插拔存储平面均已收敛成熟**（`postoffice` / `postbox` / `postmaster` / `postman` / `business` / `api-server` + `infra-*` / `storage-*`），核心链路闭环完备（无状态 HS256 IM Token + S2S 管理面、TCP/WS 统一二进制 Protobuf、分段会话 seq 分配、Mongo 块状 / 关系型 jOOQ 双域存储、普通群异步写扩散 / 超级群读扩散与节流提示、多端全局登录租约、已读/撤回/送达控制流、五厂商离线推送舱壁隔离与 OCI/Helm/HPA 基线）。

**当前稳态特征**：
- **存储平面**：单一全局在线引擎（`cheeseim.storage.type=mongo|postgres|mysql`）+ 按进程域门控（`enabled-domains`）+ 同构物理双库拆库；`storage-mongo` 统一承接 Mongo 业务与分块历史，`storage-jdbc` 基于 `distro/` 单一权威 DDL 驱动 jOOQ 类型安全 DSL 并与 `storage-postgres` / `storage-mysql` 薄方言解耦；非 Mongo 运行时自动排除全部 Mongo 自动配置，Actuator `readiness` 统一探活 `storage`。
- **网关与直推平面**：`LocalConnectionRegistry` 隔离纯内存连接索引、配额与 1024 分片锁，`ConnectionManager` 将全部远端 Redis 操作移出锁外并异步并发驱逐跨节点旧连接；`AuthAdmissionLimiter` 令牌桶限流 + `statusExecutor` 隔离防队头阻塞；`ShardedPeriodicBatchBuffer` 统一承载心跳与租约续期分片批刷；在线投递与踢线收敛为无 Jackson 依赖的纯二进制 Protobuf 直连推流（`GatewayPushServer:5149` + `NettyGatewayPushTransport` 64 条合帧、4 连接池、断链快断 + 超时 AIMD + 单探针 `HALF_OPEN`，`all-in-one` 经 `LocalAwareGatewayPushTransport` 零回环直派）。
- **编排与投递平面**：`IngressEventListener` 收敛为单一 `handleRuns` 批处理管线，配合 `durableSeq` 一致性守卫、`SuperGroupSeqNudgeService` 节流提示、`GroupFanoutEventListener` 不可变页缓存与 1000 条合批投递；`DeliveryEventListener` 与控制事件调度器直注 `OnlineRouteService` 消除重复路由包装，不可达节点快退批量 `OFFLINE_PUSH`，全离线控制事件首轮直接收敛；`postbox` 批编排池与厂商派发池物理隔离并按厂商 `Semaphore` 舱壁限流。
- **公共原语与边界门禁**：全仓 7 处 L1 驱逐缓存统一为 `BoundedLocalCache`，Mongo/JDBC 共享 `ControlEventCursorCodec` 与 `RepositoryLimits`，`ConversationDisplayEnricher` 剥离 HTTP 展示拼装；Gradle 7 项构建门禁（含 `verifyCodeConventions`）持续守护依赖图、包所有权与端口隔离。

**剩余实测与产品边界**：
1. **多机 1M 容量压测**：已完成单机全栈分布式集群 + 4 项 Chaos 演练（`server/perf/M05_CLUSTER_VERIFICATION_REPORT.md`）以及 `bootstrap-all` + PostgreSQL 17 10,000 TCP 连接全链路 `T0/T2/T3` 压测（100% 建连与落库守恒、0 Full GC、Broker ACK P99 100ms，详见 [OPTIMIZATION_PATH_AND_BENCHMARKS.md](OPTIMIZATION_PATH_AND_BENCHMARKS.md)）；独立多机 Linux Epoll 1M 连接长压与跨机房灾备待生产级硬件执行。
2. **二期产品能力**：群管理员撤回（超 2 分钟窗口）、已读隐私开关、群消息 read count、消息编辑与富媒体上传凭证。

---

## 二、当前已落地核心骨架

| 能力 | 当前实现 | 关键位置 |
| --- | --- | --- |
| 分段会话 seq 分配 | Redis Lua 状态机 + 存储层原子递增段预分配（Mongo `findAndModify $inc` / PG & MySQL 原子 upsert）+ cluster Redis 守卫 | `common-core/.../ConversationSeqAllocator`、`infra-state`、`storage-*` |
| 可插拔历史存储与 `durableSeq` | Mongo 100 条/块 `message_block` 或 PG/MySQL jOOQ 行存；`HistoryEventListener` 微批（`batchSize=200`）跨会话 `persistBatch` 先消息后 mapping 写入并单调推进 `conv:durableSeq`；90 天 mapping 保留期清理（Mongo TTL / JDBC 租约调度）；`HistoryQueryService` 有界 gap repair + `durableSeq` 钳制防异步读空洞 | `storage-mongo`、`storage-jdbc`、`postmaster` |
| 群扩散分层与大群治理 | `NORMAL_GROUP`（上限 500，超限事务内自动升 `SUPER_GROUP`）经 `GROUP_FANOUT` 按 `group_member_epoch` keyset 分页 + 不可变页缓存 + 1000 条合批写扩散；`SUPER_GROUP` 读扩散 + `SuperGroupSeqNudgeService` 节流在线提示 | `business`、`postmaster` |
| 统一二进制协议与连接平面 | TCP/WS 共享 `message_protocol.proto` 与 `AbstractGatewayChannelHandler`；`LocalConnectionRegistry` 管纯内存索引/分片锁，`ConnectionManager` 锁外执行远端 I/O；`ShardedPeriodicBatchBuffer` 统一心跳与租约续期；`AuthAdmissionLimiter` + `statusExecutor` 隔离 | `postoffice`、`common-api` |
| 鉴权、限流与安全隔离 | 无状态 HS256 IM Token（双密钥轮换）+ Redis 单 key `TokenRevocationStore`（零认证 RPC）；S2S 管理面 `/api/server/**` 由 `ServerApiAuthInterceptor` 独立隔离；IP + 用户两级 `RedisFixedWindowRateLimiter`（支持 CGNAT 与严格 XFF）；`ConversationPermissionServiceImpl` 实时零正授权缓存 | `common-core`、`api-server`、`postoffice`、`business`、`infra-state` |
| 会话同步、精确未读与事务补偿 | `ConversationVersionCursor` 锚点 + 连续窗口校验；`ConversationSyncServiceImpl` 批量冷未读回算（≤20 会话）与拉取防放大上限（50 会话 / 1000 条 / `retries=0`）；`ReadSeq`/`DeliverySeq`/`UserMaxSeq` 统一 `ShardedAsyncBatchWriter`；`PersistenceTransactionExecutor` 屏蔽底储事务差异；`PostCommitCacheInvalidator` 区域隔离与退避补偿 | `business`、`common-core`、`infra-state`、`storage-*` |
| 在线直推与离线信箱隔离 | `postman` 纯内网运行，直注 `OnlineRouteService` 批查路由，`NettyGatewayPushTransport`（纯 Protobuf，无 Jackson）合帧直推 + 不可达快退；`ControlEventDeliveryScheduler` 16 桶并发 + 离线首轮快速收敛；`postbox` 独立双线程池 + 按厂商 `Semaphore` 舱壁 + Android OEM 路由 + 失效 Token 自动摘除 | `postman`、`postbox`、`common-core/gateway` |
| 队列、ID 与构建期门禁 | Kafka 集群分区 `64/128` + 不可重试异常直达 `.DLT` + `BatchMessageProcessingException` 按索引隔离 + `SmartLifecycle` 排空；`IdGenerator` 混入 Pod 熵；Gradle 7 项边界与代码规范门禁 | `infra-queue`、`common-core`、`server/build.gradle` |

---

## 三、演进阶段状态汇总

| 阶段 | 核心交付 | 状态 | 详细文档 |
| --- | --- | --- | --- |
| **存储同构收敛与 jOOQ 内核** | 单一在线引擎 + `enabled-domains` 门控、`storage-mongo` 合并、`storage-jdbc` DDL 驱动 jOOQ + PG/MySQL 薄方言、32 路分区/HOT/Citus/PgBouncer 脚本 | 已落地并验证 | [STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md](STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md) |
| **百万 DAU 全链路加固** | 12 项 P0 + 7 项 P1 改造及多轮对抗审查修复（双池/舱壁/分片缓冲/批处理/`durableSeq`/超级群提示/Pod 熵/DLT 快路径/HPA） | 已落地并验证 | [MILLION_DAU_TRANSFORMATION_DESIGN.md](MILLION_DAU_TRANSFORMATION_DESIGN.md) |
| **非破坏性代码减法** | 6 共享原语沉淀、双轨消除、`LocalConnectionRegistry` 与 `ConversationDisplayEnricher` 拆分、废弃兼容构造器清理 | 已落地并验证 | [CODE_SIMPLIFICATION_DESIGN.md](CODE_SIMPLIFICATION_DESIGN.md) |
| **1w TCP PostgreSQL 17 实测** | `bootstrap-all` + PG17 `T0/T2/T3` 100% 建连与 180,019 条全表守恒、0 Full GC、Broker ACK P99 100ms | 已实测通过 | [OPTIMIZATION_PATH_AND_BENCHMARKS.md](OPTIMIZATION_PATH_AND_BENCHMARKS.md) |
| **生产多机 1M 长压 & 千万 DAU 扩展** | 独立 Linux Epoll 集群 1M 连接验证；按需启用网关本地群订阅广播、Redis 三域拆分、Citus 扩片与 `DELIVERY_RETRY` 延迟主题 | 预留扩展点 | [OPTIMIZATION_PATH_AND_BENCHMARKS.md](OPTIMIZATION_PATH_AND_BENCHMARKS.md#六从百万-dau-演进至千万-dau-的增量路径) |

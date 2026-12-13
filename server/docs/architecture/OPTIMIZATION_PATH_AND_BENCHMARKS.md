# CheeseIM 服务端近期优化演进路径与 1w TCP 基准实测

> 范围：覆盖存储平面同构收敛与 jOOQ 关系型内核重构、百万 DAU 全链路高并发加固、非破坏性架构减法，以及 `bootstrap-all` + PostgreSQL 17 的 10,000 TCP 长连接实测结果。
> 事实基准：2026-12 当前代码与实测产物，全部变更均通过 `./server/gradlew -p server check`（17 子模块测试 + 7 项 Gradle 架构与规范门禁）。

---

## 一、演进全景与设计目标

近期演进围绕四条硬约束展开，所有优化在不破坏邮局六服务边界、不修改客户端 Wire 协议（`message_protocol.proto`）的前提下分阶段推进：

1. **存储引擎可插拔与同构收敛**：消除 Mongo/关系型异构混部复杂度，支持 MongoDB / PostgreSQL / MySQL 8.0+ 零侵入切换及同构物理拆库。
2. **百万 DAU 热路径去瓶颈**：消除单点锁争用、线程池自死锁、N+1 RPC、跨槽 Redis 阻塞与 Kafka 批消费连坐风险。
3. **非破坏性代码减法**：沉淀全仓单一并发/缓存/游标微原语、消除双轨实现、拆解超千行单体类，同时保留全部高并发护城河。
4. **面向千万 DAU 的低侵入扩展锚点**：确保未来从百万 DAU 升级至千万 DAU 仅需局部增量替换，不重写服务边界或核心状态机。

```mermaid
flowchart LR
    S1["阶段一：存储收敛与 jOOQ 内核\n(storage-mongo + storage-jdbc/pg/mysql)"] --> S2["阶段二：百万 DAU 全链路加固\n(12 P0 + 7 P1 + 多轮对抗审查修复)"]
    S2 --> S3["阶段三：非破坏性架构减法\n(6 共享原语 + 消双轨 + 拆单体)"]
    S3 --> S4["阶段四：1w TCP + PG17 实测验证\n(T0/T2/T3 全通过 + 100% 落库守恒)"]
    S4 --> S5["千万 DAU 增量扩展\n(网关群广播 / Redis 三域 / Citus 扩片)"]
```

详细方案拆解分别见：
- 存储架构与加固：[STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md](STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md)
- 百万 DAU 瓶颈账本：[MILLION_DAU_TRANSFORMATION_DESIGN.md](MILLION_DAU_TRANSFORMATION_DESIGN.md)
- 代码精简与减法设计：[CODE_SIMPLIFICATION_DESIGN.md](CODE_SIMPLIFICATION_DESIGN.md)

---

## 二、阶段一：存储平面收敛与 jOOQ 双风格关系型内核

### 2.1 在线引擎同构收敛与进程域门控

- **单一全局在线引擎**：通过 `cheeseim.storage.type`（`mongo` / `postgres` / `mysql`，默认 `mongo`）决定运行态存储引擎，禁止同套环境混用 Mongo 业务库 + PG 历史库等异构组合；同时通过 `cheeseim.storage.enabled-domains`（`business` / `history`）与独立历史数据源 URL（`cheeseim.storage.postgres.history-url` / `mysql.history-url`）支持**同构物理双库拆库**。
- **模块合并与零 Mongo 运行时**：
  - 将原 `storage-business` 与 `storage-history` 合并为统一适配器 `storage-mongo`；
  - `StorageMongoAutoConfigurationFilter` 在非 Mongo 引擎下启动期自动排除 Spring Boot Mongo 全部自动配置，进程无需启动 MongoDB 或提供 `MONGODB_URI`；
  - `StorageHealthProbe` + `StorageHealthAutoConfiguration` 将生效引擎聚合为统一 Actuator `readiness` 的 `storage` 探针。

### 2.2 `storage-jdbc` DDL 驱动 jOOQ 与方言分离

- **单一权威 DDL**：PostgreSQL（`distro/postgres/schema-{business,history}.sql`）与 MySQL 8.0+（`distro/mysql/schema-{business,history}.sql`）DDL 统一归口 `distro/`；`storage-jdbc` 构建期基于权威 DDL 通过 jOOQ 生成强类型表/列模型，隔离 `org.jooq.*` 于 `storage-jdbc` 内部，业务层零泄漏。
- **双风格混合访问**：高频批量写入与水位推进表（`im_message_history`、`im_message_id_mapping`、`im_user_conversation_sync_point`、`im_device_conversation_delivery`、`im_control_event` 等）采用 jOOQ 类型安全批处理 DSL；低频业务配置表采用 Record CRUD，兼顾性能与可维护性。
- **薄方言模块**：`storage-postgres` 与 `storage-mysql` 仅承载 `SqlDialect` 实现（`GREATEST` 原子单调 upsert、死锁重试码映射、连接参数注入）与各自 JDBC 驱动，共享 `storage-jdbc` 全量仓储实现与契约 TCK。

### 2.3 关系型生产并发与分区加固

| 加固项 | 实现位置 | 解决的问题 |
| --- | --- | --- |
| 批量写入重写与死锁重试 | `application-cluster.yml`、`PostgresSqlDialect`、`JdbcSqlSupport` | 集群开启 PG `reWriteBatchedInserts=true` / MySQL `rewriteBatchedStatements=true`，批量写吞吐提升数倍；统一按主键序加锁并在死锁/序列化冲突时有界重试 |
| 批量冲突预检 | `JdbcMessageHistoryRepository` | `persistBatch` 对 mapping 冲突改为单次批量查询校验，消除逐条回查放大 |
| HOT 更新与 32 路分区 DDL | `distro/postgres/schema-business.sql`、`schema-history-partitioned.sql`、`distro/mysql/schema-history-partitioned.sql` | 同步位点与序列热点表配置 `fillfactor=70` 与激进 `autovacuum` 减少索引膨胀；提供 32 路 HASH/KEY 声明式分区与 PgBouncer Transaction Pooling、Citus 分片脚本 |
| 保留期清理多副本协调 | `JdbcRetentionCleanupScheduler`、`DistributedLeaseLock` | 清理 `im_conversation_version_log`、`im_control_event`、`im_message_id_mapping`（90 天）前先竞争 Redis 分布式租约锁，避免多副本并发删表锁冲突 |

---

## 三、阶段二：百万 DAU 全链路高并发加固

按消息主干、连接网关、离线推送、业务同步与基础设施 5 条主线逐项消除百万并发下的阻断性瓶颈与多轮对抗审查暴露的隐蔽缺陷：

### 3.1 接入网关与连接平面（`postoffice`）

- **锁与远端 I/O 解耦**：`ConnectionManager` 将登录租约抢占、在线路由注册/注销、跨节点踢线全部移出 `connectionLock -> userLock`（各 1024 分片），EventLoop 断连优先非阻塞 `tryLock` 释放本地槽位并投递有界清理池（队列满时降级由远端 TTL 收敛，绝不阻塞 Netty I/O 线程）。
- **重连风暴防护与线程隔离**：
  - `AuthAdmissionLimiter` 在 `ImTokenAuthenticator` 之前执行单节点令牌桶准入（cluster 默认 5000/s），超载直接返回 429 并断链；
  - `BusinessMessageExecutor` 将强序命令（`AUTH`/`CHAT_SEND`/`CHAT_REVOKE`）留在连接分片单线程队列，送达/已读/输入态拆入独立并发池 `statusExecutor` 防止队头阻塞；
  - 跨节点多连接驱逐改为清理池异步并发派发，避免单死节点拖垮重连主线程。
- **心跳与租约续期分片批刷**：`RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 改为分片缓冲 + Murmur3 抖动分散续期 + 500 条分片提交，消除万级连接同秒集中刷 Redis 尖峰。
- **投递去重 L1 短路与 `NOSCRIPT` 修复**：`RedisDeliveryDedupStore` 新增终态本地 L1 短路缓存（减少重复投递二次访问 Redis），并修复 Redis Cluster/Standalone 下 `EVALSHA` `NOSCRIPT` 回退 `EVAL` 时的连接复用问题。
- **直推建连无锁合并**：`NettyGatewayPushTransport` 使用 CAS 无锁合并并发建连与 4 连接多路复用池，消除冷启动建连风暴。

### 3.2 消息编排与群扩散（`postmaster`）

- **整批 `INGRESS` 流水线与健康前缀保全**：`IngressEventListener` 声明 `groupByKey=false` 整批消费（`batchSize=500`），一次性预取已落盘 mapping、批量申请 `seq`、先发 `HISTORY` 再推进状态与 `DELIVERY`/`GROUP_FANOUT`；批内部分异常精确携带失败索引，不连坐已处理的健康前缀消息。
- **异步落盘 `durableSeq` 一致性守卫**：`BlockHistoryPersistenceService` 落盘后单调推进 `conv:durableSeq:{conversationId}`；`HistoryQueryService` 拉取区间超过 `durableSeq` 时自动钳制返回 `completed=false`，防止客户端因历史异步落盘延迟而永久跳过消息。
- **普通群与超级群分层治理**：
  - `GroupMembershipCommandServiceImpl` 强制普通群写扩散成员上限（默认 `500`），建群或加人超限时在同事务内自动升格为读扩散 `SUPER_GROUP`；
  - `GroupFanoutEventListener` 升级批消费，对 `group_member_epoch` 不可变成员页增加进程内短 TTL 缓存，跨消息按 1000 条合批投递 `DELIVERY`；
  - 新增 `SuperGroupSeqNudgeService` 为超级群提供按群节流的轻量级在线 `seq` 提示，兼顾读扩散成本与实时触达体验。
- **群撤回全链路批处理**：`MessageMutationServiceImpl` 将大群撤回的 `conversation_control_event` 写入、热未读失效（`invalidateUnreadBatch`）与在线通知派发（`dispatchBatch`）全面批量化，>16 人大群自动转异步派发。

### 3.3 在线投递与离线信箱隔离（`postman` / `postbox`）

- **直连合帧与死节点快退**：`DeliveryEventListener` 整批查在线路由，按 `gatewayNode` 合并为最多 64 条的 `DELIVERY_BATCH_REQ` 二进制 Protobuf 帧并发直推；熔断器区分断链快断与超时 AIMD 限流 + CAS 单探针 `HALF_OPEN`；目标网关明确不可达时快速回退批量发布 `OFFLINE_PUSH`，避免无意义重投主 `DELIVERY` 队列。
- **控制事件补偿优化**：`ControlEventDeliveryScheduler` 按 16 桶并发 claim，整桶批量预检在线路由，目标全离线时首轮直接收敛 `DELIVERED`（离线端依赖 `/control-events` 游标补齐），并以原子 Lua 释放分片轮询锁。
- **`postbox` 死锁根除与厂商隔离**：
  - 物理拆分批编排池（`offlinePushBatchExecutor`）与厂商派发池（`offlinePushExecutor`），彻底消除批次 ≥8 时嵌套 `.get()` 自死锁；
  - 新增按厂商独立 `Semaphore` 并发舱壁，防止单个慢厂商拖垮全局离线推送；
  - `DeviceTokenServiceImpl` 记录 Android OEM `vendor` 标签精准路由华为/小米通道，厂商返回无效/卸载 Token 时自动摘除。

### 3.4 业务同步与边缘安全（`business` / `api-server`）

- **权限与关系 L1 缓存**：`GroupPermissionMetadataCache` 落地 L1（3s + ±20% 抖动）+ single-flight 合并回源 + 30s Redis L2；`FriendRelationServiceImpl` 与 `LocalMessageSendService` 单聊/群聊放行链路加入短 TTL 本地缓存，显著削减热点 DB/Redis 读放大。
- **已读/送达与同步批处理**：
  - `ReadStateServiceImpl` 在线已读通知成功后经 `ControlEventDeliveredBatchWriter` 异步合批标记 `DELIVERED`，`DeliveryStateServiceImpl` 经 `DeliveryNotificationBatchDispatcher` 合批派发；
  - `ConversationSyncServiceImpl.getConversationReadSnapshots` 将冷未读回源合并为单次 `countUnreadMessagesBatch` RPC（单次上限 20 会话）；`pullMessagesBySeqRanges` 强制 50 会话 / 1000 条上限与 `retries=0`；
  - `ConversationSettingsMutationService.createGroupChatConversations` 改调 `createIfAbsentBatch` 单次批量幂等建会话。
- **边缘鉴权与两级限流**：`api-server` 保持 IP 与用户两级固定窗口限流（`RedisFixedWindowRateLimiter`，对携带 `Bearer` 请求放宽 CGNAT 出口限流，严格解析可信 `X-Forwarded-For`），与 `/api/server/**` S2S 管理面彻底隔离。

### 3.5 队列、ID 与云原生基线（`infra-queue` / `common-core` / `distro`）

- **分布式 ID 防碰撞**：`IdGenerator` 注入按 Pod/主机名/进程混熵的节点 ID，杜绝容器集群多副本 Snowflake 碰撞。
- **Kafka 批消费故障隔离与快路径 DLT**：集群默认分区扩容至 `ingress/history/group-fanout/offlinepush=64`、`delivery=128`；批消费遇反序列化或 `BatchMessageProcessingException(index)` 精准转储单条记录至 `.DLT`，不可重试异常直接跳过退避循环快速入 DLT。
- **优雅停机与自动扩缩**：队列消费者实现 `SmartLifecycle` 有序摘流排空；`distro/helm/cheeseim/` 补齐各微服务 HPA 模板。

---

## 四、阶段三：非破坏性架构减法与代码收敛

在全部百万 DAU 优化稳定后，针对演进过程沉淀出的重复微原语、双轨逻辑、超千行单体类与历史兼容包袱执行 4 批减法（详见 [CODE_SIMPLIFICATION_DESIGN.md](CODE_SIMPLIFICATION_DESIGN.md)）：

| 维度 | 收敛前问题 | 收敛后设计 |
| --- | --- | --- |
| **本地有界缓存** | 7 处各自手写 `ConcurrentHashMap` + TTL + 局部驱逐 | 统一沉淀 [BoundedLocalCache.java](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/cache/BoundedLocalCache.java) |
| **分片周期批刷 & 并发基础件** | `RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 重复实现 2 套分片状态机；多处匿名 `ThreadFactory` 与重复 `mixHash` | 沉淀 [ShardedPeriodicBatchBuffer.java](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/concurrent/ShardedPeriodicBatchBuffer.java)、[DaemonThreadFactory.java](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/concurrent/DaemonThreadFactory.java)、[HashMix.java](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/concurrent/HashMix.java) |
| **双域存储游标与上限常量** | `storage-mongo` 与 `storage-jdbc` 各自复制游标编解码与上限值；`RedisClusterSafeBatchExecutor` 5 个批方法重复分流 | 沉淀 [ControlEventCursorCodec.java](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/business/repository/ControlEventCursorCodec.java)、[RepositoryLimits.java](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/business/repository/RepositoryLimits.java)；`RedisClusterSafeBatchExecutor` 统一 `executeByMode` |
| **消除双轨实现** | `IngressEventListener` 并存单条与批处理双管线；`postman` 通过 `DirectRedisOnlineRouteReader` 重复包装 `OnlineRouteService` | `IngressEventListener` 收敛单一 `handleRuns`（1,268 → 1,010 行）；删除 `DirectRedisOnlineRouteReader`（-148 行）与空接口 `HistoryColdArchiveStore`（-31 行） |
| **单体职责拆分** | `ConnectionManager`（1,179 行）混杂内存索引与远端租约/路由编排；`ConversationFacade`（641 行）混杂 RPC 编排与展示字段拼装；`OfflinePushServiceImpl` 含 170 行深层嵌套闭包与死代码 | 拆出 [LocalConnectionRegistry.java](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/connection/LocalConnectionRegistry.java)（`ConnectionManager` 降至 944 行）与 [ConversationDisplayEnricher.java](../../services/api-server/src/main/java/com/cheeseocean/im/apiserver/facade/ConversationDisplayEnricher.java)（`ConversationFacade` 降至 393 行）；展平 `OfflinePushServiceImpl` 并清除死代码 |
| **废弃兼容签名清理** | 网关直连推流全链路已切换二进制 Protobuf，仍残留 `ObjectMapper ignoredObjectMapper` 兼容构造器与装配参数 | 全链路清除 `NettyGatewayPushTransport` / `GatewayPushServerHandler` / `GatewayPushServer` 及两个配置类的 `ObjectMapper` 依赖 |

---

## 五、实测验证：`bootstrap-all` + PostgreSQL 17 1w TCP 压测（2026-12-13）

### 5.1 测试配置

- **运行环境**：macOS ARM64（8 核 Apple Silicon）、JDK 25.0.3（`-Xms2g -Xmx3g -XX:MaxDirectMemorySize=1g -XX:+UseG1GC -XX:MaxGCPauseMillis=50`）、Netty KQueue、Chronicle Queue 8 分片。
- **中间件**：PostgreSQL 17.12（单机，全新导入最新 `schema-business.sql` + `schema-history.sql`，Hikari 连接池 `max=32, minIdle=8`）、Redis 8.6.1（单机内存模式）。
- **压测工具**：`server/perf/tcp-loadgen` + `server/perf/tcp-1w/04-run-suite.sh`（客户端发 `CHAT_SEND` + 收 `CHAT_SEND_ACK` + 对端收 `CHAT_RECV` + 发 `CHAT_DELIVERY`，每轮自动核对 PostgreSQL `im_message_id_mapping` 行数守恒）。

### 5.2 全用例汇总

| 用例 | 连接 / 鉴权 | 发送 / 实收 / 重复 / 错误 | Auth P50 / P99 | Broker ACK P50 / P95 / P99 | E2E P50 / P95 / P99 | PG 守恒 | 结论 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **T0 冒烟**（20 连 × 10/s × 20s） | 20 / 20 (100%) | 199 / 199 / 0 / 0 | 7.7 / 126ms | 3.5 / 12 / 172ms | 18 / 35 / 300ms | 199 / 199 `PASS` | **PASS** |
| **T2 1w 稳态**（10,000 连 × 500/s × 60s，冷库首轮） | 10,000 / 10,000 (100%) | 29,975 / 29,975 / 0 / 0 | 1.1 / 9.6ms | 6.5 / 126 / **265ms** | 29 / 6,700 / 8,750ms | 29,975 / 29,975 `PASS` | **PASS** |
| **T3 1w 阶梯**（10,000 连，500→2000/s 各 30s） | 10,000 / 10,000 (100%) | 149,845 / 149,845 / 0 / 0 | 1.1 / 7.0ms | 7.2 / 40 / **100ms** | 1,295 / 12,600 / 14,100ms | 149,845 / 149,845 `PASS` | **PASS** |

### 5.3 T3 四阶段阶梯曲线（10,000 活跃连接，温态）

| 阶段 | 目标速率 | 30s 发送 / 阶段实收 | 累计 Broker ACK P50 / P95 / P99 | 累计 E2E P50 / P95 / P99 | 观测 |
| --- | ---: | --- | --- | --- | --- |
| Stage 1 | 500 msg/s | 14,990 / 14,980 | 4.1 / 19 / **36ms** | **21 / 78 / 127ms** | 完全无堆积，延迟贴底 |
| Stage 2 | 1,000 msg/s | 29,940 / 29,939 | 4.2 / 25 / 195ms | **23 / 580 / 1,155ms** | 短暂抖动后回落 1000/s 稳态 |
| Stage 3 | 1,500 msg/s | 44,955 / 42,421 | 6.6 / 34 / 104ms | 62 / 1,995 / 3,000ms | 抵达单机单 JVM + 本地 PG E2E 拐点（~1,200–1,400/s） |
| Stage 4 | 2,000 msg/s | 59,960 / 36,520 | 7.2 / 40 / **100ms** | 855 / 11,200 / 13,500ms | 入口 ACK 保持 2000/s 零退化；20s drain 窗口 100% 追平全部 149,845 条 |

### 5.4 与历史 PostgreSQL 基线对比

| 对比维度 | 历史基线（改造前） | 本次实测（2026-12-13） | 变化 |
| --- | --- | --- | --- |
| **T2（1w × 500/s）Broker ACK P95 / P99** | `1,320ms / 1,565ms`（`all-in-one-T2-20261212-222221`） | **`126ms / 265ms`**（`all-in-one-T2-20261213-203646`） | **P95 -90.5%，P99 -83.1%** |
| **T3（1w × 500..2000/s）建连成功率** | `90.07%`（`all-in-one-T3-20261213-135953`） | **`100.0%`**（`all-in-one-T3-20261213-203930`） | 排空 `TIME_WAIT` + 25s 斜坡，0 失败 |
| **T3（1w × 500..2000/s）Broker ACK P99** | `225ms` | **`100ms`** | **-55.6%** |
| **T3 端到端全量送达与 PG 守恒** | `149,970 / 149,970` | **`149,845 / 149,845`**（`passed=true`） | 0 重复、0 协议错、0 服务端错、0 断连 |

### 5.5 全表数据守恒、GC 与资源开销

- **全表精确守恒**（三轮合计 `199 + 29,975 + 149,845 = 180,019` 条消息）：
  - `im_message_history = 180,019`、`im_message_id_mapping = 180,019`、`im_conversation_sequence = 5,000`、`im_user_conversation = 10,000`、`im_device_conversation_delivery = 10,000`。
- **JVM GC 与日志稳定性**：全过程（含 10,000 活跃连接与 180,019 条消息）**0 次 Full GC**，仅 107 次 G1 Young 停顿，累计 `1.586s`，最大单次停顿 **`35ms`**；`bootstrap-all.log` 运行期 **0 WARN / 0 ERROR**。
- **T3 峰值进程资源**（8 核本机）：
  - `bootstrap-all`（Java 25）：Peak RSS **`1,618 MB`**，Peak CPU `318%`；
  - `PostgreSQL 17`：Peak RSS **`120 MB`**，Peak CPU `83.9%`；
  - `Redis 8.6`：Peak RSS **`173 MB`**，Peak CPU `54.4%`；
  - `tcp-loadgen`：Peak RSS **`145 MB`**，Peak CPU `40.3%`。

---

## 六、从百万 DAU 演进至千万 DAU 的增量路径

上述结构收敛与职责拆分已为千万级（~300 万在线并发、23,000+ msg/s 发送峰值）预留清晰的低侵入扩展点：

1. **万人大群广播化**：在 [LocalConnectionRegistry.java](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/connection/LocalConnectionRegistry.java) 增加 `groupId -> Set<connectionId>` 本地订阅索引，`SuperGroupSeqNudgeService` 切换为向在线网关节点广播单帧 `GROUP_NUDGE`（复杂度由 `O(成员数)` 降至 `O(网关数)`）。
2. **Redis 三域物理隔离与内存压缩**：保持 `infra-state` 端口契约不变，在配置层拆为 Route/Lease、Seq/Inbox、ConversationState 三套独立 Redis Cluster；将单用户单会话 3 个独立 `uc:*` key 合并为单 Hash 降低 ~60% 键元数据开销。
3. **存储读写分离与冷历史沉降**：在 `StorageJdbcDataSourceFactory` 引入只读副本 `RoutingDataSource` 承接重连全量同步与历史回溯；Citus 横向扩分片节点；增加离线归档任务将 >180 天冷历史分区沉降对象存储（Parquet/S3）。
4. **投递延迟主题隔离**：Kafka 扩至 256/512 分区，并在 `KafkaQueueAdapter` 增加独立 `DELIVERY_RETRY` 延迟主题替代重投主 `DELIVERY` 尾部，保障异常恢复期主链路有序与低尾延迟。

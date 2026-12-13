# CheeseIM Server 架构精简与减法设计方案

> 范围：`server/` 全部 17 个子模块（当前手写 Java 源码 542 文件 / 60,692 行）。
> 目标：在不削弱现有百万 DAU 并发承载力、存储引擎插拔、单机/集群双模及业务/历史双域隔离的前提下，收敛重复实现、拆解超大单体类、清理历史兼容壳，使核心代码更清晰并具备平滑演进至千万 DAU 的低改造成本。

---

## 一、架构护城河与不可删减红线

以下 6 项结构是百万 DAU 稳态运行与未来千万 DAU 水平扩展的根基，减法改造中严格保留：

| 护城河 | 核心模块 / 机制 | 保留理由（含千万 DAU 演进价值） |
| --- | --- | --- |
| **六服务独立部署 + 单机双模** | `api-server` / `business` / `postoffice` / `postmaster` / `postman` / `postbox` + `bootstrap-all`（Chronicle + injvm） | 接入态、定序存储、内网直推、外网慢 IO 推送的弹性比例完全不同（百万级约 8:8:12:6）；`QueueAdapter` 双后端保证本地单 JVM 联调与生产 Kafka 集群共享同一业务代码 |
| **单在线引擎插拔 + 双域物理可拆库** | `storage-mongo` / `storage-jdbc` + 极薄方言模块 `storage-postgres`（245 行）/ `storage-mysql`（254 行）+ `StorageDomain` | 方言壳足够薄，换取零 Mongo 依赖启动与业务/历史同构物理拆库能力；未来接入读写分离或 Citus/分库只需扩展 `StorageJdbcDataSourceFactory` |
| **高并发隔离与有界背压原语** | `NettyGatewayPushTransport`（多路复用直推）、`ShardedAsyncBatchWriter`、`RedisClusterSafeBatchExecutor`、`ConversationSeqAllocator`、`NonRetryableQueueFailure`、网关四池隔离 | 消除 EventLoop 阻塞、Redis Cluster `CROSSSLOT`、单点锁竞争与毒消息阻塞；全部属于高频热路径的最小完备抽象 |
| **写扩散 / 读扩散边界** | `NORMAL_GROUP`（`GROUP_FANOUT` 异步写扩散）+ `SUPER_GROUP`（读扩散 + 节流 `SEQ_NUDGE`） | 防止千人/万人大群拖垮 ingress 与投递链路，为千万级网关侧大群订阅广播预留清晰切入点 |
| **控制事件 Outbox + 分桶补偿** | `ConversationControlEventRepository` + `ControlEventDeliveryScheduler`（16 桶）+ `ReadStateAsyncEventWriter` / `DeliveryNotificationBatchDispatcher` | 保障多端已读/撤回/送达最终一致且不阻塞在线主链路 |
| **7 项 Gradle 架构边界门禁** | 模块依赖图、队列、状态、历史、业务存储、包归属、编码规范验证任务 | 静态约束分层与零跨界依赖，防止后续演进重新腐化 |

---

## 二、当前代码体量分布与结构性冗余画像

### 2.1 模块体量快照（手写 `src/main/**/*.java`）

| 模块 | 文件数 | 代码行数 | 主要高体量类（≥300 行） |
| --- | ---: | ---: | --- |
| `common-api` | 119 | 5,876 | `ProtoEnvelopeMapper`(332) |
| `common-core` | 107 | 8,148 | `NettyGatewayPushTransport`(807), `MessageSendPipeline`(506), `ShardedAsyncBatchWriter`(499), `PostCommitCacheInvalidator`(411) |
| `infra-queue` | 9 | 2,085 | `ChronicleQueueAdapter`(541), `KafkaDltOperations`(408), `KafkaQueueAdapter`(376) |
| `infra-state` | 23 | 3,786 | `RedisClusterSafeBatchExecutor`(618), `RedisConversationStateStore`(606), `RedisOnlineRouteService`(475) |
| `storage-jdbc` | 33 | 7,265 | `JdbcMessageHistoryRepository`(863), `JdbcConversationControlEventRepository`(715), `JdbcUserConversationRepository`(436), `JdbcGroupMemberRepository`(342), `JdbcGroupRepository`(313) |
| `storage-postgres` / `storage-mysql` | 8 | 499 | 极薄方言装配，无冗余 |
| `storage-mongo` | 46 | 5,743 | `MongoMessageHistoryRepository`(762), `ConversationControlEventRepositoryImpl`(498), `UserConversationRepositoryImpl`(386) |
| `api-server` | 62 | 3,822 | `ConversationFacade`(641), `ServerAdminController`(404) |
| `business` | 29 | 5,446 | `ConversationSyncServiceImpl`(490), `FriendRelationServiceImpl`(457), `ConversationViewCache`(343), `UserServiceImpl`(323), `ConversationVersionSyncCoordinator`(310), `ReadStateServiceImpl`(307) |
| `postoffice` | 49 | 7,541 | `ConnectionManager`(1,179), `LocalMessageSendService`(445), `RedisDeliveryDedupStore`(357), `GatewayPushServerHandler`(307) |
| `postmaster` | 23 | 3,934 | `IngressEventListener`(1,268), `HistoryQueryService`(442), `MessageMutationServiceImpl`(411), `GroupFanoutEventListener`(361) |
| `postman` | 7 | 1,623 | `DeliveryEventListener`(702), `ControlEventDeliveryScheduler`(393) |
| `postbox` | 24 | 4,520 | `OfflinePushServiceImpl`(762), `RedisPushStateStore`(552), `DeviceTokenServiceImpl`(347) |
| `config` / `bootstrap-all` / `ops-cli` | 4 | 406 | 无冗余 |
| **合计** | **542** | **60,692** | **34 个 ≥300 行类，其中 2 个超千行** |

### 2.2 四类真实冗余来源

1. **演进遗留的双轨并行实现**：新批处理/统一组件落地后，旧单条/独立读路径未移除，导致同一业务语义维护两套代码并发生配置漂移（如 `IngressEventListener` 双管线、`DirectRedisOnlineRouteReader` 重复实现路由解析）。
2. **高频并发微原语散落复制**：进程内有界 TTL 缓存 + `AtomicBoolean` 单飞驱逐在 6 个文件里复制了 7 遍；Murmur3 `mixHash` 复制 3 遍；4 分片并行心跳缓冲复制 2 遍；控制事件游标分片编码在 Mongo/JDBC 各写一遍。
3. **测试与历史签名驱动的构造器爆炸**：超过 25 个核心类存在 3~7 个重载构造器（`IngressEventListener` 6 个、`ReadStateServiceImpl` 6 个、`DeliveryStateServiceImpl` 5 个、`LocalMessageSendService` 4 个），以及 `ObjectMapper ignoredObjectMapper` 等已失效的历史兼容签名。
4. **超大单体类职责混杂与零引用预留壳**：`ConnectionManager`（1,179 行）同时承载内存索引、认证生命周期、路由/租约、去重透传代理与写帧；`postbox` 存在生产零调用的多用户批推方法与双套结果对象；`HistoryColdArchiveStore` 全仓零实现零引用。

---

## 三、精准减法方案（4 类 11 项）

### 第一类：消除双轨并行实现（净减 ~1,100 行，消除逻辑与配置漂移）

#### S-1：收敛 `IngressEventListener` 双管线为单一批管线
- **现状与证据**：`server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java`（1,268 行）内部并存两套完整 5 段式主流程：
  - `handleMessage`（#L657-L748）+ `bindStableSeqs`（#L861-L920）+ `updateDirectUserState`（#L812-L850）+ `publishHistoryEvents`（#L1125-L1143）+ `publishGroupFanoutJob`（#L749-L793）；
  - `handleRunsCrossConversation`（#L339-L468）+ `bindStableSeqsAcrossRuns`（#L469-L550）+ `collectDirectUserState`（#L561-L601）+ `addHistoryEvent`（#L1144-L1159）+ `collectGroupFanoutJobs`（#L603-L632）。
  - 两者语义完全等价，仅由 `crossConversationBatchEnabled`（默认 `true`）与 `runs.size() > 1` 切换；每次修改（如 `SUPER_GROUP` 通知、durableSeq、前缀提交）必须同步改两处。
- **减法设计**：
  - 删除 `handleMessage` 及其 4 组单 run 镜像方法，统一由 `handleRuns(runs, ...)` 处理（`runs.size() == 1` 与 `runs.size() > 1` 走同一管线，底层 `allocateBatch` / `publishBatch` / `completeBatch` 对单元素自动退化为单次调用，零性能损耗）。
  - 保留 `IngressEventListener` 全部 5 阶段不变量（先 `HISTORY` ACK → 再热水位 → 再 `DELIVERY`/`GROUP_FANOUT` → 最后 `completeBatch`）与前缀隔离语义。
- **收益**：`IngressEventListener` 从 1,268 行降至 ~720 行（净减 ~550 行），彻底消灭双轨维护与改漏风险。

#### S-2：移除 `postman` 重复的 `DirectRedisOnlineRouteReader`，统一复用 `OnlineRouteService`
- **现状与证据**：`server/services/postman/src/main/java/com/cheeseocean/im/postman/route/DirectRedisOnlineRouteReader.java`（148 行）存在 4 个构造器：
  - 其 `findByUsers`（#L94-L100）已直接委托 `OnlineRouteService.findByUsers`；
  - 其 `findByUser`（#L110-L147）完整复制了 `RedisOnlineRouteService.parseUserRoutes` 逻辑，且硬编码 `DEFAULT_ROUTE_TTL_SECONDS = 1800L`（与 `RedisOnlineRouteService` 已收敛的 `180s` 脱节，形成配置漂移隐患）。
- **减法设计**：
  - `DeliveryEventListener`、`ControlNotificationDispatcherImpl`、`ControlEventDeliveryScheduler` 直接注入 `ObjectProvider<OnlineRouteService>`（由 `infra-state` 自动装配，只读调用 `findByUser` / `findByUsers`）；未装配 Redis 时维持原有 Dubbo `OnlineRouteQueryService` 回退。
  - 删除 `DirectRedisOnlineRouteReader` 及相关冗余构造器。
- **收益**：净减 ~200 行代码与 1 个组件，全仓在线路由读取、TTL 判定与指标口径收归唯一真相源 `RedisOnlineRouteService`。

#### S-3：清理废弃构造器重载与过期历史兼容壳
- **现状与证据**：
  - `NettyGatewayPushTransport.java:114-119` 与 `GatewayPushServerHandler.java:71-79` 保留仅忽略参数的 `ObjectMapper ignoredObjectMapper` 构造器；
  - 多个核心服务因历次加字段不断追加兼容构造器：`IngressEventListener`（6 个）、`ReadStateServiceImpl`（6 个）、`DeliveryStateServiceImpl`（5 个）、`LocalMessageSendService`（4 个）、`DeliveryEventListener`（3 个）、`OfflinePushEventListener`（3 个）；
  - `QueueListenerBeanPostProcessor.java:136` 保留重复的 `destroy()` 壳；`RedisPushStateStore.java:510` 保留早期 v1 attempt 字符串格式兼容。
- **减法设计**：
  - 移除 `ignoredObjectMapper` 废弃构造器；
  - 每个业务服务收敛至 **1 个 `@Autowired` 主构造器 + 至多 1 个包级全参测试构造器**（历史多组合单测改用包内静态测试工厂方法，不污染生产类签名）；
  - `RedisPushStateStore` v1 兼容分支标明在生产存量 TTL（24h）过窗后直接删除，不长期留存。
- **收益**：净减 ~320 行样板构造代码，显著降低依赖装配阅读成本。

---

### 第二类：沉淀高并发微原语，消除跨模块复制（净减 ~650 行，提升正确性）

#### S-4：在 `common-core` 沉淀 `BoundedLocalCache<K, V>` 替换 7 处手写 L1 驱逐
- **现状与证据**：以下 7 处分别手写了 `ConcurrentHashMap` + `AtomicBoolean evicting` + 过期扫描 + `Iterator` 按比例驱逐的重复模板（累计 ~360 行）：
  1. `LocalMessageSendService.ShortTtlSingleChatPermissionProxy`（#L202-L280）
  2. `LocalMessageSendService.ShortTtlGroupChatPermissionProxy`（#L283-L415）
  3. `GroupPermissionMetadataCache`（#L40-L120）
  4. `FriendRelationServiceImpl`（黑名单本地缓存 #L295-L330）
  5. `GroupFanoutEventListener`（成员页快照缓存 #L315-L355）
  6. `SuperGroupSeqNudgeService`（节流时间戳表 #L198-L218）
  7. `RedisDeliveryDedupStore`（L1 终态短路缓存 #L185-L215）
- **减法设计**：
  - 在 `com.cheeseocean.im.common.core.cache` 新增零外部依赖的轻量工具 `BoundedLocalCache<K, V>`（固定上限、按项或全局 TTL、`AtomicBoolean` 单飞驱逐、支持 `getIfPresent` / `put` / `invalidate` / `compute`）。
  - 7 处业务类直接持有 `BoundedLocalCache` 实例，不再各自维护驱逐逻辑。
- **收益**：净减 ~280 行重复并发代码；未来若需替换为 Caffeine 仅改 1 个实现类，不波及 7 个业务点。

#### S-5：统一 `postoffice` 4 分片心跳缓冲原语与全局哈希/线程工厂工具
- **现状与证据**：
  - `RouteHeartbeatBuffer`（188 行）与 `LoginLeaseHeartbeatBuffer`（215 行）在分片数组、Murmur3 `mixHash`、固定 4 线程守护池、`CompletableFuture.allOf` 并行刷片、500 条切片与 5s 失败退避上几乎完全同构；
  - `mixHash` 在 `ChronicleQueueAdapter`、`RouteHeartbeatBuffer`、`LoginLeaseHeartbeatBuffer` 复制了 3 遍；
  - `NamedThreadFactory` / 匿名守护线程工厂在 `LocalMessageSendService`、`MessageMutationServiceImpl`、`SuperGroupSeqNudgeService`、`LoginLeaseHeartbeatBuffer`、`RouteHeartbeatBuffer` 重复编写 6 遍。
- **减法设计**：
  - 在 `common-core/concurrent` 新增 `DaemonThreadFactory`（统一命名与 daemon 属性）和 `HashMix.fmix32(int)`；
  - 在 `postoffice` 内抽取 `ShardedPeriodicBatchBuffer<T>`（封装 4 分片 Map、500 切片、并行批刷、失败 5s 退避、停机清理），`RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 仅保留各自的抖动策略、失效连接跳过与 fencing 踢线回调。
- **收益**：净减 ~220 行并发模板代码，分片数/切片大小支持统一参数调优（面向千万连接可一键调整分片数）。

#### S-6：抽取存储跨引擎共享领域规则并压缩 `RedisClusterSafeBatchExecutor` 分发样板
- **现状与证据**：
  - `ConversationControlEventRepositoryImpl`（Mongo）与 `JdbcConversationControlEventRepository`（JDBC）各自重复实现 `encodeCursor`、分片常量与分区切分规则；
  - `UserConversationRepositoryImpl` 与 `JdbcUserConversationRepository` 各自声明 `MAX_FIND_ALL_LIMIT = 5_000`；
  - `RedisClusterSafeBatchExecutor.java`（618 行）对 GET / HGETALL / SET / DEL / LUA 重复编写 5 套 `if (RedisClusterAsyncCommands) ... else if (RedisClusterConnection) ... else ...` 骨架与 `awaitFuture` 循环。
- **减法设计**：
  - 在 `common-core/business/repository` 抽离 `ControlEventCursorCodec` 与 `RepositoryLimits.MAX_CONVERSATIONS_PER_USER = 5_000`，Mongo/JDBC 双引擎共用同一规则，彻底杜绝双引擎行为漂移；
  - 在 `RedisClusterSafeBatchExecutor` 内提取私有泛型 `executeByMode` 与 `awaitAll(futures, deadline, decoder)`，保留 Standalone Pipeline / Cluster Async / Cluster Sync 全部零退化语义。
- **收益**：净减 ~180 行重复代码，双存储引擎一致性由编译期共享常量保证。

---

### 第三类：拆解超大单体类，收口过度分层（架构清晰度提升，净减 ~350 行）

#### S-7：拆解 `ConnectionManager`（1,179 行 → 核心编排 <450 行）
- **现状与证据**：`server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/connection/ConnectionManager.java` 承担了 6 项混合职责：
  1. 5 张本地连接索引 Map 与分片锁（`userLocks` / `connectionLocks`）；
  2. 认证绑定、多端登录踢线与全局连接上限控制；
  3. Redis 在线路由与登录租约注册/释放；
  4. 6 个对 `DeliveryDedupStore` 的纯透传方法（#L728-L768，`claimDelivery*`/`commitDelivery*`/`abortDelivery*`）；
  5. Channel 帧发送与背压计数（`sendMessageToConnection` / `writeMessageToConnection`）；
  6. 超时扫描与指标统计定时任务。
- **减法与拆分设计**：
  - 抽离 `LocalConnectionRegistry`（专注 5 张索引 Map、分片锁、容量计数与快照）；
  - 删除 `ConnectionManager` 上 6 个 `DeliveryDedupStore` 透传方法，由 `OnlineDispatcherImpl` 直接注入 `DeliveryDedupStore`；
  - 复用 `ConnectionManager` 中现有的异步清理池，不再额外维护孤立的 `Executors.newScheduledThreadPool(2)`（改走 Spring 统一调度或单一守护调度器）。
- **收益**：主类从 1,179 行收敛至 ~450 行，未来在 `LocalConnectionRegistry` 内挂接"超级大群本地连接订阅表"只需修改单一内聚类，不触碰认证与路由逻辑。

#### S-8：收口 `postbox` 冗余多用户包装与双套结果模型
- **现状与证据**：
  - `OfflinePushService.pushMessageToUsers(Message, List<String>)` 在全仓生产代码中**零调用**（唯一调用方 `MessagePushServiceImpl` 只调单用户 `pushMessageToUser`）；
  - 为支撑不存在的多用户批推，`postbox` 维护了两套结果模型：`common-api` 的 `PushResult`（96 行）与 `postbox` 内部的 `OfflinePushResult`（128 行，含多用户 `Map<String, PushOutcomeType>`）；
  - 5 个厂商 Provider（APNs / FCM / Huawei / Xiaomi / JPush，共 1,324 行）重复实现 `buildCanonicalExtra`、`extractSender`、日志格式与异常归类。
- **减法设计**：
  - 将 `OfflinePushService` 收敛为单用户派发接口 `dispatchToUser(Message, String userId, LateSettlementCallback)`，直接返回 `VendorPushOutcome`（轻量 record），删除 `OfflinePushResult` 与多用户并发扇出死路径（并发扇出已在 `OfflinePushEventListener.handleBatch` 经 `offlinePushBatchExecutor` 统一完成，避免双层并发嵌套）；
  - 抽取 `AbstractVendorPushProvider` 沉淀 canonical 载荷构造与公共错误归类。
- **收益**：`postbox` 净减 ~350 行（`OfflinePushServiceImpl` 从 762 行降至 ~480 行），消除批内二次线程池嵌套。

#### S-9：解耦 `ConversationFacade` 展示字段拼装（641 行 → ~350 行）
- **现状与证据**：`server/services/api-server/src/main/java/com/cheeseocean/im/apiserver/facade/ConversationFacade.java` 中 #L357-L638（约 280 行）全部是昵称/群名批量回填与视图字段拼接逻辑，与 20 余个会话控制面入口混杂。
- **减法设计**：抽离 `ConversationDisplayEnricher`（包内协作者），`ConversationFacade` 专注参数上限校验、Dubbo RPC 编排与 DTO 转换。
- **收益**：职责单一清晰，便于未来对展示字段回填独立加本地短缓存而不污染业务编排。

---

### 第四类：清理零引用死代码与文档归档

#### S-10：移除零实现零引用的 `HistoryColdArchiveStore`
- **现状与证据**：`server/common/common-core/src/main/java/com/cheeseocean/im/common/core/history/HistoryColdArchiveStore.java` 全仓无任何实现类、无任何注入点、无任何单测引用。
- **减法设计**：删除该空接口；待千万 DAU 阶段真实接入 S3/Parquet 归档存储时，结合实际分页查询与索引契约再引入具体接口，避免提前固化脱离现实的签名。

#### S-11：收敛 `server/docs/architecture/` 历史过程文档
- **现状与证据**：`server/docs/architecture/` 下累计 7 份大文档（总计 ~190 KB），其中多份为不同时期已完成的过程方案（`MILLION_SCALE_REDESIGN.md`、`POSTBOX_RESHAPE_AND_HARDENING_PLAN.md`、`NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md`、`PERFORMANCE_OPTIMIZATION_EVOLUTION.md`）。
- **减法设计**：按 `AGENTS.md` 文档维护协议，不直接删除，在 `docs/INDEX.md` 将已完结的历史阶段计划标注为「归档（已落地）」，仅保留以下 4 份活跃权威文档：
  - `ASSESSMENT.md`（服务端架构事实与演进全景）
  - `STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md`（存储引擎与分片专题）
  - `MILLION_DAU_TRANSFORMATION_DESIGN.md`（百万 DAU 改造与验收账本）
  - `CODE_SIMPLIFICATION_DESIGN.md`（本精简与面向千万级扩展设计）

---

## 四、明确不删减清单（防过度精简）

以下组件看似存在"多层"或"备用路径"，实为生产弹性与故障域隔离的必要设计，**不得合并或删除**：

1. **双层幂等 Inbox（`MessageSendInboxStore` + `IngressMessageInboxStore`）**：前者位于 `postoffice` 网关防客户端重发重复写入 Kafka，后者位于 `postmaster` 防 Kafka 至少一次投递重复分配 seq；两者故障域不同，合并会造成入口幂等失效或 seq 重复。
2. **`OnlineDispatcher` Dubbo 降级路径**：虽主路径已走 `NettyGatewayPushTransport`（`:5149`），但在直连禁用、跨网段受限或 `bootstrap-all` 单机模式下仍作为标准降级通道保留。
3. **`storage-postgres` 与 `storage-mysql` 独立子模块**：两者各仅 ~250 行，独立成模块使运行时只需按需引入对应 JDBC 驱动，避免驱动冲突与镜像膨胀。
4. **jOOQ（高频热表）+ 仓储抽象（低频配置表）混合形态**：保留 `storage-jdbc` 内 SQL 类型安全与批写优化，不退回纯手写字符串 SQL，也不引入重型 JPA 实体代理污染领域对象。
5. **`SuperGroupSeqNudgeService` 独立服务类**：当前作为 2,000 人以下在线节流提示入口，未来千万级升级为网关广播时只需替换其内部 `dispatchNudgePages` 实现，调用方 `IngressEventListener` 零改动。

---

## 五、减法后向千万 DAU 演进的「小幅度改造」路径

完成上述减法后，模块边界更收敛、扩展点唯一化，未来从 100 万 DAU 升级至 1,000 万 DAU（约 300 万并发在线、23,000 msg/s 发送峰值）仅需 4 处局部增量改造，无需推翻现有架构：

| 维度 | 百万 DAU 稳态形态 | 升至千万 DAU 的小幅改造点 | 触及范围 |
| --- | --- | --- | --- |
| **接入网关 & 万人大群** | `postoffice` 8 Pod × 5~8 万连接；`SuperGroupSeqNudgeService` 按页推在线成员 | `postoffice` 水平扩至 40~50 Pod；在 `LocalConnectionRegistry` 增加 `groupId -> Set<connectionId>` 本地订阅索引，`SuperGroupSeqNudgeService` 改为向所有在线 `postoffice` 节点广播单帧 `GROUP_NUDGE`（O(成员数) → O(网关数)） | 仅 `LocalConnectionRegistry` + `GatewayPushServerHandler` + `SuperGroupSeqNudgeService` |
| **Redis 状态面** | 单 Redis Cluster（按 key 前缀隔离） | 保持 `infra-state` 全部端口不变，配置层拆为 3 套独立 Redis Cluster（Route/Lease、Seq/Inbox、ConversationState）；将 `uc:{u}:{c}:*` 3 个 String key 收敛为单 Hash `uc:{u}:{c}` 节省 ~60% 键元数据内存 | 仅 `infra-state` 装配与 `RedisConversationStateStore` |
| **存储与冷热分层** | PostgreSQL/Citus 64 分片 + PgBouncer + 业务/历史物理双库 | 在 `StorageJdbcDataSourceFactory` 增加只读副本 `RoutingDataSource` 承接重连全量同步/历史回溯；Citus 横向扩工作节点；新增离线任务将 >180 天冷历史沉降对象存储（Parquet/S3） | 仅 `storage-jdbc` 数据源工厂 + 离线归档任务 |
| **消息队列与投递** | Kafka 64/128 分区，`DELIVERY` 死节点快退离线 | Kafka 扩至 256/512 分区；在 `KafkaQueueAdapter` 增加独立 `DELIVERY_RETRY` 延迟主题替代重投主 `DELIVERY` 尾部，保持同会话严格有序 | 仅 `infra-queue` + `DeliveryEventListener` |

---

## 六、分批落地路线与量化目标

建议按 4 个独立可验证、可回滚的批次推进，每批完成后必须通过 `./server/gradlew -p server check`（全量单测 + 7 项架构门禁）：

| 批次 | 包含项 | 改动模块 | 预期代码净减 | 风险等级 |
| --- | --- | --- | ---: | --- |
| **Batch 1（零风险基础设施沉淀）** | S-4（`BoundedLocalCache`）、S-5（`ShardedPeriodicBatchBuffer` + `HashMix` + `DaemonThreadFactory`）、S-6（`ControlEventCursorCodec` + `RedisClusterSafeBatchExecutor` 模板化）、S-10（删空接口） | `common-core`, `infra-state`, `storage-jdbc`, `storage-mongo`, `postoffice`, `business`, `postmaster` | ~700 行 | 低 |
| **Batch 2（消除双轨实现）** | S-1（收敛 `IngressEventListener` 单管线）、S-2（删除 `DirectRedisOnlineRouteReader` 统一走 `OnlineRouteService`） | `postmaster`, `postman` | ~750 行 | 中（需全量回归 `IngressCanonicalBatchTest` & `DeliveryEventListenerTest`） |
| **Batch 3（拆解单体类与收口 `postbox`）** | S-7（拆分 `ConnectionManager` + 去重透传移除）、S-8（收口 `postbox` 单用户派发 + `AbstractVendorPushProvider`）、S-9（抽离 `ConversationDisplayEnricher`） | `postoffice`, `postbox`, `api-server` | ~450 行 | 中 |
| **Batch 4（构造器与文档收敛）** | S-3（清理废弃与重复构造器重载）、S-11（`docs/INDEX.md` 归档标注） | 全服务模块 + `docs/` | ~320 行 | 低 |

**总体预期**：在 100% 保持全部功能、单测覆盖与 7 项架构门禁通过的前提下，净削减重复与历史兼容代码，压降超千行单体类体积，实现并发微原语与路由/游标真相源全仓单一化。

---

## 七、落地实测结果

四个批次均已完成并通过 `./server/gradlew -p server check`（全量 17 子模块编译、单元测试、存储契约测试及全部 7 项 Gradle 架构与规范门禁）。

### 7.1 实际变更清单与边界调整

| 批次 | 项 | 实际落地内容 | 说明 / 边界保守项 |
| --- | --- | --- | --- |
| **Batch 1** | S-4 | 新增 `common-core/cache/BoundedLocalCache`，迁移 `GroupPermissionMetadataCache`、`FriendRelationServiceImpl`、`RedisDeliveryDedupStore`、`LocalMessageSendService`（单聊+群聊）、`GroupFanoutEventListener`、`SuperGroupSeqNudgeService` 共 7 处 L1 缓存 | 统一 TTL + 抖动 + 上界驱逐语义 |
| **Batch 1** | S-5 | 新增 `common-core/concurrent/{DaemonThreadFactory,HashMix}` 与 `postoffice/concurrent/ShardedPeriodicBatchBuffer`，收敛 `RouteHeartbeatBuffer`、`LoginLeaseHeartbeatBuffer` 与 `ChronicleQueueAdapter` 哈希混合 | 消除 2 套重复分片缓冲状态机与多处匿名 `ThreadFactory` |
| **Batch 1** | S-6 | 新增 `common-core/business/repository/{ControlEventCursorCodec,RepositoryLimits}`，统一 `storage-mongo` / `storage-jdbc` 游标与上限真相源；`RedisClusterSafeBatchExecutor` 收敛 `executeByMode` 模板 | 保持 `TreeMap` 升序分片锁防死锁 |
| **Batch 1** | S-10 | 删除零引用的 `HistoryColdArchiveStore` | 保持 SPI 精简 |
| **Batch 2** | S-1 | `IngressEventListener` 合并 `handleMessage` 与批处理管线至统一 `handleRuns`（1,268 → 1,010 行，`-258` 行），移除废弃私有方法 `findPersistedMappings` | `runs.size() == 1` 保留单会话快路径兼容既有契约 |
| **Batch 2** | S-2 | 删除 `DirectRedisOnlineRouteReader`（`-148` 行），`DeliveryEventListener` / `ControlNotificationDispatcherImpl` / `ControlEventDeliveryScheduler` 统一注入 `ObjectProvider<OnlineRouteService>` | 同步更新 `postman/ARCH.md` |
| **Batch 3** | S-7 | 抽出 `LocalConnectionRegistry`（357 行，承载 5 张内存索引、连接槽位配额与 `connectionLock -> userLock` 分片锁）；`ConnectionManager` 降至 944 行（原 1,179 行），移除死方法 `toLoginLease` | 保留 `OnlineDispatcherImpl` / `DeliveryWriteFinalizer` 既有 `claimDelivery*` 调用边界，未做破坏性契约重写；同步更新 `postoffice/ARCH.md` |
| **Batch 3** | S-8 | `OfflinePushServiceImpl` 删除死常量 `CACHE_EXPIRE_HOURS` 与死方法 `offlinePushConfigToMap`，展平 170 行嵌套异步闭包为 `dispatchUserOfflinePush` / `dispatchAcrossProviders` | 5 家厂商适配器已共享 `PushPayloadFields`，不额外引入人为抽象基类；保留 `offlinePushExecutor` 隔离与超时围栏语义 |
| **Batch 3** | S-9 | 抽出 `ConversationDisplayEnricher`（299 行），`ConversationFacade` 从 641 行降至 393 行（`-248` 行） | 同步更新 `api-server/ARCH.md` |
| **Batch 4** | S-3 | 移除 `NettyGatewayPushTransport`、`GatewayPushServerHandler`、`GatewayPushServer`、`PostmanGatewayPushConfiguration`、`PostOfficeGatewayPushConfiguration` 废弃的 `ObjectMapper` 参数与兼容构造器 | 网关直连推流全链路彻底解耦 Jackson |
| **Batch 4** | S-11 | 在 `docs/INDEX.md` 将 4 份历史阶段方案标注为 `（已归档/已落地）` | 遵循只降级标注、不直接删除原则 |

### 7.2 体积与验证结果

- **跟踪文件改动统计**：41 个文件变更，`+579 / -1,981` 行（跟踪文件净减 `-1,402` 行）；新增 6 个共享原语文件（377 行）与 2 个拆分组件（`LocalConnectionRegistry` 357 行、`ConversationDisplayEnricher` 299 行），全仓生产与测试代码净变更 **`-369` 行**，单体热点文件体积明显收敛。
- **验证门禁**：`./server/gradlew -p server check` 全量通过（`BUILD SUCCESSFUL`，7 项架构与规范门禁全绿，17 个模块测试全绿）。

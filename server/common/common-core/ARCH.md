# common-core/ARCH.md — 基础设施事实快照

> 服务端共享 port/model 与基础领域原语：Repository/Queue/Cache/State port + 无状态会话序号计算器。
> 改公共组件前必读。

common-core 是基础设施 library，不拥有 HTTP server。只为厂商调用共享 `spring-web` 客户端类型，
禁止重新引入 `spring-boot-starter-web` 或 Prometheus registry 并传递给所有业务模块；
管理端与 registry 应由可执行模块显式声明。

## 1. 子包总览

| 包 | 职责 | 关键实现 |
| --- | --- | --- |
| `auth/` | 无状态 HS256 IM Token 签发、验签与双密钥轮换 | `ImTokenService`、`ImTokenAuthenticator` |
| `business/repository/` | 业务 Repository port 与跨存储引擎共享游标/上限常量（主实现在 `storage-jdbc` + `storage-postgres`，扩展适配器见 `storage-mysql` / `storage-mongo`） | `UserRepository`、`ControlEventCursorCodec`、`RepositoryLimits` 等 |
| `business/transaction/` | 持久化事务 port（实现位于各自存储适配器） | `PersistenceTransactionExecutor` |
| `cache/` | typed `CacheStore` / `CacheRegion` port（Redis 实现在 `infra-state`）、最小提交后失效契约 `CacheInvalidationRegion` 与有界短 TTL 本地缓存原语 | `CacheStore`、`CacheInvalidationRegion`、`BoundedLocalCache` |
| `history/` | 历史 port（面向 `MessageSlot` 分页，11 个必需抽象方法且无静默空/零 default，含 `commitBatch` 事务定序提交与 `findCommittedMaxSeq`）+ 共享快照辅助 `MessageSlotSnapshotSupport` / 字节预算 `MessagePullBudget` + 领域模型与异常；提交输入携带 `replayOnly`，仅重放只可恢复既有映射 | `MessageHistoryRepository`、`MessageSlotSnapshotSupport`、`MessagePullBudget`、`HistoryCommitInput`/`Result`/`Status`、`HistoryIntegrityException`、`history/model` |
| `storage/` | 存储域与引擎扩展 SPI、零 Mongo 自动装配过滤器与统一 `storage` 就绪探针聚合 | `StorageDomain`、`StorageEngineType`、`ConditionalOnStorageEngine`、`StorageMongoAutoConfigurationFilter`、`StorageHealthProbe`、`StorageHealthAutoConfiguration` |
| `metrics/` | 低基数 Micrometer 指标注册与打点 | `ImMetrics` |
| `push/` | 规范离线推送事件构造工厂 | `OfflinePushEventFactory` |
| `queue/` | `QueueAdapter` port（含 `sendAsync`/`sendBatch`/`subscribeBatch`）、消息/订阅模型、handler 与监听注解；运行时实现在 infra-queue | `QueueAdapter`、`QueueListener` |
| `queue/dlt/` | DLT 查询/redrive port 与审计存储契约；Kafka 实现在 infra-queue | `DltOperations`、`DltRedriveAuditStore` |
| `send/` | 无状态消息发送核心编排管线（`forGateway` 无历史库依赖 / `forDurableRecovery` S2S 远期持久映射恢复；幂等 inbox、权限聚合、异步/同步发布 `INGRESS`） | `MessageSendPipeline`、`IngressMessagePublisher`、`MessageOptionPolicy`、`MessageSendFingerprint` |
| `store/auth/` | Token 撤销态存储 port；Redis 实现在 infra-state | `TokenRevocationStore` |
| `store/route/` | 在线路由存储 port（含 `findByUsers` 批查）与心跳批刷模型；Redis 实现在 infra-state | `OnlineRouteService`、`OnlineRouteHeartbeatWriter` |
| `store/login/` | 跨节点登录 lease 存储 port；Redis 实现在 infra-state | `LoginLeaseStore` |
| `store/delivery/` | 设备送达水位与投递去重 port；Redis 实现在 infra-state | `DeliveryStateStore`、`DeliveryDedupStore` |
| `store/typing/` | 输入中短 TTL 状态 port；Redis 实现在 infra-state | `TypingStateStore` |
| `store/sequence/conversation/` | **无状态会话 seq 计算器**（在历史事务锁内按已提交上界分号） | `ConversationSeqAllocator` |
| `store/conversation/` | ConversationStateStore（每用户 maxSeq/readSeq/unread 热状态与视图就绪令牌） | `ConversationStateStore` |
| `store/idempotency/message/` | 发送入口 inbox（稳定消息身份、短租约、首次 ACK，供 `MessageSendPipeline` 使用） | `MessageSendInboxStore` |
| `store/idempotency/ingress/` | postmaster ingress inbox（处理租约与完成状态） | `IngressMessageInboxStore` |
| `store/fanout/` | 大群 fanout job lease、generation fencing 与页游标 port（由生效存储适配器实现） | `GroupFanoutJobStore` |
| `concurrent/` | 通用分片异步批量落库执行器、守护线程工厂与分片哈希混合工具 | `ShardedAsyncBatchWriter`、`DaemonThreadFactory`、`HashMix` |
| `gateway/` | 网关直连 Netty 多路复用客户端（断链/超时分离 + AIMD 限流 + `HALF_OPEN` 单探针）与同 JVM 本地直派装饰器 | `GatewayPushTransport`、`AsyncGatewayPushTransport`、`NettyGatewayPushTransport`、`LocalGatewayDeliveryHandler`、`LocalAwareGatewayPushTransport` |
| `notification/` | `NotificationSender` 基于 MessageSender 发系统通知，规则在 `NotificationRules` | `NotificationSender` |
| `node/` | 全服务统一节点身份模型与自动装配（`CHEESEIM_NODE_ID` 优先、非集群带随机熵防冲突、集群 `postoffice` 强制显式 ID） | `NodeIdentity`、`NodeIdentityProvider`、`NodeIdentityAutoConfiguration` |
| `startup/` | 统一进程启动摘要自动装配（独立模块输出本模块端点与核心策略，`all-in-one` 仅输出单份聚合摘要） | `StartupSummaryAutoConfiguration`、`StartupSummaryRunner`、`StartupSummaryContributor` |

## 2. 持久层契约不变量（与存储引擎无关）

- 所有存储适配器必须实现 `common-core` Repository Port、`PersistenceTransactionExecutor` 与 `StorageHealthProbe`，严禁将驱动或框架类型（`org.jooq.*` / `org.springframework.jdbc.*` / `org.springframework.data.*` / BSON）暴露给上层模块；完整存储扩展模型见 [STORAGE.md](../../docs/architecture/STORAGE.md)。
- `ConversationSequenceRepository` 归口历史域序列表，仅提供只读诊断查询与 `min_seq` 下界更新；序号写入统一由 `MessageHistoryRepository.commitBatch` 在同一历史事务内按会话升序锁行并推进。
- 用户 `maxSeq` / `readSeq` / `deletedSeq` / `deliveredSeq` 批量与单条更新必须保证单调递增（`GREATEST` / `$max`），防止多副本与异步 fallback 乱序回退水位；其中 `deletedSeq` 独立记录用户主动删除边界，严禁与 `maxSeq` 混用。
- write-behind 统一经 `ShardedAsyncBatchWriter` 实现分片聚合、定时/定量 drain、指数退避重试，并经 `ImMetrics.writerBacklog` 上报低基数 queued/inflight depth 与最老等待 age。
- `MessageHistoryRepository` 只返回 `history.model` 纯模型（11 个必需抽象方法，无静默空/零 default）；`MessageSlot` 统一使用 `receiverId`，快照编解码与防御性拷贝由 `MessageSlotSnapshotSupport` 共享；历史查询与批量幂等落盘契约由 `storage-jdbc` TCK 统一约束。
- `group_member` 存当前成员资料；`group_member_epoch` 存不可物理删除的成员生命周期区间 `[joinedVersion, leftVersionExclusive)`，服务版本化 fanout 快照。
- `user_conversation` 与 `conversation_delivery_preference` 在同一持久化事务内双写，禁止在 owner 维度视图上执行全会话扫描；`UserConversationRepository.createIfAbsent`/`createIfAbsentBatch` 必须以底层唯一约束精确返回本次新插记录，支撑 `ConversationVersionLogRepository.appendBatch(List<VersionLogEntry>)` 幂等追加；`UserConversationSyncPointRepository` 提供 `lockByKeys` 事务锁复核与 `findViewRepairPage` 原始同步点 keyset 页与持久检查点 CAS。

## 3. 会话 seq 分配器（历史事务内无状态计算）

- 路径：`store/sequence/conversation/ConversationSeqAllocator`（`allocateLocked` / `allocateLockedBatch` / `assignBatchSeqs`）
- 无状态领域计算器：仅在历史存储本地事务按会话升序锁行后，依据已锁定 `lockedCommittedMaxSeq` 与批内去重后的新身份数量计算连续区间并校验 `long` 溢出；锁管理、序列持久化、映射核对与历史提交均由 `MessageHistoryRepository.commitBatch` 所属历史适配器完成
- 允许事务回滚或确定性冲突导致未提交空洞，严禁重复、回退或提前暴露未提交号
- 已移除 Redis Lua 号段预分配与 `ConversationSeqAllocatorConfigurer` 守卫

## 4. 队列与缓存

- `IngressMessagePublisher` 同步及异步发送均使用 `ConversationIdUtil.buildIngressPartitionKey` 计算规范持久身份分区键，并经 `QueueMessageMapper` 编码为 `ProtoQueueMessage`，保留网关接收时间与业务指纹；`MessageSendFingerprint` 基于规范业务字段计算指纹，并提供 `deterministicServerMsgId` 与 `matchesPersisted`，拆分网关无历史库时在缓存过期或切主后仍保持同一消息身份。

- `QueueAdapter` 后端实现在 `infra-queue`：Chronicle（默认，单机文件）/ Kafka（集群，两种后端 payload 语义一致）
- Cache/State 的 Redis 实现在 `infra-state`；common-core 禁止重新依赖对应驱动
- common-core 禁止 import Spring Kafka、Kafka client、Chronicle 或 `infra.queue`；根构建门禁执行该边界
- 发送：`MessageProducer` 发 Protobuf bytes，key = `ConversationIdUtil.buildIngressPartitionKey`（INGRESS）或 `buildQueueKey`（瞬态回退），保证同会话同 Kafka 分区
- 消费身份：`@QueueListener.group` 是稳定数据契约；禁止用环境变量改变 group
- 消费吞吐：`cheeseim.queue.listeners.<group>` 统一配置 concurrency/batchSize/batchInterval；
  `cheeseim.queue.consumer` 统一两种后端的总尝试次数与间隔
- `spring.kafka.consumer` 只管理 Kafka transport；本项目不使用 `@KafkaListener`，
  因此 `spring.kafka.listener.*` 不会成为 QueueAdapter 的配置入口
- 消费：`@QueueListener`，批量 `batch=true, batchSize=500` 优先
- `ImMetrics` 暴露 `cheeseim.queue.ingress.pause` 计数器（低基数标签 `topic`/`reason`）与 `cheeseim.queue.ingress.paused.partitions` 水位指标，用于观测 `INGRESS` 故障保护触发的分区级暂停与恢复状态
- 批消费单条失败契约：`BatchMessageProcessingException` 构造期拒绝负索引（不归零），`failedIndex` 严格指向当前业务监听器收到的业务批次下标且仅在 `[0, failedIndex)` 均有处理依据时上报；`unwrap` 仅提取直接抛出实例，不沿外层包装异常 cause 链解出旧索引
- DLT 运维只接受 `TopicNames` 管理的 source topic；查询使用 assign + seek，不加入 group、不提交 offset；
  redrive 先校验精确 offset/checksum，再取得业务存储审计租约，broker ACK 后完成审计。
- `dlt_redrive_audit` 默认长期保留；operationId 与记录身份、operator、reason 永久绑定。
- 缓存写操作必须 `afterCommit` 删 key，避免脏读
- 业务缓存统一 `StringRedisTemplate` + 显式 JSON 类型，不使用 Java 序列化或 DefaultTyping；具备明确一致性与有界容量约束的短 TTL 热点本地缓存统一复用 `BoundedLocalCache`
- `TokenRevocationStore`、`OnlineRouteService`、`LoginLeaseStore`、`ConversationStateStore`、`IdempotencyStore` 是原子状态接口，不属于通用缓存
- `MessageSendInboxStore` 是专用状态机，不下沉到通用 `IdempotencyStore`：它需要固定 `serverMsgId/createTime`、载荷冲突检测、执行租约和首次 ACK，不能用简单 `SET NX` 表达
- `IngressMessageInboxStore` 同样是专用状态机：消费前 `SET NX` 会在崩溃时丢消息，因此必须使用 claim/complete/release；Redis 批量实现不得退化为逐消息网络往返
- `TokenRevocationStore` 使用单 key Redis HASH 维护用户封禁态、全端/设备吊销水位与单 `jti` 撤销记录，供 `postdesk` 与 `postoffice` 本地验签后零 RPC 校验
- Redis 多 key 不变量：同一 `(userId, conversationId)` 的 read/max/unread 共享 `uc` tag；tag 对长度分隔身份做 URL-safe Base64，禁止直接拼接不可信 `{}` 字符
- 跨任意 slot 的批量缓存读取/删除禁止使用 MGET/多 key DEL 或跨槽 `executePipelined`，统一经 `RedisClusterSafeBatchExecutor` 执行

## 5. 伸缩性约束（目前）

- `ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` / `UserMaxSeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter` 分桶多线程 drain + 底层单调批量 upsert 落库，退避补偿与优雅停机行为一致。
- 版本日志保留期默认 30 天（`cheeseim.storage.retention.version-log-days`，多副本经 `DistributedLeaseLock` 协调清理），仅保留增量同步窗口；超期客户端回退全量快照同步。
- 持久层设计按可水平分区/分片原则编写，所有高频写路径携带分区键（`conversation_id` / `owner_user_id` / `user_id`）。

## 6. 改动评估 checklist

- [ ] 变更表结构/DDL 须同步 `distro/postgres/schema-{business,history}.sql` 并重新触发 `storage-jdbc` jOOQ 代码生成
- [ ] 改 `ConversationIdUtil` 须评估所有存储适配器的主键与分区路由兼容性
- [ ] 新增存储引擎或方言必须通过 `storage-jdbc` / `common-core` 契约 TCK
- [ ] 改缓存 key 前缀需考虑存量数据兼容
- [ ] 新增 Lua 若使用 `KEYS[2+]`，必须证明所有 key 的 `{hashTag}` 完全一致并加入 cluster 集成用例

## 7. 会话视图修复扫描契约

`UserConversationSyncPointRepository` 以 `findViewRepairPage` 按 `(userId, conversationId)` 原始同步点索引序读取 exclusive keyset 页，页内由业务层在事务前批查视图、检查水位、实时权限和普通群类型；补建事务内锁同步点后仅复核删除/清空水位，权限与群类型不在该事务内重新校验。`ViewRepairCheckpoint(generation, afterConversationId, revision)` 持久保存每用户跨请求进度，独立于消息水位和客户端版本。仓储操作可参与调用者事务；当前同步自愈先提交每页视图与版本日志事务，全部页处理成功后再独立执行检查点 revision CAS，两者不共享提交。过期读取不能回写；扫描失败保留旧进度，已提交视图与版本日志由现有事务和条件插入保证重放幂等。回绕清空位置并递增代次，覆盖游标之前新插入及权限恢复的项。

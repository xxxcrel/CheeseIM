# common-core/ARCH.md — 基础设施事实快照

> 服务端共享 port/model 与状态机内核：Repository/Queue/Cache/State port + 序列状态机。
> 改公共组件前必读。

common-core 是基础设施 library，不拥有 HTTP server。只为厂商调用共享 `spring-web` 客户端类型，
禁止重新引入 `spring-boot-starter-web` 或 Prometheus registry 并传递给所有业务模块；
管理端与 registry 应由可执行模块显式声明。

## 1. 子包总览

| 包 | 职责 | 关键实现 |
| --- | --- | --- |
| `auth/` | 无状态 HS256 IM Token 签发、验签与双密钥轮换 | `ImTokenService`、`ImTokenAuthenticator` |
| `business/repository/` | 业务 Repository port 与双引擎共享游标/上限常量；Mongo 实现在 `storage-mongo`，关系型实现在 `storage-jdbc` | `UserRepository`、`ControlEventCursorCodec`、`RepositoryLimits` 等 |
| `business/transaction/` | 持久化事务 port；实现分别在 `storage-mongo` 与 `storage-jdbc` | `PersistenceTransactionExecutor` |
| `cache/` | typed `CacheStore` / `CacheRegion` port（Redis 实现在 `infra-state`）与有界短 TTL 本地缓存原语 | `CacheStore`、`BoundedLocalCache` |
| `history/` | 历史 port（面向 `MessageSlot` 分页，含 `persistBatch`）+ 无框架 model；Mongo 实现在 `storage-mongo`，PG/MySQL 实现在 `storage-jdbc` + `storage-postgres` / `storage-mysql` | `MessageHistoryRepository`、`history/model` |
| `storage/` | 存储平面与引擎切换 SPI、零 MongoDB 自动装配过滤器与统一 `storage` 就绪探针聚合 | `StorageDomain`、`StorageEngineType`、`ConditionalOnStorageEngine`、`StorageMongoAutoConfigurationFilter`、`StorageHealthProbe`、`StorageHealthAutoConfiguration` |
| `metrics/` | 低基数 Micrometer 指标注册与打点 | `ImMetrics` |
| `push/` | 规范离线推送事件构造工厂 | `OfflinePushEventFactory` |
| `queue/` | `QueueAdapter` port（含 `sendAsync`/`sendBatch`/`subscribeBatch`）、消息/订阅模型、handler 与监听注解；运行时实现在 infra-queue | `QueueAdapter`、`QueueListener` |
| `queue/dlt/` | DLT 查询/redrive port 与审计存储契约；Kafka 实现在 infra-queue | `DltOperations`、`DltRedriveAuditStore` |
| `send/` | 无状态消息发送核心编排管线（幂等 inbox、权限聚合、异步/同步发布 `INGRESS`） | `MessageSendPipeline`、`IngressMessagePublisher`、`MessageOptionPolicy`、`MessageSendFingerprint` |
| `store/auth/` | Token 撤销态存储 port；Redis 实现在 infra-state | `TokenRevocationStore` |
| `store/route/` | 在线路由存储 port（含 `findByUsers` 批查）与心跳批刷模型；Redis 实现在 infra-state | `OnlineRouteService`、`OnlineRouteHeartbeatWriter` |
| `store/login/` | 跨节点登录 lease 存储 port；Redis 实现在 infra-state | `LoginLeaseStore` |
| `store/delivery/` | 设备送达水位与投递去重 port；Redis 实现在 infra-state | `DeliveryStateStore`、`DeliveryDedupStore` |
| `store/typing/` | 输入中短 TTL 状态 port；Redis 实现在 infra-state | `TypingStateStore` |
| `store/sequence/conversation/` | **会话 seq allocator/状态 model/port**；cache adapter 在 infra-state | `ConversationSeqAllocator` |
| `store/conversation/` | ConversationStateStore（每用户 maxSeq/readSeq/unread 热状态） | `ConversationStateStore` |
| `store/idempotency/message/` | 发送入口 inbox（稳定消息身份、短租约、首次 ACK，供 `MessageSendPipeline` 使用） | `MessageSendInboxStore` |
| `store/idempotency/ingress/` | postmaster ingress inbox（处理租约、稳定 seq、完成状态） | `IngressMessageInboxStore` |
| `store/fanout/` | 大群 fanout job lease、generation fencing 与页游标 port（Mongo 实现在 `storage-mongo`，关系型实现在 `storage-jdbc`） | `GroupFanoutJobStore` |
| `concurrent/` | 通用分片异步批量落库执行器、守护线程工厂与分片哈希混合工具 | `ShardedAsyncBatchWriter`、`DaemonThreadFactory`、`HashMix` |
| `gateway/` | 网关直连 Netty 多路复用客户端（断链/超时分离 + AIMD 限流 + `HALF_OPEN` 单探针）与同 JVM 本地直派装饰器 | `GatewayPushTransport`、`AsyncGatewayPushTransport`、`NettyGatewayPushTransport`、`LocalGatewayDeliveryHandler`、`LocalAwareGatewayPushTransport` |
| `notification/` | `NotificationSender` 基于 MessageSender 发系统通知，规则在 `NotificationRules` | `NotificationSender` |

## 2. Mongo 持久层不变量

- 所有 `*Doc` 用拼接字符串作复合 `_id`（shard-friendly，具体实现位于 `storage-mongo`）。
- 已分片集合的 upsert/query 必须显式携带 shard key；`_id` 是复合字符串不代表 mongos 能从中推导路由字段。
- 写热点（`conversation_sequence`）用 `findAndModify $inc`，禁止 read-modify-write。
- 用户 maxSeq 单条与批量更新统一使用 `$max`；writer drain 通过 unordered bulk upsert 落库，
  禁止恢复逐条 `$set` 导致跨副本水位回退。
- write-behind 统一经 `ShardedAsyncBatchWriter` 实现分片聚合、定时/定量 drain、指数退避重试，并经 `ImMetrics.writerBacklog` 上报 queued/inflight depth 和基于最老入队时间戳动态计算的 age；标签仅使用固定 writer/state，不引入用户或会话高基数。
- 历史块 `message_block._id = {conversationId}:{blockNo}`，块内消息存稀疏 `messages.{seq-offset}`。
- `MessageHistoryRepository` 只返回 `history.model` 纯模型；`*Doc`、Mongo/BSON 类型不得穿过 port。
  `storage-mongo` 在 adapter 边界转换 Document，并把 BSON Binary 规范为 `byte[]`。
- `group_member` 是当前成员资料；`group_member_epoch` 是不可物理删除的成员生命周期事实，
  以 `[joinedVersion,leftVersionExclusive)` 服务版本化 fanout 快照。
- `conversation` 服务 owner 维度当前态；`conversation_delivery_preference` 服务 conversation 维度反向过滤，
  两者由 business 事务双写，禁止在 owner-sharded 当前态上恢复全会话 scatter-gather 查询。
- Mongo Document、索引与 impl 已归口 `storage-mongo`；common-core 禁止重新 import Spring Data Mongo。

## 3. 会话 seq 分配器（生产级，不要乱改）

- 路径：`store/sequence/conversation/ConversationSeqAllocator.allocate`
- 状态机：`ALLOCATED` / `MISS` / `EXHAUSTED` / `LOCKED`
- Redis Lua 单脚本原子操作 + lock owner UUID + lock TTL 3s（实现位于 infra-state）
- Mongo `findAndModify $inc` 作全局真相，Redis 是热缓存段
- `CLUSTER` 模式启动强校验 Redis 存在（`ConversationSeqAllocatorConfigurer.java:40`）
- 段预分配：单聊 50 / 群聊 100
- 允许空洞、禁止重复/回退
- seq 分配可作为消息 id/通知 id/批次 id 的模板复用

## 4. 队列与缓存

- `QueueAdapter` 后端实现在 `infra-queue`：Chronicle（默认，单机文件）/ Kafka（集群，两种后端 payload 语义一致）
- Cache/State/seq cache 的 Redis 实现在 `infra-state`；common-core 禁止重新依赖对应驱动
- common-core 禁止 import Spring Kafka、Kafka client、Chronicle 或 `infra.queue`；根构建门禁执行该边界
- 发送：`MessageProducer` 发 Protobuf bytes，key = `ConversationIdUtil.buildQueueKey`，保证同会话同 Kafka 分区
- 消费身份：`@QueueListener.group` 是稳定数据契约；禁止用环境变量改变 group
- 消费吞吐：`cheeseim.queue.listeners.<group>` 统一配置 concurrency/batchSize/batchInterval；
  `cheeseim.queue.consumer` 统一两种后端的总尝试次数与间隔
- `spring.kafka.consumer` 只管理 Kafka transport；本项目不使用 `@KafkaListener`，
  因此 `spring.kafka.listener.*` 不会成为 QueueAdapter 的配置入口
- 消费：`@QueueListener`，批量 `batch=true, batchSize=500` 优先
- DLT 运维只接受 `TopicNames` 管理的 source topic；查询使用 assign + seek，不加入 group、不提交 offset；
  redrive 先校验精确 offset/checksum，再取得 Mongo 审计租约，broker ACK 后完成审计。
- `dlt_redrive_audit` 默认长期保留；operationId 与记录身份、operator、reason 永久绑定。
- 缓存写操作必须 `afterCommit` 删 key，避免脏读
- 业务缓存统一 `StringRedisTemplate` + 显式 JSON 类型，不使用 Java 序列化或 DefaultTyping；具备明确一致性与有界容量约束的短 TTL 热点本地缓存统一复用 `BoundedLocalCache`
- `TokenRevocationStore`、`OnlineRouteService`、`LoginLeaseStore`、`ConversationStateStore`、`IdempotencyStore` 和 seq Lua 是原子状态接口，不属于通用缓存
- `MessageSendInboxStore` 是专用状态机，不下沉到通用 `IdempotencyStore`：它需要固定 `serverMsgId/createTime`、载荷冲突检测、执行租约和首次 ACK，不能用简单 `SET NX` 表达
- `IngressMessageInboxStore` 同样是专用状态机：消费前 `SET NX` 会在崩溃时丢消息，因此必须使用 claim/seq binding/complete/release；Redis 批量实现不得退化为逐消息网络往返
- `TokenRevocationStore` 使用单 key Redis HASH 维护用户封禁态、全端/设备吊销水位与单 `jti` 撤销记录，供 `api-server` 与 `postoffice` 本地验签后零 RPC 校验
- Redis 多 key 不变量：同一 `(userId, conversationId)` 的 read/max/unread 共享 `uc` tag；tag 对长度分隔身份做 URL-safe Base64，禁止直接拼接不可信 `{}` 字符
- 跨任意 slot 的批量缓存读取/删除禁止使用 MGET/多 key DEL 或跨槽 `executePipelined`，统一经 `RedisClusterSafeBatchExecutor` 执行

## 5. 伸缩性约束（目前）

- `ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` / `UserMaxSeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter` 分桶多线程 drain + Mongo unordered bulk `$max` 落库，退避补偿与优雅停机行为一致。
- `ConversationVersionLogDoc.createdAt` 有 30 天 TTL 索引（JDBC 保留期 `cheeseim.storage.retention.version-log-days` 默认同样为 30 天，多副本经 `DistributedLeaseLock` 协调清理），版本日志只保留增量同步窗口；超期客户端回退全量快照同步。
- 用 Mongo 时不要假设单节点；新代码按可分片原则写

## 6. 改动评估 checklist

- [ ] 改 Mongo Doc `_id` 形态会破坏正在用的 collection，需加 migration 注释
- [ ] 改 `ConversationIdUtil` 必须同步所有 Repository impl 的 `_id` 拼接
- [ ] 新建 `*RepositoryImpl` 复制邻近 impl 模式，不要自创风格
- [ ] 改缓存 key 前缀需考虑存量数据兼容
- [ ] 新增 Lua 若使用 `KEYS[2+]`，必须证明所有 key 的 `{hashTag}` 完全一致并加入 cluster 集成用例

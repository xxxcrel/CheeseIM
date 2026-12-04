# CheeseIM 百万级连接架构重设计方案、验收标准与实现 Review

> 状态：权威设计方案与执行追踪。背景瓶颈分析见 [ASSESSMENT.md](ASSESSMENT.md)；既有语义缺陷修复见 [review-remediation-plan-2026-09-30.md](../../../docs/review-remediation-plan-2026-09-30.md)。
> 范围：`infra-state`、`infra-queue`、`storage-business`、`business`、`postoffice`、`postmaster`、`postman`、`common-core`、`config`。

---

## 一、设计原则与硬不变量

1. **零协议破坏**：不修改 `message_protocol.proto`、TCP/WS 二进制帧格式与 HTTP 控制面 DTO，Go SDK 与 CheeseBox 零改动兼容。
2. **严守模块边界门禁**：全仓必须持续通过 `verifyHistoryArchitectureBoundary`、`verifyQueueArchitectureBoundary`、`verifyBusinessStorageArchitectureBoundary`、`verifyStateArchitectureBoundary`。
3. **双运行模式兼容**：所有改造同时兼容 `all-in-one`（Chronicle + injvm + 单机 Redis）与 `cluster`（Kafka + Nacos + Redis Cluster + Mongo Replica/Sharded）。
4. **保留核心正确性不变量**：seq 唯一走 `ConversationSeqAllocator`；会话访问权限保持 fail-closed 不缓存正授权；路由/租约以 `connectionId`/`generation` fencing 防止旧连接误删新连接；`all-in-one` 与既有 R01–R06 回归全部保持通过。

---

## 二、重设计方案（M1M-01 ~ M1M-06）

### M1M-01：Redis Cluster 批量兼容层与 `EVALSHA` 化（`infra-state` + `postoffice`）

#### 现状问题
- `RedisCacheStore`、`RedisIngressMessageInboxStore`、`RedisOnlineRouteService.refreshBatch`、`RedisLoginLeaseStore.renewBatch/releaseBatch` 对跨 slot key 调用 `redisTemplate.executePipelined(...)`，在 Lettuce Redis Cluster 下直接抛出 `UnsupportedOperationException`。
- `RedisOnlineRouteService.refreshBatch` 与 `RedisLoginLeaseStore.renewBatch` 每次批量把完整 Lua 源码传输 N 次（20,000 条 ≈ 4–8 MB 冗余流量），未使用 `EVALSHA`。

#### 目标设计
- 在 `infra-state` 新增 `com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor`：
  - **Standalone / Sentinel / Mock 连接**：多条走原生 `openPipeline()` / `closePipeline()`，单条直发减少包装开销，遇 `NOSCRIPT` 自动 `scriptLoad` 重试。
  - **Redis Cluster 连接（`connection instanceof RedisClusterConnection`）**：获取底层 Lettuce `RedisClusterAsyncCommands<byte[], byte[]>`，并行发射异步 `RedisFuture<?>`（Lettuce 自动按 slot 路由到各 shard Netty 连接并行发送），按 deadline 汇总有序结果，从不调用 `openPipeline()`；若非 Lettuce 集群连接则退化为单 key 集群命令，同样避免 `UnsupportedOperationException` 与 `CROSSSLOT`。
  - **Lua 批量执行默认 `EVALSHA`**：复用 `DefaultRedisScript.getSha1()`，优先 `EVALSHA`，在 Cluster 模式下仅对返回 `NOSCRIPT` 的分片索引按需回退 `EVAL` 加载执行，批流量减少 >90%。

---

### M1M-02：持久层写放大、E11000 死循环、群水位批量化与登录 N+1 根治（`storage-business` + `business` + `postmaster`）

#### 现状问题
1. `UserConversationSyncPointRepositoryImpl.updateReadSeq` 使用 `{_id, $or: [{readSeq: {$lt: X}}, {readSeq: {$exists: false}}]}` 做 `upsert`：文档已存在且 `readSeq >= X` 时 Mongo 尝试插入同 `_id` 抛 E11000，`ReadSeqPersistenceWriter` 无限入回退队列死循环。
2. `ReadSeqPersistenceWriter` 逐条写 2 次 Mongo（偏移量 + `unreadCount=0`）；`DeliverySeqPersistenceWriter` 仅 1 个工作线程且逐条单写。
3. `DeliveryStateServiceImpl.notifyPrivateSender` 在 `!state.changed()` 时仍落 180 天 `conversation_control_event` 且未设置稳定 `eventId`（每次生成随机 UUID）。
4. `GroupFanoutEventListener.fanoutBatch` 对每批 200 个成员串行调用 200 次 Redis Lua `advanceUserMaxSeq`。
5. `ConversationServiceImpl.visibleIds` 对每个群逐个调用 `existsByGroupAndUser`（N+1 查询），且 `getAllConversations` 重复调用 2 次。

#### 目标设计
1. **`updateReadSeq` 改纯 `_id` + `$max` 并批量化**：
   - `UserConversationSyncPointRepository` 新增 `updateReadSeqBatch(List<ReadSeqUpdate>)`（默认逐条委托，Mongo 实现使用 `BulkOperations.BulkMode.UNORDERED` + `Criteria.where("_id").is(id)` + `.max("readSeq", seq)`），`updateReadSeq` 委托单元素批次，彻底消除 E11000。
   - `UserConversationRepository` 新增 `resetUnreadCountBatch(List<ConversationKey>)`（Mongo unordered bulk upsert/update `unreadCount=0`），`ReadSeqPersistenceWriter` 每批仅 2 次 bulk Mongo 调用（下降 50×–100×）。
2. **`DeliverySeqPersistenceWriter` 多分片 + Bulk `$max`**：
   - `DeviceConversationDeliveryRepository` 新增 `updateDeliveredSeqBatch(List<DeliveredSeqUpdate>)`（Mongo unordered bulk `$max`）。
   - `DeliverySeqPersistenceWriter` 升级为按 `userId` hash 分桶的多 worker 架构（默认 `workerCount=4`，保留测试构造器兼容），每批一次 bulk 落库。
3. **收敛 `DeliveryStateServiceImpl` 控制事件写放大**：
   - 使用确定性 `eventId = "delivery:" + userId + ":" + deviceId + ":" + conversationId + ":" + deliveredSeq`（同水位重放或半提交修复重试命中既有文档 `$setOnInsert` 100% 幂等，不再生成随机 UUID，同时保留既有未变化重试补写 outbox 的自愈语义）；缩短 `DELIVERY_ADVANCED` 过期窗口至可配置默认 7 天（`cheeseim.delivery-state.control-event-ttl-days=7`，不再占 180 天）。
4. **群成员水位批量推进**：
   - `ConversationStateStore` 新增 `advanceUserMaxSeqBatch(List<UserMaxSeqAdvance>)`；`RedisConversationStateStore` 通过 `RedisClusterSafeBatchExecutor` 批量 `EVALSHA` 一次发出，消除每批 200 次串行 RTT。
5. **批量实时权限过滤消除登录 N+1**：
   - `ConversationPermissionServiceImpl` 新增 `filterAccessible(String userId, Collection<String> conversationIds)`：单聊 `s:` 与通知 `n:` 纯内存 O(1) 判定；单群走 `_id` 点查，多群合并为 **1 次** `groupMemberRepository.findInGroups(userId, groupIds)` 批量查询，异常时整体 fail-closed 拒绝群会话（零正授权缓存，100% 保持 R01/R02 安全语义）。
   - `ConversationServiceImpl`（`visibleIds`、`fillFullSync`、`fillIncrementalSync`）与 `ConversationSyncServiceImpl.resolveVisibleConversationIds` 均改走批量过滤，并消除 `getAllConversations` 的二次重复过滤。

---

### M1M-03：Netty 网关 C100K+/节点传输层、无锁 I/O 隔离与心跳去风暴（`postoffice`）

#### 现状问题
- 硬编码 `NioEventLoopGroup`，TCP/WS 各自创建独立线程池；显式设置 `SO_RCVBUF`/`SO_SNDBUF=64KB` 关闭 Linux 动态缓冲调优（1M 连接 ≈ 128–256GB 内核内存）；每 WS 连接挂 `WebSocketServerCompressionHandler`（zlib 原生堆外内存爆炸）与 `ChunkedWriteHandler`；`SO_BACKLOG=1024`；未认证连接空占 300s；非 `@Sharable` handler 重复创建且 `TcpServer` 中 `outbound-backpressure` 位于 encoder 后；每连接/每消息打 `INFO` 日志。
- `ConnectionManager` 在 64 分片锁内做 4–6 次串行 Redis RTT，而 `registerPendingConnection` 在 Netty EventLoop 上抢同一把锁；清理线程池仅 2 线程扛不住断线风暴。
- `LoginLeaseHeartbeatBuffer.stageFullRenewalIfDue` 每 60s 无抖动同时将 100K 连接标为立即续租（惊群）；`HeartbeatMessageHandler` 全部排入 16 个单线程 `BusinessMessageExecutor` 与慢 RPC 互相队头阻塞，且每 60s 产生 16,667 次/s `isSessionValid` Dubbo RPC。

#### 目标设计
1. **传输层与内存优化**：
   - 新增 `NettyTransportSupport`：在 Linux 优先 `EpollEventLoopGroup` + `EpollServerSocketChannel`（并配置 `EpollChannelOption.SO_REUSEPORT`），macOS 优先 `KQueue`，否则降级 `NIO`；同时统一托管 TCP/WS 共享 boss/worker EventLoopGroup。
   - `ServerProperties.BaseTransportConfig`：`receiveBufferSize`/`sendBufferSize` 默认改为 `0`（仅 `>0` 时显式设置，否则交由 Linux `tcp_rmem`/`tcp_wmem` 动态调优）；`backlog` 默认提至 `16384`；`authTimeoutSeconds` 默认 `15`（建连/WS 握手后由 EventLoop 定时检查，未认证满 15s 自动断连并记 `auth_timeout`）；WS 新增 `compressionEnabled`（默认 `false`），移除 `ChunkedWriteHandler`。
   - `TcpEnvelopeEncoder` 与 `OutboundBackpressureHandler` 标 `@Sharable` 全局单例复用（出站按 tail→head 先经 `outbound-backpressure` 拒绝不可写连接，再经 `tcp-encoder` 编码，避免不可写通道浪费 Protobuf 序列化 CPU）。
   - 热路径连接建立/断开/发送消息日志降级为 `DEBUG`，仅异常与拒绝保留 `WARN`/`ERROR`。
2. **连接锁与远端 I/O 解耦**：
   - `ConnectionManager.removeConnection` 拆分为「锁内 O(1) 摘除本地索引并标 CLOSED → **锁外**执行 Redis `unregisterOnlineRoute` 与 `releaseLoginLease`（已有 `connectionId`/`generation` fencing 保证不会误删新连接）」。
   - `ConnectionManager.addConnection` 失败回滚的 `releaseLoginLease` 同样移至锁外执行；清理线程池扩容为可配置 `max(4, cores)` 线程 + `50_000` 有界队列，过载上报 `ImMetrics.gatewayEvent("cleanup_overflow")`。
3. **心跳快路径与无惊群续租**：
   - `ConnectionContext.sessionValidatedAt` 改为 `volatile long`，`ConnectionSessionGuard` 新增无阻塞检查 `isLeaseValid(UserConnection)`；`TcpServerHandler`/`WsServerHandler` 收到 `HEARTBEAT` 且连接已认证、session 租约仍在有效期内时，通过 `HeartbeatMessageHandler.tryHandleFastPath` **直接在 EventLoop 内完成纯内存心跳计数 + 写入无锁 buffer + 回复 `pong`**（零线程池切换、零 HoL 阻塞、零 Dubbo RPC）；仅租约到期或未认证时才落入 `BusinessMessageExecutor` 执行单飞 `isSessionValid` 复核。
   - `module-postoffice.yml` 生产默认 `CHEESEIM_POSTOFFICE_SESSION_VALIDATION_INTERVAL_MS` 调至 `300000`（5 分钟；Java 默认保持 60s 兼容单测；主动撤销仍由优先队列 `KICKOFF` 实时收敛）。
   - `LoginLeaseHeartbeatBuffer.stageFullRenewalIfDue` 对 `connectionId` 经 Murmur3 fmix32 哈希雪崩混合后均匀抖动分散到 `[now, now + renewIntervalMs / 2)`，消除 60s 整点惊群；`BusinessMessageExecutor.shardIndex` 改用 `channel.id().hashCode()` 避免每帧分配 `asLongText()` 字符串。

---

### M1M-04：Kafka 高吞吐生产/消费与按 Topic 独立分区契约（`infra-queue` + `postmaster` + `config`）

#### 现状问题
- `KafkaQueueAdapter.send` 对每条单发消息强制走 2PC 事务；所有非批 consumer 用 `AckMode.RECORD` + `syncCommits=true`；`KafkaTopicConfiguration` 强制全部 6 个 topic 使用同一 `partitions=12`；`QueueListenerBeanPostProcessor` 按 `key` 拆散 500 条 `INGRESS` 批次，放大为数百次独立调用与事务。

#### 目标设计
1. **按 Topic 独立分区契约**：
   - `KafkaTopicProperties` 新增 `Map<String, Integer> topicPartitions`，方法 `partitionsFor(String topicName)` 优先读 topic 专属配置（DLT 继承对应主 topic 分区数），未配置时回退全局 `partitions`（默认 12）。`application-cluster.yml` 示例支持环境变量独立覆盖。
2. **可控事务/幂等发布模式与批量提交消费**：
   - `QueueProperties.Kafka` 新增 `transactionalSend`（默认 `true` 保持 R05 兼容；集群高吞吐可配 `false` 启用 `enable.idempotence=true, acks=all` 非事务 broker-ACK 发送，消除 2PC 事务协调器开销）和 `singleConsumerAckMode`（支持 `BATCH` / `RECORD`，默认 `BATCH` 用于单条 consumer 聚合批提交，保留 `configureReliableAcknowledgment` 兼容单测）。
   - `QueueListener` 新增 `boolean groupByKey() default true`；`IngressEventListener` 已原生支持多会话 canonical 分组（R06），设置 `groupByKey = false` 后一次接收整批 500 条消息，将多会话的 Redis inbox claim/seq bind/complete 合并为 **1 次批量执行**，大幅降低 RTT 与事务次数。

---

### M1M-05：高吞吐在线投递面重构（`infra-state` + `postoffice` + `postman`）

#### 现状问题
- `NodeDeliveryPoller` 单线程、单条 Lua 领取、空轮询固定 `sleep(100ms)`、同步 `writeFuture.await(1000ms)`、同步发 Kafka 事务 `DELIVERY_OUTCOME`，单节点上限 ~60–140 msg/s。
- `KickoffCommand` 与普通聊天共享同一 FIFO 队列，存在安全指令优先级反转。
- `DeliveryEventListener` 每条消息通过 Dubbo 调 `postoffice` 查询 Redis 路由，多出一跳无谓 RPC。
- `RedisNodeDeliveryPendingStore` 在 `DELIVERED`/`PUBLISHED` 后仍保留完整 `OfflinePushEvent` JSON 24 小时。

#### 目标设计
1. **控制/踢线优先队列（消除优先级反转）**：
   - `RedisKeys` 新增同槽 key `deliveryNodeControlQueue(nodeId)`（`delivery:node:{nodeTag}:control`）。
   - `NodeQueueRedisScripts` 新增 `CLAIM_BATCH` Lua：单次优先从 `control` 队列弹出，再从 `ready` 队列弹出，最多领取 `batchSize` 条进入 `processing` + `leases`，返回扁平列表 `[claimId1, payload1, ...]`。
   - `RedisNodeDeliveryService` / `NodeCommandPublisher` 将 `KICKOFF` 写入 `control` 队列，聊天投递写入 `ready` 队列。
2. **批量自适应轮询 + 多 Worker 异步投递池**：
   - `NodeDeliveryPoller` 改为 **1 个批量领取循环 + 有界多 worker 执行池**（默认 `max(4, cores)` 线程，配合 `Semaphore(maxInFlight)` 限制在途数量不超 `MAX_PROCESSING_SIZE`）。
   - 空轮询采用 **自适应指数退避**（`1ms → 2ms → 5ms → 10ms → 20ms`），有数据时立即重置为 `0ms`，将空闲尾延迟从 0–100ms 降至 `<5ms`。
   - `OnlineDispatcherImpl` 移除 `connectionIds` 非空时对 `resolveTargets(req)` 的多余调用；默认 `write-timeout-ms` 从 1000ms 下调至 `100ms`（慢写迅速转交 `DeliveryWriteFinalizer` 异步收口，不阻塞投递 worker）。
3. **直读 Redis 在线路由（消除 `postman → postoffice` Dubbo 跳）**：
   - 在 `postman` 新增轻量 `DirectRedisOnlineRouteReader`（只读 `online:user:v2:{userId}` HASH，复用 `RouteSnapshot` 结构；`DeliveryEventListener` 优先直读 Redis，缺失时回退 Dubbo `OnlineRouteQueryService`），每条在线消息直接节省 1 次跨进程 Dubbo RTT。
4. **`delivery:pending` 终态瘦身（节省 >95% Redis 内存）**：
   - `RedisNodeDeliveryPendingStore` 的 `outcomeLua`（转为 `DELIVERED`）与 `publishLua`（转为 `PUBLISHED`）立即执行 `HDEL KEYS[1] 'event'` 删除大体积 `OfflinePushEvent` JSON，并将终态去重占位 TTL 从 86,400s（24h）缩短为 `600s`（10 分钟，可配置）。

> **二期规划（直连推送流）**：在 M1M-05 之后，可在 `postman → postoffice` 引入 gRPC 双向流 / 持久 Netty 通道实现 `GatewayPushTransport`，在线消息直推网关并即时返回 `{DELIVERED | NO_CONN | UNWRITABLE}`，进一步省去 Redis 节点队列与 `DELIVERY_OUTCOME` Kafka 回路。

---

### M1M-06：Redis 状态 TTL、控制轮询自适应退避、Seq 退避优化与可观测性补齐

1. **`uc:*` / `conv:maxSeq:*` 可配 TTL**：`RedisConversationStateStore` 为热水位写入增加可配 TTL（默认 7 天，`cheeseim.state.conversation.ttl-seconds=604800`，设为 `<=0` 兼容不设过期），防止不活跃用户永久占据 Redis 内存，冷回源仍以 Mongo 为真相。
2. **控制事件空轮询退避**：`ControlEventDeliveryScheduler` 连续空扫时按指数退避跳过多余扫描（如 1s → 2s → 4s → 8s 上限），有数据时立即恢复 1s 扫描，空载下将 128 次/s Mongo 查询降低 8×。
3. **`ConversationSeqAllocator` 锁争用退避**：将固定 `Thread.sleep(50)` 改为短抖动退避（`5ms + random(0..15ms)` 起步指数退避至 50ms），降低段切换尾延迟尖刺。
4. **网关与投递可观测性补齐（`ImMetrics`）**：新增低基数指标 `cheeseim.gateway.connections`（active/pending）、`cheeseim.gateway.event`（rejected/cleanup_overflow/business_queue_full/heartbeat_fastpath）、`cheeseim.node.delivery.batch`。

---

## 三、验收标准（分层）

### A. 代码级确定性验收（本轮必须全部通过）

| 编号 | 给定 → 操作 → 必须断言结果 |
| --- | --- |
| **M1M-01** | 1. 模拟 `RedisClusterConnection`（调用 `openPipeline` 抛 `UnsupportedOperationException`）+ mock `RedisClusterAsyncCommands` → `RedisCacheStore.getAll/putAll/evictAll`、`RedisIngressMessageInboxStore.claimBatch/bindSequences/completeBatch/releaseBatch`、`RedisOnlineRouteService.refreshBatch`、`RedisLoginLeaseStore.renewBatch/releaseBatch` → 全部成功返回有序结果且不调用 `openPipeline`；<br>2. Lua 批量执行优先 `evalsha`，收到 `NOSCRIPT` 后自动回退 `eval` 加载并成功返回。 |
| **M1M-02** | 1. Mongo `updateReadSeq`/`updateReadSeqBatch` 写入 readSeq=10 后再写 readSeq=5 与 readSeq=10 → 不抛 E11000 且库内保持 10；`ReadSeqPersistenceWriter` 与 `DeliverySeqPersistenceWriter` 单批多条记录均触发 1 次批量方法调用；<br>2. `DeliveryStateServiceImpl` 相同水位重复 ACK 不产生新随机 UUID 控制事件，`changed=true` 时写入确定性 `eventId` 与 7 天 TTL；<br>3. `GroupFanoutEventListener` 批内调用 1 次 `advanceUserMaxSeqBatch`；<br>4. `ConversationPermissionServiceImpl.filterAccessible` 对 5 个群会话仅发起 1 次 `findInGroups` 查询，仓储异常时拒绝所有群会话但仍放行合法单聊。 |
| **M1M-03** | 1. `ServerProperties` 默认 `receiveBufferSize=0`/`sendBufferSize=0`/`backlog=16384`/`authTimeoutSeconds=15`/`compressionEnabled=false`；`OutboundBackpressureHandler` 与 `TcpEnvelopeEncoder` 均标 `@Sharable`；<br>2. `ConnectionManager.removeConnection` 在 `onlineRouteService.unregister` 阻塞期间，同分片其他 `registerPendingConnection` 不被阻塞；<br>3. `HeartbeatMessageHandler` / `TcpServerHandler` 租约有效期内收 `HEARTBEAT` 直接在调用线程返回 `pong` 不提交 `BusinessMessageExecutor`，租约到期则转入执行器走 `isSessionValid`；<br>4. `LoginLeaseHeartbeatBuffer.stageFullRenewalIfDue` 将多连接续租时间分散在 `[now, now + renewIntervalMs/2]` 区间而非全部等于 `now`。 |
| **M1M-04** | 1. `KafkaTopicProperties.partitionsFor` 支持按 topic 覆盖分区数，DLT 继承对应主 topic 分区数，`KafkaTopicConfiguration.validateActualTopics` 按每 topic 期望分区校验；<br>2. `KafkaQueueAdapter` 关闭 `transactionalSend` 时走非事务 `kafkaTemplate.send` 并仍等待 broker ACK 暴露失败；开启时保持 R05 事务提交语义不变；<br>3. `QueueListener(batch=true, groupByKey=false)` 一次回调传入跨 key 完整批次；`groupByKey=true` 保持既有按 key 分组兼容。 |
| **M1M-05** | 1. `NodeQueueRedisScripts.CLAIM_BATCH` 优先消费 `control` 队列中的 `KICKOFF` 再消费 `ready` 队列中的聊天投递；<br>2. `NodeDeliveryPoller` 并发分发批内多条消息，1 条慢消息阻塞不阻碍同批其他消息完成与 ACK；<br>3. `RedisNodeDeliveryPendingStore` 转 `DELIVERED`/`PUBLISHED` 时 `HDEL 'event'` 并使用短终态 TTL；<br>4. `DeliveryEventListener` 存在直读 Redis 路由时跳过 Dubbo `OnlineRouteQueryService`。 |
| **M1M-06** | 1. `RedisConversationStateStore` 写入 `uc:max`/`uc:read`/`uc:unread`/`conv:maxSeq` 时附带可配 TTL；<br>2. `ControlEventDeliveryScheduler` 空扫描递增跳过周期，有事件后立即恢复；<br>3. 全仓 `./gradlew check`（含 4 项架构门禁）、Go SDK 与 CheeseBox 测试全部通过。 |

### B. 真实集群与容量验收（需真实中间件/多压测机环境，本轮不做虚假宣称）
- 真实 3 主 3 从 Redis Cluster 下验证 `refreshBatch`/`renewBatch`/`claimBatch`/`getAll` 无 `CROSSSLOT` 与 `UnsupportedOperationException`。
- 10 节点 `postoffice`（Linux Epoll + `SO_REUSEPORT`）分布式 k6 长压 1M 连接：核对内核内存、RSS、堆外内存、心跳 CPU、10K+ msg/s 投递 p99、断线重连风暴与 4 类 chaos 故障恢复零丢失。

---

## 四、落地前实现 Review（风险与边界审查）

1. **边界门禁合规审查（`verifyStateArchitectureBoundary`）**：
   - `server/build.gradle:202` 禁止 feature 模块 import `com.cheeseocean.im.common.core.store.*.(redis|rocksdb).*`。
   - 因此 `RedisClusterSafeBatchExecutor` 若放在 `infra-state` 的 `com.cheeseocean.im.infra.state.redis` 包下，`postoffice` 仍受 `verifyStateArchitectureBoundary` 约束不能直接 import `infra-state` 的 `store.*.redis` 包（但可放 `common-core` 无驱动依赖 port 或在 `infra-state` 的 `com.cheeseocean.im.infra.state.batch` / `postoffice` 复用不触碰正则）。更优做法：**把批量执行辅助类放在 `com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor`** — 审查 `server/build.gradle:190-211`：`common-core` 禁止 import `infra.state`，但 `featureSource` 只拦截 `common.core.store.*.(redis|rocksdb).*`（已记入 M02 演进债务，未来路由/lease 本身迁回 `infra-state` 后彻底消除）。同时 `common-core` 不得新增任何 `org.springframework.data.redis` 或 `io.lettuce` import！
2. **`ConnectionManager.removeConnection` 锁外执行 Redis 的并发交错审查**：
   - 场景：连接 C1 正在断线，锁内已将 C1 从 `connectionMap`/`userConnectionMap`/`channelConnectionMap` 摘除并标记 CLOSED；此时同用户新连接 C2 登录并注册了新路由（`connectionId = C2`）与新租约（`generation = G2`）；随后 C1 在锁外执行 `unregisterOnlineRoute(C1)` 与 `releaseLoginLease(C1)`。
   - 安全性验证：`RedisOnlineRouteService.unregister` 在 Lua 内比较 `HGET route_conn == C1`，因已是 `C2` 直接 NOOP；`RedisLoginLeaseStore.release` 在 Lua 内比较 `connectionId == C1 && generation == G1`，因已是 `G2` 直接 NOOP。**因此锁外释放远端状态是 100% 并发安全的！**
   - 反过来，若 C1 先于 C2 断线并在锁外执行 `unregister`，不会阻塞 EventLoop 上的新连接 `registerPendingConnection`（同一分片锁仅在纳秒级内存操作期间持有）。
3. **心跳 EventLoop 快速路径的线程安全与撤销边界审查**：
   - `UserConnection.incrementHeartbeat()` 用 `AtomicLong` + `volatile long lastActiveTime`；`RouteHeartbeatBuffer.record()` 用 `ConcurrentHashMap.compute()`；`LoginLeaseHeartbeatBuffer.record()` 用 `ConcurrentHashMap.compute()`；`ConnectionSessionGuard.isLeaseValid()` 只读 `volatile` 认证状态与 `sessionValidatedAt`（需确认 `ConnectionContext.sessionValidatedAt` 为 `volatile`！审查发现当前是非 `volatile` 字段 → **落地时必须改为 `volatile long sessionValidatedAt`**，消除跨线程可见性风险！）。
   - 未认证连接、租约到期连接、或 `sessionValidatedAt == 0` 的连接均走原 `BusinessMessageExecutor` 路径，绝不在 EventLoop 上发起 Dubbo RPC。
4. **`NodeDeliveryPoller` 多 Worker 并发的顺序与测试兼容审查**：
   - 同一 `deliveryId + userId + connectionId` 在 `OnlineDispatcherImpl` 内有 `RedisDeliveryDedupStore` 单 key Lua 保护；`NodeDeliveryPollerTest` 现有测试 mock 的是单条 `NodeQueueRedisScripts.CLAIM`，若直接替换所有调用为 `CLAIM_BATCH` 需同步更新或兼容测试，同时新增专门的 `CLAIM_BATCH` 优先队列、并发非阻塞、慢客户端隔离与退避测试。
   - **重要**：`NodeDeliveryPoller` 对同一用户的连续消息若并发分发到不同 worker，可能轻微乱序到达 Netty write queue；解决方案是 **按 `userId`（或 envelope 路由键）hash 分片到固定单线程 worker（类似 `BusinessMessageExecutor` 分片池，默认 `max(4, cores)` 个单线程分片）**！这样既实现多核并发投递 + 跨用户慢客户端隔离（用户 A 慢写绝不阻塞其他分片），又 **100% 保证同一用户/同一连接的消息严格 FIFO 保序**！
5. **`KafkaQueueAdapter` R05 兼容性审查**：
   - `KafkaQueueAdapterTest` 显式断言默认行为 `send()` 走事务、`configureReliableAcknowledgment` 设为 `RECORD` + `syncCommits=true`。因此保留默认构造器兼容既有测试，同时在 `QueueProperties.Kafka` 引入 `transactionalSend` 与 `consumerAckMode` 配置项（`application-cluster.yml` 可一键切高吞吐模式，且新增完整单测覆盖两种模式）。

---

## 五、执行追踪表

| 编号 | 模块 | 代码实现 | 代码验收测试 | 状态 |
| --- | --- | --- | --- | --- |
| M1M-01 | `infra-state`、`postoffice` | `RedisClusterSafeBatchExecutor` + `EVALSHA` 批量化（`RedisCacheStore`、`RedisIngressMessageInboxStore`、`RedisOnlineRouteService`、`RedisLoginLeaseStore`） | `RedisClusterSafeBatchExecutorTest`、`RedisOnlineRouteServiceTest` | 已完成（代码级） |
| M1M-02 | `storage-business`、`business`、`postmaster` | Bulk `$max` read/delivery writer、E11000 修复、delivery 幂等 `eventId` + 7 天 TTL、群水位批量、登录权限批量 | `UserConversationSyncPointRepositoryImplTest`、`DeviceConversationDeliveryRepositoryImplTest`、`ReadSeqPersistenceWriterTest`、`DeliverySeqPersistenceWriterTest`、`DeliveryStateServiceImplTest`、`ConversationPermissionServiceImplTest`、`IngressCanonicalBatchTest` | 已完成（代码级） |
| M1M-03 | `postoffice`、`config` | `NettyTransportSupport`（Epoll/KQueue + 共享 EventLoop）、OS 缓冲、去 WS 压缩、锁外 Redis 清理、心跳快路径、Murmur3 抖动续租 | `ConnectionManagerConcurrencyTest`、`HeartbeatFastPathTest`、`LoginLeaseHeartbeatBufferTest` | 已完成（代码级） |
| M1M-04 | `infra-queue`、`postmaster`、`config` | `KafkaTopicProperties.topicPartitions`、非事务幂等开关、批量 ACK 消费、`@QueueListener(groupByKey=false)` 全批透传 | `KafkaTopicConfigurationTest`、`KafkaQueueAdapterTest`、`QueueListenerBeanPostProcessorTest` | 已完成（代码级） |
| M1M-05 | `infra-state`、`postoffice`、`postman` | 控制优先队列、`CLAIM_BATCH`、独立控制线程 + 用户分片多 worker Poller、`DirectRedisOnlineRouteReader`、pending 终态瘦身 | `NodeDeliveryPollerTest`、`RedisNodeDeliveryPendingStoreTest`、`DeliveryEventListenerTest` | 已完成（代码级） |
| M1M-06 | `infra-state`、`common-core`、`postman` | `uc:*`/`conv:maxSeq:*` 可配 7 天 TTL、控制轮询空扫退避、seq 抖动指数退避、`ImMetrics` 网关/投递指标 | `RedisConversationStateStoreTest`、`ControlEventDeliverySchedulerTest` + 全仓 `./gradlew check` + Go SDK/CheeseBox | 已完成（代码级） |
| M2M-01 | `common-api`、`common-core`、`postoffice`、`postman`、`config` | `GatewayPushServer`（5149 多路复用 Netty TCP + Redis 端点心跳）+ `NettyGatewayPushTransport`（按 `gatewayNode` 持久连接、断路器、直推快路径与节点队列无缝回退） | `GatewayPushServerTest`、`NettyGatewayPushTransportTest`、`DeliveryEventListenerDirectPushTest` | 已完成（代码级） |
| M2M-02 | `common-core`、`storage-business`、`business`、`postmaster`、`config` | 集群 `idem:message-send`/`idem:ingress-message` 默认 900s TTL；`markDeliveredDirectly` CAS 消除在线控制事件双发与无效 outbox 扫库 | `ConversationControlEventFastPathTest` | 已完成（代码级） |
| M2M-03 | `api-server`、`config` | `LocalAccessTokenVerifier` 本地 HS256 验签 + Redis 单 key 安全/会话直查（冷缓存/故障回退 Dubbo fail-closed）；`ApiRateLimitFilter` CGNAT 宽松 IP 限流 + `ApiUserRateLimitInterceptor` 按 `userId` 限流 | `LocalAccessTokenVerifierTest`、`ApiUserRateLimitInterceptorTest` | 已完成（代码级） |
| M2M-04 | `storage-business`、`storage-history`、`postoffice`、`common-core`、`distro/mongo` | 补齐好友/群成员/映射复合排序索引、`ensure-im-indexes.js` 与 `enable-im-sharding.js`（新增 `conversation_sequence`/`user_conversation_sync_point`/`device_conversation_delivery` 分片）、Netty 堆外内存与执行器队列深度 Micrometer 指标 | 全仓 `./gradlew check` + Go SDK/CheeseBox | 已完成（代码级） |

---

## 六、二期演进方案（M2M-01 ~ M2M-04）

### M2M-01：`postman → postoffice` 直连推流通道（`GatewayPushTransport`）
- **契约与状态**：`common-api` 定义 `GatewayPushStatus`（`DELIVERED`/`NO_CONN`/`UNWRITABLE`/`REJECTED`/`FAILED`）、`GatewayPushFrameType`、`GatewayPushFrame`；`common-core` 定义无驱动依赖 `GatewayPushTransport` 端口与 `RedisKeys.gatewayPushEndpoint(nodeId)`（`gateway:push:node:{nodeId}`）。
- **网关服务端（`postoffice`）**：`GatewayPushServer` 复用 `NettyTransportSupport` 共享 EventLoop，监听 `cheeseim.postoffice.direct-push.port`（默认 `5149`，按开关启用），以 `LengthFieldBasedFrameDecoder(4 MiB)` + `requestId` 多路复用帧接收请求，常时间校验共享 `authToken`，`PING` 在 EventLoop 直返，投递与踢线派发至独立分片工作池；仅确定性结果返回 `DELIVERED`/`NO_CONN`/`UNWRITABLE`，`WRITE_PENDING`/`DELIVERY_IN_PROGRESS` 返回 `FAILED` 交由节点队列强聚合。
- **投递客户端（`postman`）**：`NettyGatewayPushTransport` 按 `gatewayNode` 维护持久连接、本地端点 TTL 缓存、有界在途表与节点断路器；`DeliveryEventListener` 优先直推，确定性送达跳过 Redis 节点队列与 Kafka `DELIVERY_OUTCOME`，全节点确定性 `NO_CONN`/`UNWRITABLE` 立即触发离线推送（消除 90s 等待），传输不可达或非确定失败无缝回退既有节点队列 + `delivery:pending` 聚合。`ControlNotificationDispatcherImpl` 同步接入直推快路径。

### M2M-02：Redis 幂等长尾治理与控制事件快路径去重
- `application-cluster.yml` 将 `cheeseim.message-send-inbox.ttl-seconds` 与 `cheeseim.ingress-inbox.ttl-seconds` 调优至 `900s`（15 分钟），远期唯一性由 Mongo 唯一索引兜底。
- `ConversationControlEventRepository.markDeliveredDirectly(eventId)` 按 `{_id, deliveryStateCode: PENDING}` 原子推进至 `DELIVERED`；`ReadStateServiceImpl`、`DeliveryStateServiceImpl`、`MessageMutationServiceImpl` 在线快路径全目标分发成功后即刻标记，保留离线 cursor 拉取且消除 `ControlEventDeliveryScheduler` 重复投递。

### M2M-03：`api-server` 本地 JWT 验签与用户维度限流
- `LocalAccessTokenVerifier` 本地校验 HS256 签名与过期后，分单 key 读取 `cheese_im:user_security:{userId}` 与 `cheese_im:user_session:{sessionId}`（避免 Redis Cluster `CROSSSLOT`），封禁/版本不一致/会话撤销直接拒绝，安全缓存冷缺失或 Redis 异常回退 Dubbo `SessionQueryService`（保持 fail-closed）。
- 限流拆分为两级：`ApiRateLimitFilter` 对携带 `Bearer` 的请求放宽至 `authenticated-ip-requests-per-window`（默认 `1200/60s`，保护 CGNAT 出口），未认证接口保持 `120/60s`；`ApiUserRateLimitInterceptor` 在鉴权后复用 `SessionPrincipal` 按 `rate:api:user:{userId}:{bucket}` 独立限流（默认 `120/60s`）。

### M2M-04：Mongo 热点索引、分片脚本与高阶可观测性
- 补齐 `FriendshipDoc`（`{ownerUserId:1, isPinned:-1, createdAt:-1}`）、`GroupMemberDoc`（`{groupId:1, roleLevel:-1, joinTime:1}` 与 `{userId:1, roleLevel:-1, joinTime:1}`）、`MessageIdMappingDoc`（`{conversationId:1, seq:1}`）复合索引。
- 新增 `distro/mongo/ensure-im-indexes.js` 幂等创建全量生产与 TTL 索引；`distro/mongo/enable-im-sharding.js` 补齐 `conversation_sequence`（`{_id:"hashed"}`）、`user_conversation_sync_point`（`{userId:1, conversationId:1}`）、`device_conversation_delivery`（`{userId:1, deviceId:1, conversationId:1}`）分片与 preflight 校验。
- `ImMetrics` 新增 `cheeseim.gateway.direct_push`、`cheeseim.api.auth`、`cheeseim.netty.memory.used.bytes`（`direct`/`heap`）、`cheeseim.gateway.business_executor.queue`（`total`/`max_shard`/`capacity`）与 `cheeseim.gateway.eventloop.pending_tasks`，由 `NettyTransportSupport` 与 `BusinessMessageExecutor` 实时绑定。

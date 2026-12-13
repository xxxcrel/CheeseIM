# CheeseIM 服务端百万 DAU 架构改造详细设计

> 定位：CheeseIM 服务端面向 **100 万 DAU** 容量目标的阻断性缺陷治理、热路径解耦与存储扩展改造总设计。
> 约束：所有代码改动遵循 `AGENTS.md` 与 `server/AGENTS.md` 模块边界，不破坏现有 Protobuf 线协议、存储双引擎 SPI 与单机 `all-in-one` 联调体验。

---

## 1. 目标容量模型与负载基线

| 维度 | 目标规模 | 推导口径 |
| --- | --- | --- |
| 日活跃用户（DAU） | 1,000,000 | — |
| 峰值同时在线（PCU） | 200,000 – 300,000 | DAU × 20%–30%（含多端约 260k–390k 长连接） |
| 重连风暴峰值 | 50,000 conn/s | 机房/运营商抖动后 5–10s 内集中重连与 `AUTH` |
| 消息上行峰值（Ingress） | 2,000 – 5,000 msg/s | 晚高峰 / 热点群突发 |
| 在线投递峰值（Delivery） | 10,000 – 50,000 delivery/s | 私聊 + 普通群写扩散（1:5 – 1:15） |
| 离线推送峰值（Offline Push） | 3,000 – 15,000 push/s | 约 30% 接收方离线触发 |
| 日消息写入量 / 月累积量 | 50,000,000 条/日 / 15 亿行/月 | 人均 50 条/日 |
| 控制事件与版本日志 | 10,000 – 30,000 event/s | 已读回执、撤回、会话变更 |

### 核心 SLO 验收红线

| 链路 | 指标 | 目标值 |
| --- | --- | --- |
| 私聊 / 小群发送 ACK | p99 | ≤ 50 ms（峰值 ≤ 150 ms） |
| 同机房在线端到端投递 | p99 | ≤ 200 ms（峰值 ≤ 500 ms） |
| 重连 `AUTH` + 增量同步 | 吞吐 / 成功率 | ≥ 50,000/s，非过载拒流率 0% |
| 历史写入零丢数 / 零静默跳消息 | 守恒率 | 100%，不允许因历史写入滞后导致客户端永久跳过消息 |
| 离线推送吞吐 | 单 `postbox` 副本 | 无死锁，厂商慢抖隔离，单厂商故障不影响其他厂商 |

---

## 2. 架构瓶颈全景与优先级矩阵

### 2.1 P0 阻断性缺陷（12 项）

| 编号 | 模块 | 缺陷与根因 | 失效阈值与后果 | 所属阶段 |
| --- | --- | --- | --- | --- |
| **P0-1** | `postbox` | `OfflinePushEventListener` 与 `OfflinePushServiceImpl` 共用同一 `offlinePushExecutor`（`core=8, max=32, queue=2000`）；批量 ≥8 条时父任务占满 core 线程并阻塞 `.get(30s)` 等待队列中的子任务形成自死锁；缺乏按厂商隔离舱壁；`DeviceTokenServiceImpl` 未保存 Android OEM 厂商标识 | 批次 ≥8 必现 30s×N 死锁，触发 Kafka rebalance 与 100% DLT | **Phase 1** |
| **P0-2** | `api-server` | `ApiRateLimitFilter` 未放行 `/api/server/**`（无 `Bearer` 头被限 120/60s = 2 req/s）；`trusted-proxy-hops` 默认 `0` 导致 LB 后全部用户共享单一代理 IP 额度（1200/60s = 20 req/s） | 上线后 S2S 与 C 端 HTTP 立即 429 熔断 | **Phase 1** |
| **P0-3** | `postman` | `DeliveryEventListener.requeuePartialFailures()` 将局部失败同步重发回 `TopicNames.DELIVERY`，无重试次数上限、无退避延迟、无 DLT 截断 | 单个 `postoffice` 宕机（60s endpoint TTL）触发无限零退避重投风暴（3k/s 放大至 300k/s） | **Phase 1** |
| **P0-4** | `infra-queue` | `KafkaQueueAdapter.subscribeBatch` 未抛 `BatchListenerFailedException` 或做单条隔离，批内任意 1 条业务异常（如 5s 权限缓存窗口内的禁言/踢群竞态）导致整批最多 499 条健康消息被送入 `.DLT` | 正常群管理操作引发健康消息批量丢失进 DLT | **Phase 1** |
| **P0-5** | `postoffice` | `GatewayPushServer.controlExecutor` 为单线程；`ConnectionManager` 在 `postoffice-business` 线程上同步 `.join()` 执行跨节点踢线（`login-lease.enforce` 启用后）；单节点 `auth-rate-limit` 5000/s 偏低 | 重连风暴下踢线排队打满业务池，拖垮 `AUTH` 与 `CHAT_SEND` | **Phase 1** |
| **P0-6** | `postmaster` / `business` | `NORMAL_GROUP` 无成员数上限与自动升级 `SUPER_GROUP` 策略，`SUPER_GROUP` 缺轻量 seq nudge 实时推送；`GroupFanoutEventListener` 逐条未合并分批且每页阻塞 `sendBatch` + 无缓存 `group_member_epoch` RPC；`createGroupChatConversations` 单事务循环 200 人执行 1,000–1,400 次串行 SQL | 500 人活跃群单分区打满；首次群聊建会话超时（>5s Dubbo timeout） | **Phase 2** |
| **P0-7** | `infra-state` / `postoffice` | `infra-state` 缺少 `commons-pool2` 依赖，导致 `application-cluster.yml` 中 `lettuce.pool.*` 配置静默失效；`RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 共用单调度线程无抖动且 20k 未分片 Lua；`DeliveryWriteFinalizer` 在 `postoffice-io` EventLoop 上直接触发 Redis 借连与同步回退，且单次投递 2 次未批处理 Redis 写 Lua（600s TTL） | 300k PCU 仅心跳即消耗 20k EVALSHA/s；EventLoop 被 Redis 抖动卡死；投递去重耗 3.5–5.8 GB 内存 | **Phase 1（依赖与 EventLoop 解耦）+ Phase 2（分片/抖动/去重降写）** |
| **P0-8** | `postoffice` / `postmaster` / `business` | 群聊发送在 `postoffice` 无 L1 缓存（100% 走 Dubbo），`business` Redis 缓存仅 2s 且无 single-flight；`ConversationPermissionServiceImpl` 无缓存致读/同步/ACK 直接打主库 `im_group_member`（12.5k+ QPS）；`ReadStateServiceImpl` 单次私聊 `READ_ACK` 执行 ~13 次同步 SQL / 4 事务 / 2 次 Dubbo RPC，重复 ACK 仍写库 | 百万 DAU 主库 CPU 与连接池瞬间打满 | **Phase 2** |
| **P0-9** | `storage-jdbc` / `distro` | 历史表（`im_message_history` / `im_message_id_mapping` / `im_message_attachment`）无分区与分片，月增 15 亿行；`JdbcMessageHistoryRepository.verifyMappingConflicts` 查询条件遗漏主键列 `sender_id`，叠加 `reWriteBatchedInserts=true` 返回 `SUCCESS_NO_INFO (-2)` 导致 100% 写入批次触发全会话索引扫描 | 写事务内产生 O(会话历史数) 慢查询；数周后单表 B-Tree 膨胀瘫痪 | **Phase 1（修 `sender_id` 索引查询）+ Phase 3（分区/分片）** |
| **P0-10** | `business` / `postman` / `storage-jdbc` | `im_control_event` 与 `im_conversation_version_log` 保留 180 天膨胀至 ~388 亿行（38+ TB）；`ControlEventDeliveryScheduler` 离线事件重试 3 次、全局 8 桶轮询上限 ~2k/s（需求 30k/s）、范围查询破坏排序且逐条 `claim`；500 人群撤回触发 64 个串行事务 + 500 次同步 Redis DEL + 500 次同步 Dubbo RPC；`JdbcStorageRetentionCleaner` 多副本无协调且预算不足 | 控制事件补偿积压不可恢复；大群撤回阻塞业务线程数秒至超时 | **Phase 2（缩短保留期/批量化/异步化）+ Phase 3（分区 DROP 清理）** |
| **P0-11** | `business` / `postmaster` / `storage-*` | `ConversationSyncServiceImpl` 重连时单用户最多串行 20 次 `countUnreadMessages` Dubbo RPC，叠加 `retries=2` 放大 3 倍；历史表写入滞后于 Redis `maxSeq` 时，`findMessagesBySeqRange` 仍返回 `coveredEndSeq = endSeq, completed = true`，导致客户端游标跃过尚未落库的消息永久丢消息 | 重连风暴压垮历史库；客户端永久静默跳消息 | **Phase 2** |
| **P0-12** | `storage-mongo` / `config` | `application-cluster.yml` 硬覆盖 `spring.mongodb.uri: ${MONGODB_URI:}` 破坏业务/历史分库 URI；Mongo `BlockIndexUtil.BLOCK_SIZE = 100` 存在 16MB BSON 风险与 ~50× 写放大，批内重复 seq 导致 `Update.set` 崩溃进 DLT；`MongoPersistenceTransactionExecutor` 缺 `TransientTransactionError` 重试；`MessageIdMappingDoc` 缺 TTL；`UserConversationRepositoryImpl.toDomain` 丢失 `unreadCount` 且吞掉全部 `BulkOperationException` | Mongo 集群模式分库失效、大消息块写失败、事务瞬态报错无重试、未读数丢失 | **Phase 1（修 `application-cluster.yml`）+ Phase 2（Mongo 仓储加固）** |

### 2.2 P1 重大缺陷（7 项）

| 编号 | 模块 | 问题摘要 | 所属阶段 |
| --- | --- | --- | --- |
| **P1-1** | `postoffice` | `TcpEnvelopeDecoder` 遇到非法魔数/版本/长度时仅跳过 1 字节并打印 WARN（64KB 垃圾包触发 65,536 次 EventLoop 循环与日志洪泛 DoS）；`WsServerHandler` 在 `HandshakeComplete` 而非 `channelActive` 注册待认证连接（慢速 HTTP/不完成升级连接可绕过连接配额与认证超时）；内部 `:5149` `authToken` 集群模式默认可为空 | **Phase 1** |
| **P1-2** | `common-core` / `infra-state` / `config` | `application-cluster.yml` 中 `cheeseim.auth.token.ttl-seconds` 为死配置项（实际属性为 `default-ttl-seconds` / `max-ttl-seconds`）；`ImTokenProperties.revocationTtlSeconds` 默认 24h 小于 `maxTtlSeconds` 7 天，导致已注销/踢线 Token 在 24h 后复活；`RedisTokenRevocationStore.check` 使用 `HGETALL` 拉取不断膨胀的 `jti:*` 字段 | **Phase 1** |
| **P1-3** | `infra-queue` / `config` | Kafka `fetch.min.bytes=4096` + `fetch.max.wait.ms=2ms` 导致空闲时约 121k/s 空 `FetchRequest` 且将微批打碎至 1–2 条；Producer `retries: 3` 无法扛过正常 1–3s 分区 Leader 切换 | **Phase 2** |
| **P1-4** | `common-core` / `infra-state` | `ConversationSeqAllocator` 在 Redis failover 期间串行 DB 扩容、异常未释放锁、3s 锁 TTL 与 ~0.5s 重试窗口错配、key TTL 1 年占内存 | **Phase 2** |
| **P1-5** | `business` / `api-server` / `storage-*` | 无界 `findAll` 与 `sync/pull`（最多 100 次串行 Dubbo + 20k 消息撞 8MB Dubbo 帧上限）、`LIKE '%...%'` 全表扫描、未转义 Mongo `.regex()` ReDoS、`OFFSET` 深分页 | **Phase 2** |
| **P1-6** | `business` / `infra-state` | Redis Big Keys（1.5MB 好友列表、200KB 会话 ID 列表、150KB 群黑名单）、无 single-flight / 负缓存 / TTL 抖动、`blacklistLocalCache.clear()` 10 万条目清空悬崖、`PostCommitCacheInvalidator` 在请求线程上执行 O(N²) 指标扫描 | **Phase 2** |
| **P1-7** | `config` / `common-core` / `storage-*` | 无读写分离、500 Dubbo 线程对应 32 Hikari 连接（15.6:1）、多副本直连 PG 约 640 连接无 PgBouncer、`NettyGatewayPushTransport` `synchronized(slot)` 阻塞 500ms 建连与过敏感节点级熔断器 | **Phase 3** |

---

## 3. 分阶段改造详细设计

---

### Phase 1：消除即刻崩溃、死锁、放大风暴与安全漏洞（目标：稳态支撑 10 万 – 20 万 DAU）

Phase 1 聚焦 7 组高危确定性缺陷，不改外部协议与数据库表结构，可独立验证并上线。

#### 1.1 `postbox` 执行器解耦、按厂商舱壁隔离与 Android OEM 路由（解决 P0-1）

- **执行器双池隔离**（`OfflinePushExecutorConfiguration`、`OfflinePushExecutorProperties`、`OfflinePushEventListener`、`OfflinePushServiceImpl`）：
  - 新增独立批量编排池 `offlinePushBatchExecutor`（默认 `core=16, max=32, queue=2000`，前缀 `offline-push-batch-`），专供 `OfflinePushEventListener.handleBatch` 并发调度单批次事件。
  - `offlinePushExecutor`（前缀 `offline-push-vendor-`，默认 `core=16, max=64, queue=4000`）专供 `OfflinePushServiceImpl` 多用户扇出与厂商派发。
  - `OfflinePushEventListener` 与 `OfflinePushServiceImpl` 不再共享同一线程池，彻底消除嵌套 `.join()` / `.get()` 自死锁。
  - 保留 `OfflinePushServiceImpl` 单次提交的 `submissionBatchTimeoutMillis` 与 `LateSettlementCallback` 语义，保证状态机与既有契约不变。
- **按厂商并发舱壁（Bulkhead）**（`OfflinePushServiceImpl`、`OfflinePushExecutorProperties`）：
  - 为每个 `PushProvider.getProviderName()` 维护独立 `Semaphore(maxConcurrencyPerVendor)`（默认 `16`，可通过 `cheeseim.push.executor.max-concurrency-per-vendor` 配置）及等待上限 `vendorPermitAcquireTimeoutMs`（默认 `200ms`）。
  - 某一厂商（如 APNs / Huawei / FCM）出现高延迟或连接池打满时，仅该厂商信号量饱和并快速返回 `RETRYABLE_FAILED`，不阻塞其余健康厂商吞吐。
- **Android OEM 厂商路由补齐**（`DeviceTokenServiceImpl`、`PushMessage`、`OfflinePushServiceImpl`）：
  - `DeviceTokenServiceImpl` 新增向后兼容重载 `saveDeviceToken(userID, platformID, deviceToken, vendor)`，在用户设备 Hash 中可选保存 `platformID` 对应的 `vendor` 元数据（独立字段 `vendor:<platformId>`，同时保留原 `<platformId> -> deviceToken` 键值，完全兼容旧读取与单测）。
  - 新增 `getUserDeviceTokenEntries(userID)` 返回 `DeviceTokenEntry(platformId, deviceToken, vendor)`；旧 `getUserDeviceTokens(userID)` 保持签名与行为不变。
  - `PushMessage` 新增 `vendor` 字段；`OfflinePushServiceImpl.selectPushProvider(platformType, vendor)` 在 `vendor` 非空时优先匹配 `provider.getProviderName().equalsIgnoreCase(vendor)` 且 `supportsPlatform` 且 `isAvailable`，`vendor` 为空时沿用原按 `supportsPlatform` 选择逻辑。

#### 1.2 `api-server` 限流修补与无状态 Token 撤销安全加固（解决 P0-2、P1-2）

- **`ApiRateLimitFilter` 路径与额度修正**：
  - `shouldNotFilter` 显式排除 `/api/server/` 前缀（S2S 管理面已有独立的 `ServerApiAuthFilter` HMAC 密钥与 IP 白名单保护，不应与 C 端匿名 IP 共享 2 req/s 限流桶）。
  - 保持默认 `trusted-proxy-hops` 可配置，同时在 `application-cluster.yml` 中暴露环境变量 `CHEESEIM_API_RATE_LIMIT_TRUSTED_PROXY_HOPS`（默认 `1`，对应集群 Ingress/LB 一跳代理）与 `CHEESEIM_API_RATE_LIMIT_AUTH_IP_REQUESTS_PER_WINDOW`（提升默认至 `60000` / 60s，防止企业 NAT / CGNAT 出口误杀，细粒度单用户配额由 `UserApiRateLimitFilter` 负责）。
- **`ImTokenProperties` TTL 守卫与死配置清理**：
  - `ImTokenProperties.revocationTtlSeconds` 默认值由 `86_400L`（24h）提升至 `604_800L`（7 天，与 `maxTtlSeconds` 一致），并增加有效下界校验 `getEffectiveRevocationTtlSeconds() = Math.max(revocationTtlSeconds, maxTtlSeconds + allowedClockSkewSeconds)`，确保已撤销 Token 绝不会在过期前复活。
  - `ImTokenAuthAutoConfiguration` 注入 `properties.getEffectiveRevocationTtlSeconds()`。
  - 修复 `application-cluster.yml` 中的死配置项 `cheeseim.auth.token.ttl-seconds`，改为真实绑定的 `default-ttl-seconds`、`max-ttl-seconds` 与 `revocation-ttl-seconds`。
- **`RedisTokenRevocationStore.check` 由 `HGETALL` 改为精准 `HMGET`**：
  - 单次 `check(userId, deviceId, jti)` 仅读取所需的 2–4 个固定字段：`banned`、`all_before`、可选 `dev:<deviceId>`、可选 `jti:<jti>`，通过 `opsForHash().multiGet(key, fields)` 以 O(1) 复杂度完成单 RTT 校验，彻底消除 `jti:*` 字段累积引发的 Big Hash 传输开销。

#### 1.3 Kafka 批量消费精准隔离与 `postman` 有界退避重投（解决 P0-3、P0-4）

- **`KafkaQueueAdapter.subscribeBatch` 单条异常隔离（解决 P0-4）**：
  - 在 `subscribeBatch` 中，先逐条反序列化并保留每条记录在原始 `records` 中的索引：单条反序列化失败立即抛出 `BatchListenerFailedException(msg, failedIndex)`，Spring Kafka `DefaultErrorHandler` 仅对该单条索引记录执行重试/转入 `.DLT`，并自动提交其之前健康记录的 offset，随后继续消费后续记录，不再连坐整批 499 条健康消息。
  - 新增 `common-core` 异常 `BatchMessageProcessingException(int failedIndex, String message, Throwable cause)`（不依赖 Spring Kafka 类型，严守模块边界），允许业务批量 listener（如 `IngressEventListener`、`OfflinePushEventListener`）精准上报批内单条毒消息下标；`KafkaQueueAdapter` 捕获后转换为 `BatchListenerFailedException(ex.getMessage(), ex.getFailedIndex())`。
  - 对于 `groupByKey=true` 的批量分组投递（`QueueListenerBeanPostProcessor`），保留每条记录在原始批中的 `batchIndex`；某一组失败时携带该组首条记录的 `batchIndex`，避免先前已成功分组被整体送入 DLT。
- **`DeliveryEventListener.requeuePartialFailures` 有界重试与退避截断（解决 P0-3）**：
  - 引入内部重试计数属性 `_cheeseim_delivery_retry_count`（存入 `Message.attributes`，不改变 Protobuf wire schema；已由 `INTERNAL_ATTRIBUTE_PREFIX` 在对外推送与客户端透传路径过滤）。
  - 每次局部失败重投前递增重试计数：
    - 超过上限 `maxPartialRequeueAttempts`（默认 `3`，可配置）的失败消息**停止重投**，根据消息配置转为 `OfflinePushTriggerReason.NODE_DELIVERY_FAILED` 触发离线推送或记录丢弃指标 `ImMetrics.deliveryPartialRequeueExhausted()`，彻底终止无限循环风暴。
    - 允许重投的子集在发送前执行有界指数退避（如 `min(50ms * 2^(attempt-1), 400ms)`）或直接回退至容器级有限重试/DLT，避免毫秒级自激放大。

#### 1.4 `postoffice` 安全防 DoS、跨节点踢线并发化与 EventLoop 解耦（解决 P0-5、P0-7、P1-1）

- **`TcpEnvelopeDecoder` 非法帧立即断开（解决 P1-1）**：
  - 遇到非法 `magic`、不支持的 `version` 或越界 `dataLength` 时，记录限频/精简日志、丢弃剩余可读字节（`in.skipBytes(in.readableBytes())`）并立即 `ctx.close()`，彻底阻断 1 字节步进重同步的 EventLoop CPU/日志 DoS。
- **`WsServerHandler` 提前在 `channelActive` 纳入连接配额与认证超时（解决 P1-1）**：
  - 在 `channelActive` 阶段即创建 `PENDING` 连接、调用 `connectionManager.registerPendingConnection(connection)` 并启动 `scheduleAuthTimeoutCheck(ctx, connection)`；若连接配额已满直接关闭。
  - 在 `HandshakeComplete` 阶段补填 `User-Agent` 等握手元数据（若连接尚未注册则兜底注册），封堵慢速 HTTP 升级占满 FD 的漏洞。
- **`GatewayPushServer` 多线程 `controlExecutor` 与集群强鉴权守卫（解决 P0-5、P1-1）**：
  - `GatewayPushServerProperties` 新增 `controlWorkerThreads`（默认 `Math.max(4, Runtime.getRuntime().availableProcessors())`）与 `requireAuthToken`（`application-cluster.yml` 默认 `true`）。
  - `GatewayPushServer.controlExecutor` 由单线程升级为有界多线程池（`ThreadPoolExecutor(controlThreads, controlThreads, ...)`），消除跨节点踢线单线程排队。
  - 启动时若 `requireAuthToken=true` 且 `authToken` 为空，fail-fast 拒绝启动，防止集群 `:5149` 内部端口无鉴权暴露。
- **`ConnectionManager` 跨节点踢线并发化与异步派发（解决 P0-5）**：
  - `NodeCommandPublisher` 新增 `publishKickoffAsync(gatewayNode, command)`（底层复用 `AsyncGatewayPushTransport.pushKickoffAsync` 若可用，否则在独立踢线执行池执行），并在 `ConnectionManager.dispatchEvictedConnections` 中支持多 victim 并发派发与有界超时汇总，大幅压缩 `AUTH` 路径在 `postoffice-business` 线程的阻塞时长。
- **`DeliveryWriteFinalizer` 将 Redis 去重提交彻底移出 `postoffice-io` EventLoop（解决 P0-7）**：
  - `writeFuture.addListener` 回调不再在 Netty EventLoop 上直接调用 `connectionManager.commitDeliveryAsync` / `abortDeliveryAsync`（避免 `redisTemplate.execute` 借连接池阻塞或同步回退卡死 I/O 线程），统一投递至专用有界池 `executor` 执行异步/同步提交。
- **`infra-state` 补齐 `commons-pool2` 依赖（解决 P0-7）**：
  - 在 `server/infra/infra-state/build.gradle` 中声明 `implementation 'org.apache.commons:commons-pool2'`，使 `application-cluster.yml` 中 `spring.data.redis.lettuce.pool.*` 真正生效。

#### 1.5 `storage-jdbc` 主键索引修复与 `application-cluster.yml` 分库修补（解决 P0-9、P0-12）

- **`JdbcMessageHistoryRepository.verifyMappingConflicts` 补齐 `sender_id` 主键列（解决 P0-9）**：
  - 表 `im_message_id_mapping` 主键为 `(conversation_id, sender_id, client_msg_id)`。
  - `verifyMappingConflicts` 按 `(conversation_id, sender_id)` 分组后以 `CONVERSATION_ID.eq(conv).and(SENDER_ID.eq(sender)).and(CLIENT_MSG_ID.in(chunk))` 走完整复合主键索引精确点查，消除全会话索引扫描。
- **`application-cluster.yml` 解除对拆分 Mongo URI 的硬覆盖（解决 P0-12）**：
  - 移除或条件化顶层硬覆盖的 `spring.mongodb.uri: ${MONGODB_URI:}` 冲突问题：在保留统一默认 `MONGODB_URI` 兼容性的同时，仅在显式配置或回退时生效，确保 `application-business.yml` / `application-postmaster.yml` 的 `BUSINESS_MONGODB_URI` / `POSTMASTER_MONGODB_URI` 拆分部署不被空值覆盖。

---

### Phase 2：热路径缓存、大群扇出与写放大治理（目标：稳态支撑 50 万 DAU）

#### 2.1 权限与群成员多级缓存（解决 P0-8、P1-6）
- **L1 Caffeine 缓存 + Single-Flight + 负缓存 + TTL 抖动**：
  - `postoffice` 群发权限校验（`LocalMessageSendService`）与 `business` 读/同步/ACK 权限校验（`ConversationPermissionServiceImpl`）统一接入 Caffeine L1 缓存（TTL 10–30s + ±20% 随机抖动，最大 200k 条目，通过现有群成员变更 / 禁言 / 踢群事件触发版本号或广播失效）。
  - `business` Redis L2 缓存由 2s 提升至 30–60s，接入进程内 `ConcurrentHashMap<String, CompletableFuture<?>>` single-flight 合并击穿查询。
  - `im_group_member` 成员关系校验由拉取全量列表改为按 `(group_id, user_id)` 精准点查 + 轻量 `member_epoch` 校验，消除 1.5MB 好友列表 / 200KB 会话 ID 列表等 Redis Big Keys（改用分片 Hash 或 ZSet 分页）。
  - 修复 `blacklistLocalCache.clear()` 10 万条全清空悬崖，改用 Caffeine W-TinyLFU 自动驱逐；将 `PostCommitCacheInvalidator` 指标统计移至独立低频定时任务，消除请求线程 O(N²) 扫描。

#### 2.2 异步与聚合化的 `READ_ACK` / `DELIVERY_ACK`（解决 P0-8）
- `ReadStateServiceImpl` 对幂等重复 ACK（`!state.changed()`）直接短路返回，不写版本日志、不发控制事件、不调 Dubbo。
- 高频已读水位更新先落 Redis 原子 `MAX` 水位 + 异步批量刷库（微批合并 100ms–500ms），将单次私聊 `READ_ACK` 由 ~13 SQL / 4 TX 压降至 0 同步 DB 写 + 1 次异步合批。
- 取消每次部分已读触发的全表 `countUnreadMessages` 查询，改为基于 `maxSeq - readSeq` 估算并仅在存在撤回/过滤掩码时按需修正。

#### 2.3 `NORMAL_GROUP` 阈值管控与 `SUPER_GROUP` 轻量 Nudge（解决 P0-6）
- `GroupMembershipCommandServiceImpl` 强制 `NORMAL_GROUP` 成员上限（如 500 人），超过自动升级或强制建为 `SUPER_GROUP`（读扩散）。
- `GroupFanoutEventListener` 按 `groupId` 合批处理同一分区内的群消息，缓存 `group_member_epoch`（L1 5s），批量 `sendAsync` 管道化写入 `DELIVERY` Topic，单页不再阻塞等待 `linger-ms`。
- `ConversationSettingsMutationService.createGroupChatConversations` 改为单条批量 `INSERT ... ON CONFLICT DO NOTHING`（复用 `JooqCrudSupport.upsertBatch` / `insertIgnore`），200 人建会话由 1,000–1,400 次串行 SQL 压降至 ≤ 3 条批 SQL。
- 为 `SUPER_GROUP` 补齐轻量 `SEQ_NUDGE`（仅携带 `conversationId + maxSeq`，合并节流 1s/群）在线推送能力，客户端收到 nudge 后按需增量拉取，兼顾实时性与 O(1) 写扩散成本。

#### 2.4 控制事件瘦身、历史读一致与重连同步保护（解决 P0-10、P0-11、P1-3、P1-4、P1-5）
- **控制事件与版本日志治理**：
  - `im_control_event` 仅保留在线补偿短周期（7 天，离线设备上线直接走 `sync` 游标拉取，不重试离线投递 3 次）；`im_conversation_version_log` 保留 30 天（超期客户端走全量快照同步）。
  - 群撤回由 64 串行事务 + 500 同步 Redis DEL + 500 同步 Dubbo RPC 改为单条群级 `mutation_overlay` 写 + 异步批删缓存 + 经 `GROUP_FANOUT` 异步投递撤回通知。
  - `ControlEventDeliveryScheduler` 解除 8 桶全局硬限，按分片游标批量 `claim`（`LIMIT 200`）与并发派发。
- **历史读后写一致性（消除静默跳消息）**：
  - 维护每个会话的 `durableSeq`（已持久化最大连续 seq，或结合短 TTL 热消息缓存）：当 `findMessagesBySeqRange(startSeq, endSeq)` 请求的 `endSeq > durableSeq` 时，仅返回 `coveredEndSeq = Math.min(endSeq, durableSeq), completed = (endSeq <= durableSeq)`，确保客户端在历史写滞后时回退重试拉取，绝不越过未落库消息。
- **重连同步与防放大**：
  - `ConversationSyncServiceImpl` 将 20 次串行 `countUnreadMessages` 合并为单次批量 RPC，且关闭该查询接口的 Dubbo 自动重试（`retries=0`）并做并发度限流。
  - 为 `sync/pull`、`findAll` 增加硬上限与游标分页（替代 `OFFSET`）；移除核心表 `LIKE '%...%'` 与未转义正则查询。
- **Kafka 批消费调优与 `ConversationSeqAllocator` 容灾**：
  - `KafkaQueueAdapter` 根据吞吐调整 `fetch.min.bytes` 与 `fetch.max.wait.ms`（10–20ms），Producer `retries` 提升至 `Integer.MAX_VALUE` 并配置 `delivery.timeout.ms=30000`。
  - `ConversationSeqAllocator` 缩短默认 key TTL（如 7–30 天）、修正异常路径锁释放与锁续约/重试退避匹配，Redis 故障切换期间对同会话扩容加进程内合并锁防止 DB 惊群。
- **Mongo 仓储加固（解决 P0-12）**：
  - 缩小 `BlockIndexUtil.BLOCK_SIZE`（默认 20–25，并增加单文档字节上限保护）；写入前按 `seq` 去重防止 `Update.set` 冲突；为 `MongoPersistenceTransactionExecutor` 增加 `TransientTransactionError` / `UnknownTransactionCommitResult` 有界重试；补齐 `MessageIdMappingDoc` TTL 索引；修复 `UserConversationRepositoryImpl.toDomain` 丢失 `unreadCount` 及精细化处理 `BulkOperationException`。

---

### Phase 3：水平存储扩展与基础设施拓扑升级（目标：稳态支撑 100 万+ DAU）

#### 3.1 历史表按时间/哈希分区与冷热归档（解决 P0-9、P0-10）
- **PostgreSQL / MySQL 历史表声明式分区**：
  - `im_message_history`、`im_message_id_mapping`、`im_message_attachment` 按 `send_time`（月/周 Range）+ `conversation_id`（Hash 子分区或分库）拆分；过保留期数据由 `DROP PARTITION` 瞬时清理，替代逐行 `DELETE`（消除 `VACUUM` 膨胀与 WAL 风暴）。
  - `im_control_event`、`im_conversation_version_log` 同样按天/周 Range 分区，清理切换为 `DROP PARTITION`。
- **物理分库路由与冷热分层**：
  - 按 `hash(conversation_id) % N` 将历史库水平拆分至 4–8 个分片实例（PostgreSQL Citus / ShardingSphere / 应用层路由 DataSource）；超过 90 天冷历史归档至对象存储（Parquet / S3）供按需检索。

#### 3.2 读写分离、连接池收敛与传输层弹性（解决 P1-7）
- **PgBouncer + 读写分离**：
  - 业务库与历史库前统一部署 PgBouncer（Transaction Pooling 模式），每业务 Pod Hikari 连接池收敛至 16–24，Dubbo 业务线程数与 DB 连接池比例收敛至 ≤ 4:1。
  - 只读同步、未读统计、历史回溯路由至只读副本（Read Replica）。
- **心跳/路由续期分片与去重降写（解决 P0-7）**：
  - `RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 拆分为多工作线程 + 批次切分（每批 ≤ 500 key）+ ±15% 随机抖动，并将心跳续期周期与路由 TTL 解耦优化，降低闲置 Redis EVALSHA QPS 70% 以上。
  - `RedisDeliveryDedupStore` 将 `claim + commit` 两次写入优化为按设备会话级轻量本地 LRU + 缩短 Redis 兜底 TTL（60–120s），降低 Redis 内存占用 80%。
- **`NettyGatewayPushTransport` 无锁建连与分级熔断（解决 P1-7）**：
  - 消除 `synchronized(slot)` 持锁等待 500ms TCP 建连，改用 CAS `AtomicReference<CompletableFuture<Channel>>` 异步建连合并。
  - 熔断器由连续失败硬阈值升级为滑动时间窗错误率熔断 + 半开探针，避免单连接抖动误杀整节点流量。

---

## 4. 实施状态追踪账本

| 阶段 | 任务项 | 对应缺陷 | 状态 | 说明 |
| --- | --- | --- | --- | --- |
| **Phase 1** | `postbox` 双池隔离 + 按厂商舱壁 + Android OEM 厂商路由 | P0-1 | 已完成 | `OfflinePushExecutorConfiguration` / `OfflinePushEventListener` / `OfflinePushServiceImpl` / `DeviceTokenServiceImpl` |
| **Phase 1** | `api-server` `/api/server/**` 限流放行 + `ImTokenProperties` TTL 守卫 + `RedisTokenRevocationStore` `HMGET` | P0-2, P1-2 | 已完成 | `ApiRateLimitFilter` / `ImTokenProperties` / `RedisTokenRevocationStore` / `application-cluster.yml` |
| **Phase 1** | `KafkaQueueAdapter` 单条 `BatchListenerFailedException` 隔离 + `DeliveryEventListener` 有界退避重投 | P0-3, P0-4 | 已完成 | `BatchMessageProcessingException` / `KafkaQueueAdapter` / `QueueListenerBeanPostProcessor` / `IngressEventListener` / `OfflinePushEventListener` / `DeliveryEventListener` |
| **Phase 1** | `postoffice` 解码器防 DoS + WS 提前注册 + `:5149` 多线程控制池与强鉴权 + 踢线并发化 + `DeliveryWriteFinalizer` 脱离 EventLoop + `commons-pool2` | P0-5, P0-7, P1-1 | 已完成 | `TcpEnvelopeDecoder` / `WsServerHandler` / `GatewayPushServer` / `ConnectionManager` / `DeliveryWriteFinalizer` / `infra-state` |
| **Phase 1** | `JdbcMessageHistoryRepository.verifyMappingConflicts` 补齐 `sender_id` + `application-cluster.yml` 分库 URI 修复 | P0-9, P0-12 | 已完成 | `JdbcMessageHistoryRepository` / `application-cluster.yml` / `application-{business,postmaster,postbox}.yml` |
| **Phase 2** | 权限 L1/L2 缓存 + single-flight + 局部驱逐 + `PostCommitCacheInvalidator` O(1) 指标 | P0-8, P1-6 | 已完成 | `LocalMessageSendService` / `GroupPermissionMetadataCache` / `FriendRelationServiceImpl` / `PostCommitCacheInvalidator` |
| **Phase 2** | `NORMAL_GROUP` 500 人自动升 `SUPER_GROUP` + 群成员页不可变快照缓存 + `publishForTargets` 合并批投 + 批量幂等建群会话 | P0-6 | 已完成 | `GroupMembershipCommandServiceImpl` / `GroupFanoutEventListener` / `MessageProducer` / `ConversationSettingsMutationService` / `UserConversationRepository` |
| **Phase 2** | 历史 `durableSeq` 读后写一致性 + `sync/pull` 有界防放大 + `READ_ADVANCED` 7 天保留 + Mongo Regex 转义 | P0-10, P0-11, P1-5 | 已完成 | `ConversationStateStore` / `BlockHistoryPersistenceService` / `HistoryQueryService` / `ConversationSyncServiceImpl` / `ReadStateServiceImpl` / `storage-mongo` |
| **Phase 2** | Mongo 事务瞬态重试 / 批内 seq 去重 / `message_id_mapping` 90 天 TTL / `unreadCount` 补齐 + Kafka 批间隔与重试调优 + `ConversationSeqAllocator` 异常立即释放锁与 30 天 TTL | P0-12, P1-3, P1-4 | 已完成 | `MongoPersistenceTransactionExecutor` / `MongoMessageHistoryRepository` / `MessageIdMappingDoc` / `UserConversationRepositoryImpl` / `ConversationSeqAllocator` / `application-cluster.yml` |
| **Phase 2** | 群撤回批写 outbox + 批删热未读 + 批量合并在线通知 + 大群异步派发 + 控制事件 7 天保留 + 清理索引对齐 + 调度器 16 桶并发与原子锁释放 | P0-10 | 已完成 | `MessageMutationServiceImpl` / `ControlNotificationDispatcherImpl` / `ControlEventDeliveryScheduler` / `ConversationControlEventRepository` / `JdbcStorageRetentionCleaner` |
| **Phase 2** | `ReadStateServiceImpl` 异步合批 `DELIVERED` 回写 + `DeliveryNotificationBatchDispatcher` 批量派发 + 版本日志 30 天保留 + 离线控制事件首轮快跳过与整桶合批 + JDBC 清理多副本租约锁与公平分表预算 + 冷未读批量 RPC + `findAll` 5000 上限 | P0-8, P0-10, P0-11, P1-5 | 已完成 | `ReadStateServiceImpl` / `DeliveryNotificationBatchDispatcher` / `ControlEventDeliveryScheduler` / `DistributedLeaseLock` / `JdbcStorageRetentionScheduler` / `ConversationSyncServiceImpl` / `HistoryQueryService` / `UserConversationRepository` |
| **Phase 2 (后续)** | `SUPER_GROUP` 轻量 `SEQ_NUDGE`（需跨端扩展 `.proto`）+ 完整异步 `READ_ACK` 聚合与 Big Key 分片化 | P0-6, P0-8, P1-6 | 待排期 | 涉及跨端线协议（`message_protocol.proto`）扩展或大范围 Redis 数据结构迁移，需协议评审后排期 |
| **Phase 3** | 心跳/租约续期分片（≤500）与确定性抖动 + `RedisDeliveryDedupStore` L1 终态短路与 120s TTL | P0-7 | 已完成 | `RouteHeartbeatBuffer` / `LoginLeaseHeartbeatBuffer` / `RedisDeliveryDedupStore` / `application-cluster.yml` |
| **Phase 3** | `NettyGatewayPushTransport` 无锁 CAS 异步建连合并 + 调度池与 Dubbo 线程比收敛 | P1-7 | 已完成 | `NettyGatewayPushTransport` / `application-cluster.yml` |
| **Phase 3** | PG/MySQL 32 路声明式分区 DDL 与 PgBouncer Transaction Pooling 生产模板 | P0-9, P0-10, P1-7 | 已完成 | `distro/postgres/schema-history-partitioned.sql` / `distro/mysql/schema-history-partitioned.sql` / `distro/postgres/pgbouncer.ini` |
| **可靠性与集群加固** | 多 Pod 实例 ID 熵、Kafka 批消费前缀提交与 `NonRetryableQueueFailure` 直达 DLT、`SmartLifecycle` 优雅启停、单调 `durableSeq` 与 `CROSSSLOT` 修复、解散群权限强校验、免打扰离线推送过滤、Mongo 分片键与 `avatarUrl` 字段对齐、`NettyGatewayPushTransport` 连接帧绑定/背压分包/心跳保活、异步踢线与 `[-8%, 0%]` 会话抖动、离线推送厂商超时/坏 Token 清理/`AMBIGUOUS` 冷却、JDBC 批量冲突校验与 `insertIgnore`、Helm JVM/HPA 与 Mongo/PG 运维脚本对齐 | P0-1..P0-12, P1-1..P1-7 | 已完成 | `IdGenerator` / `KafkaQueueAdapter` / `QueueListenerBeanPostProcessor` / `IngressEventListener` / `HistoryEventListener` / `RedisConversationStateStore` / `GroupMessageSendPermissionServiceImpl` / `NettyGatewayPushTransport` / `ConnectionManager` / `postbox` / `storage-jdbc` / `storage-mongo` / `api-server` / `distro/{helm,mongo,postgres}` |
| **Phase 3 (基础设施落地)** | 物理分库（Citus/应用路由）+ 只读副本读写分离 + 90 天冷历史对象存储归档 | P0-9, P1-7 | 待部署 | 随生产基础设施集群拓扑与冷存储服务接入落地 |

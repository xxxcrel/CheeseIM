# postman/ARCH.md — 投递与离线推送事实快照

> 在线投递执行 + 离线厂商推送（APNs/FCM/Huawei/Xiaomi/JPush）。
> 跨节点在线投递 P0-1 代码路径已接通；长压/chaos 验证和剩余多副本一致性待办见 `server/docs/architecture/ASSESSMENT.md`。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `DeliveryEventListener` | `listener/DeliveryEventListener.java` | 消费 `TopicNames.DELIVERY`，优先通过 `DirectRedisOnlineRouteReader` 直读 Redis 路由（无 Redis 回退 Dubbo），开启直连推流时优先经 `NettyGatewayPushTransport` 直推目标网关，不可达/非确定失败回退节点队列与强结果补偿 |
| `NettyGatewayPushTransport` | `push/NettyGatewayPushTransport.java` | 按 `gatewayNode` 维护持久多路复用 Netty TCP 连接、端点 TTL 缓存与节点断路器；读取 `gateway:push:node:{nodeId}` |
| `DirectRedisOnlineRouteReader` | `route/DirectRedisOnlineRouteReader.java` | 只读 `online:user:v2:{userId}` Redis HASH，消除 `postman → postoffice` 查路由 Dubbo 跳数 |
| `NodeDeliveryOutcomeListener` | `listener/NodeDeliveryOutcomeListener.java` | 幂等聚合各 postoffice 节点真实投递终态 |
| `RedisNodeDeliveryPendingStore` | `state/RedisNodeDeliveryPendingStore.java` | 保存用户级 attempt、冻结节点和超时索引；转 `DELIVERED`/`PUBLISHED` 终态时立即 `HDEL event` 并缩短为默认 600s 短 TTL |
| `NodeDeliveryTimeoutScheduler` | `task/NodeDeliveryTimeoutScheduler.java` | 超时 attempt 的离线补偿与发布租约恢复 |
| `OfflinePushEventListener` | `listener/OfflinePushEventListener.java:24` | 消费 `TopicNames.OFFLINE_PUSH`，调用厂商推送 |
| `OnlineDispatcherImpl` | **在 postoffice**（`postoffice/api/OnlineDispatcherImpl.java:67`） | Dubbo 投递执行 |
| `OfflinePushServiceImpl` | `service/impl/OfflinePushServiceImpl.java:58` | 多厂商推送 fan-out 编排 |
| `MessagePushServiceImpl` | `service/impl/MessagePushServiceImpl.java:31` | 推送尝试记录 + 投递状态记录 |
| `PushDecisionService` | `service/PushDecisionService.java:13` | 推送决策（依赖 `DeliveryState` 与 attempt 记录） |
| `ControlEventDeliveryScheduler` | `task/ControlEventDeliveryScheduler.java` | claim `conversation_control_event` 后补偿在线控制通知；不触发离线推送 |
| `provider/*` | `provider/` | 5 个厂商真实实现 |

## 2. 在线投递链路（**P0-1 已修复 2026-07-07**）

`DeliveryEventListener.deliverToUser`：
1. 优先通过 `DirectRedisOnlineRouteReader.findByUser(userId)` 直读 Redis 在线路由（含真实 `gatewayNode`），无 Redis 时回退 `onlineRouteQueryService.findByUser(userId)`
2. 按 `gatewayNode` 分组路由
3. 对每个节点：
   - 如果 `NodeDeliveryService` 可用且 gatewayNode 非空 → 原子写入 `NodeQueueMessage(DELIVERY)` envelope 到
     `delivery:node:{gatewayNode}` ready LIST；队列有 100,000 条上限与 24 小时空闲 TTL
   - 否则降级为直接 Dubbo 调用（all-in-one / gatewayNode 为空的历史数据）
4. 目标 postoffice 节点的 `NodeDeliveryPoller` 通过 `CLAIM_BATCH`（控制优先队列优先）批量搬到 processing 后按用户分片多 worker 并发投递；成功 ACK，
   失败原子重入原队列，重启恢复 processing，超过 5 次进入 dead-letter LIST
5. v1 路由由 postoffice 发布 `DELIVERY_OUTCOME`；postman 按用户 attempt 聚合，任一节点成功即 `HDEL event` 缩短为 600s 终态占位并结束，
   全部失败或默认 90 秒超时才发布离线事件

滚动升级期间只有 `RouteSnapshot.deliveryOutcomeVersion >= 1` 的节点进入强结果聚合；旧路由保留入队成功语义。
attempt 与 64 分片 deadline ZSET 同槽，离线事件通过 30 秒发布租约实现 broker ACK 后完成，崩溃可恢复。

✅ 跨节点在线投递已修复：postman 按路由表中的真实节点 ID 精准投递，不再依赖 Dubbo 随机 LB。

## 3. 群投递（**已闭环 2026-07-06**，P0-2 修复项）

postmaster ingress 编排按 `GroupTypeEnum` 分流；当前普通群扩散由独立 `GroupFanoutEventListener` worker 执行：

- NORMAL_GROUP → 发布 `GROUP_FANOUT` 紧凑任务；worker 按 membershipVersion 从成员 epoch keyset 分页、切片并通过 `publishForTargets` 发布成员级 keyed DeliveryEvent
- SUPER_GROUP → 读扩散：仅持久化，客户端按 seq 拉取

重试的 seq 稳定性来自 ingress inbox 的 claim/bind/complete，而非吞异常；批次 sample sender 的未读处理仍有缺口，见最新审查账本。

postman `DeliveryEventListener.resolveTargets` 已**移除** `ChatType.GROUP` 跳过分支：写扩散后每条 DeliveryEvent 已带 `receiverId`，直接按 `receiverId` 投递即可。详见 `postmaster/ARCH.md` §5。

## 4. 投递去重

postoffice 的 `OnlineDispatcherImpl` 经 `DeliveryDedupStore` 执行 claim/commit/abort，只有 ChannelFuture 成功才提交；
生产 `RedisDeliveryDedupStore` 使用单 key Lua 与 TTL，失败释放、超时恢复。不能把旧 SET NX 受理直接解释为已投递。

`MessagePushServiceImpl` 通过 `PushStateStore`（生产实现 `RedisPushStateStore`）在单 key Redis HASH（`cheese_im:push_state:{serverMsgId}`）内维护用户级推送租约状态机（`CLAIMED` / `RETRYABLE_FAILED` / `AMBIGUOUS` / `SUCCEEDED` / `SKIPPED` / `TERMINAL_FAILED` / `CANCELLED`）与 `DeliveryState`：

- `claimPush` 原子拒绝 `ONLINE_CONFIRMED` / `READ` / `SUCCEEDED` / `SKIPPED` / `CANCELLED` / `TERMINAL_FAILED` 以及仍在租约期内的 `CLAIMED` / `AMBIGUOUS`；对 `RETRYABLE_FAILED` 及租约到期的 `CLAIMED` / `AMBIGUOUS` 在未达 `max-attempts`（默认 3，可配 `cheeseim.push-state.max-attempts`）时递增重试计数并签发新 `ownerToken` 与新租约（默认 30s，可配 `cheeseim.push-state.lease-ms`），达到上限时原子收敛为 `TERMINAL_FAILED` + `DeliveryState.FAILED_FINAL`。
- 所有提交均按 `ownerToken` 围栏校验，旧租约晚到结果无法覆盖新租约；模糊发送结果（厂商调用中超时或读超时）进入 `AMBIGUOUS` 并保留原租约与去重字段而不删除，租约期内若原调用晚成功则收敛为 `SUCCEEDED`。
- `OfflinePushEventListener` 仅对成功或业务抑制结果正常返回，对可重试失败、模糊结果与最终失败显式抛出 `OfflinePushDeliveryException` 交由 `QueueAdapter` 重试或路由至 `OFFLINE_PUSH.DLT`；普通离线事件每次重试前复检在线路由，重新上线或收到 `ONLINE_CONFIRMED` / `READ` 不再触发厂商推送。
- 规范身份透传：`OfflinePushEventFactory` → `OfflinePushEvent` → `OfflinePushReq` → `Message` → `PushMessage` → `PushPayloadFields` 全链路保留规范 `conversationId`（`s:/g:/n:/ng:`）、`seq` 与群组 ID（`g:`/`ng:`），5 家厂商负载同时输出规范键名（`conversationId`/`seq`/`groupId`/`messageId`/`senderId`/`conversationType`）与兼容旧键名（`conversationID`/`messageID`/`senderID`），不再拼装 `single_` 或 `group_null`，并过滤内部 `_cheeseim_*` 控制属性。状态默认保留 24 小时，可用 `CHEESEIM_PUSH_STATE_TTL_SECONDS` 调整，并兼容升级前旧 `createdAt|0` / `createdAt|1` 字段格式。

## 5. 离线推送 5 厂商

每个 provider 真实 SDK 调用，`enabled:false` 默认，`@ConditionalOnProperty` 装配：

| Provider | 文件 | SDK |
| --- | --- | --- |
| APNs | `provider/APNsPushProvider.java:36` | pushy，同步 `sendNotification().get()` |
| FCM | `provider/FCMPushProvider.java` | Firebase Admin |
| Huawei | `provider/HuaweiPushProvider.java` | HuaweiPush SDK |
| Xiaomi | `provider/XiaomiPushProvider.java` | MiPush SDK |
| JPush | `provider/JPushPushProvider.java:104` | `jpushClient.sendPush(payload)` |

`OfflinePushServiceImpl.selectPushProvider`（line 284）按优先级 O(n) 选择可用 provider。

## 6. 离线推送 fan-out

- `OfflinePushServiceImpl` 使用独立 `offlinePushExecutor`：默认 core 8、max 32、有界队列 2,000，拒绝策略为 Abort；禁止使用 common ForkJoinPool
- 目标用户按默认 500 人分批提交并等待，限制在途 futures 数量；线程池过载时该用户明确返回“服务繁忙”，不静默丢任务
- 线程数、队列容量和提交批次均可通过 `CHEESEIM_PUSH_EXECUTOR_*` 调整
- 日推送计数通过 `PushStateStore.claimDailyQuota` 的 Redis Lua 在发送前原子预占，按用户/自然日计数并在次日自动过期；厂商全部失败时归还配额，多副本不会越过上限

## 7. Kafka 序列化绕过 QueueAdapter（**已修复 2026-07-07**，P0-6）

旧：`DeliveryEventListener.emitOfflinePushIfNeeded` 直连 `kafkaTemplate.send` 旁路 `QueueAdapter`，切回 Chronicle 队列模式时离线推送失效。
新：经 `OfflinePushEventProducer`（postman 模块新增）通过 `QueueAdapter.send(OFFLINE_PUSH, userId, bytes)` 投递，Chronicle / Kafka 两种 `cheeseim.queue.type` 后端共用 payload 与消费契约。Kafka 另提供 broker ACK、事务 batch 和 DLT；Chronicle 为单机路径，不把两者的可靠性语义视为完全相同。

`QueueAdapter` 抽象层同时修复端到端不兼容（ASSESSMENT P1-6 根因）：

- `KafkaQueueAdapter.subscribe` 的反序列化路径**对齐 `ChronicleQueueAdapter.deserialize`**：`byte[]` 透传、`Message`/`HistoryEvent`/`OfflinePushEvent` 走 protobuf 原生解析，其它类型才走 Jackson 兜底。原 Jackson `readValue(String, payloadType)` 对 protobuf 字节就是错的，故以字节级 template + 反序列化原生 protobuf 取代。
- `KafkaQueueConfiguration` 仅提供 `byteKafkaTemplate()`（`ByteArraySerializer`），由 `QueueAutoConfigurer.kafkaQueueAdapter` 注入；不再保留未接入的对象/String Kafka 模板或 `@EnableKafka` 监听路径，防止绕过 `QueueAdapter` 形成第二条消息通道。

消费端 `OfflinePushEventListener.onMessage(byte[])` 仍是 protobuf 字节直收 → `ProtoOfflinePushEventMapper.parse(byte[])`，路径不变。

## 8. 配置

`application-postman.yml` 导入 `module-postman.yml`：
- 5 厂商开关全部 `enabled:false`
- `max-retry=3`、`max-daily-push-count=100`
- 定时任务清理 `scheduled-tasks interval=6h`
- 稳定 consumer group：`push-delivery`、`push-offline`、`postman-delivery-outcome`；
  并发分别由 `cheeseim.queue.listeners.<group>.concurrency` 配置
- 所有厂商配置统一在 `cheeseim.push.*`，由 `CHEESEIM_PUSH_*` 环境变量注入
- actuator + Prometheus
- 控制事件补偿：`cheeseim.control-event.delivery`，默认每秒扫描、每次 100 条、30 秒 claim lease、最多 3 次在线投递；连续空扫描按 `1→2→4→7` 周期指数退避跳过（最高 8× 间隔），发现事件立即恢复；repository 按 64 个 cursor shard 轮转扫描 PENDING / 租约过期 CLAIMED，使用与查询顺序对齐的复合索引，避免 DELIVERED backlog 参与全局排序；scheduler 对候选 eventId 再去重。超出次数的离线补齐交由客户端 control-events cursor 拉取。
- 节点结果补偿：`cheeseim.delivery.outcome.deadline-ms` 默认 90000（下限 75000）；
  `timeout-scan-interval-ms` 默认 1000，`timeout-scan-batch` 默认每 shard 100。

## 9. 改动评估 checklist

- [ ] 改在线 dispatch 必须同步 postoffice `OnlineDispatcherImpl`
- [ ] 加新推送厂商继承 `PushProvider` 接口，加 `enabled` 开关
- [ ] 改 `OfflinePushEvent` 结构需同步 `IngressEventListener` 发布侧
- [ ] 加跨节点去重 key 必须上 Redis，禁止本地 Set/Map

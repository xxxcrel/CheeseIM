# CheeseIM 下一阶段瓶颈优化设计方案（Phase 6）

> **基线依据**：Phase 1–4 改造（提交 `8c1d84e2`..`1587fa69`）完成后的 WSL2 1w TCP 实测与 Prometheus 埋点数据。  
> **目标**：打通当前单 `postmaster` 实例 `~950 msg/s` 的下游吞吐天花板，压低 `2,000+ msg/s` 接入长尾延迟，消除高并发直推 `fallback`，为多节点 `5w–10w` 压测与百万级生产集群提供线性扩展能力。

---

## 一、实测瓶颈画像（Phase 1–4 后）

在 WSL2 同机（20 核 / 15 GiB，Kafka 32/16 分区，Mongo 37 索引）执行 1w TCP 压测（`microservices-T2-20261211-140540` 与 `microservices-T3-20261211-140726`）后，已确认：

- **正确性与隔离**：T2（30,000/30,000）与 T3（224,925/224,925）零协议错、零重复、Mongo 最终 100% 守恒；独立停止 `postbox` 期间在线投递零波动。
- **剩余 3 类定量瓶颈**：

| 优先级 | 瓶颈位置 | 实测现象（T3 1w 连接，500→2,000 msg/s） | Prometheus / 代码根因 |
| --- | --- | --- | --- |
| **P0** | `postmaster-ingress` 逐组串行提交 | 单 `postmaster` 实例 CPU 仅 `118%`（1.18 核），下游稳态吞吐封顶 `~900–960 msg/s`（排空峰值 `1,078/s`） | 8 条消费线程总耗时 `2,093s`（接近 100% I/O 等待）：<br>1. `HISTORY` 逐组同步发布 130,116 次，累计 `341.1s`（均值 `2.62ms`）；<br>2. `DELIVERY` 逐组同步发布 130,115 次，累计 `347.8s`（均值 `2.67ms`）；<br>3. 逐会话 6 次串行 Redis 往返（`allocateBatch` / `bindSequences` / `advanceUserMaxSeq`×2 / `setConversationMaxSeq` / `completeBatch`），累计 `~1,400s`（占比 **67%**）。 |
| **P1** | `postoffice` 接入热路径同步权限 RPC 与冷会话竞争 | 2,000 msg/s 下 100% 受理零报错，但 `brokerAckLatency` P50=`35ms` / P99=`1,495ms`；冷启动首次 T2 前 30s 出现 `935ms` 抖动 | 1. `MessageSendPipeline.prepareSend` 在 `BusinessMessageExecutor` 分片线程同步执行 `MessageSendPermissionService.check`（Dubbo RPC）与 2 次 Redis Lua；<br>2. 冷会话首次 `seq=1` 调用 `business.createSingleChatConversation`，与发送权限校验争抢 `business` 同一 Dubbo 线程池与 Mongo 连接。 |
| **P1** | `postman → postoffice` 单连接直推与 JSON 编解码 | T3 期间 `cheeseim_gateway_direct_push_total` 出现 `11,539` 次 `fallback`（占比 `~2.1%`） | 单 `gatewayNode` 仅维护 1 条 Netty TCP 连接，单帧 JSON 序列化，且默认 `requestTimeoutMs=150ms` 在单机满载叠加时触发超时重试。 |
| **P2** | `Consul` 本地并发连接限流 | 同机启动第 6 个微服务 `api-server` 触发 Consul `429` | Consul dev 默认 `http_max_conns_per_client=200`，多服务共享 `127.0.0.1` 并发写入 Dubbo 元数据时超限。 |

---

## 二、P0 优化：`postmaster-ingress` 整批跨会话流水线化

### 2.1 瓶颈根因

`IngressEventListener.handleClaimed`（`server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java`）当前在 `for (List<EventCtx> group : runs)` 中按 canonical 会话逐组执行全套副作用。  
在 10,000 用户均匀发消息场景下，单次 Kafka poll 拉回 `50–200` 条消息几乎分属 `50–200` 个不同会话，导致原本已开启 `batch=true, groupByKey=false` 的批消费在内部退化为 `50–200` 次逐条同步 I/O：

- 单批 50 会话 = `100` 次 Kafka broker ACK 等待 + `300` 次串行 Redis RTT；
- 即使 `postmaster-history` 与 `postman` 已全部微批化，单 `postmaster` 实例仍被 `ingress` 的 I/O 串行度卡在 `~950 msg/s`。

### 2.2 目标五段式整批管线

将 `handleClaimed` 从"按会话循环执行全部 5 步"重构为"按阶段对整批 `runs` 合并执行 5 段批量 I/O"：

```mermaid
flowchart LR
    S1["Stage 1: 整批预处理<br/>claimBatch(1次Redis)<br/>validateGroupSendPermissions<br/>prefetchPersistedMappings(1次Mongo)"]
    S2["Stage 2: 整批 Seq 分配与绑定<br/>allocateBatch(1次Lua批)<br/>bindSequences(1次Lua批)"]
    S3["Stage 3: 整批 HISTORY 落队列<br/>historyEventProducer.publishBatch<br/>(1次Kafka sendBatch + ACK)"]
    S4["Stage 4: 整批状态推进与冷创建<br/>advanceUserMaxSeqBatch(1次Lua批)<br/>setConversationMaxSeqBatch(1次Redis批)<br/>createSingleChatConversationsBatch(1次RPC)"]
    S5["Stage 5: 整批投递与提交<br/>publishBatch(DELIVERY, 1次Kafka)<br/>publishGroupFanoutBatch<br/>completeBatch(1次Lua批)"]
    S1 --> S2 --> S3 --> S4 --> S5
```

### 2.3 各阶段具体接口改动

1. **Stage 2：批量会话 Seq 分配**
   - `ConversationSeqCacheStore`（`common-core`）新增默认方法：
     ```java
     Map<String, ConversationSeqCacheResult> allocateBatch(Map<String, Integer> sizeByConversation, long nowMillis);
     ```
   - `RedisConversationSeqCacheStore`（`infra-state`）使用 `RedisClusterSafeBatchExecutor.executeLuaBatch` 一次 `EVALSHA` 批执行所有热会话的缓存段扣减（热命中率 `>99%`）。
   - `ConversationSeqAllocator`（`common-core`）新增 `allocateBatch(Map<String, Integer> sizeByConversation)`：
     - 批量调用 `cacheStore.allocateBatch`；
     - 命中 `ALLOCATED` 的会话直接得到 `SequenceRange`；
     - 仅对极少数 `MISS` / `EXHAUSTED` / `LOCKED` 的冷会话回退现有单会话 `allocate(convId, size)` 执行 Mongo 扩段与重试；
     - 保持“全局 seq 仅经 `ConversationSeqAllocator` 分配”的架构硬约束。
   - `IngressEventListener` 汇总整批所有新分配与恢复的 `SequenceBinding`，调用 **1 次** `ingressMessageInboxStore.bindSequences(allBindings, ownerToken)`。
   - **同会话多 run 保序**：若同一 `conversationId` 在同一 poll 批内出现多段不连续语义（如 `PRIVATE` 与 `NOTIFICATION` 交错），对同会话的多次 `allocate` 保持批内顺序累加或按出现顺序分配，确保 seq 严格递增不乱序。

2. **Stage 3：整批 `HISTORY` 优先发布并取得 ACK（严格遵守 R07）**
   - 汇总整批全部需要持久化的 `HistoryEvent`，调用 `historyEventProducer.publishBatch(allHistoryEvents)`（底层 `QueueAdapter.sendBatch(TopicNames.HISTORY, payloads)`）。
   - 仅当整批 `HISTORY` 全部取得 Kafka broker ACK 后，才进入 Stage 4/5，确保客户端与水位永远不会提前看到未进入持久化队列的消息。

3. **Stage 4：整批热水位更新 + 批量冷会话创建**
   - `ConversationStateStore`（`common-core`）与 `RedisConversationStateStore`（`infra-state`）：
     - 复用已有的集群安全批接口 `advanceUserMaxSeqBatch(List<UserMaxSeqAdvance>)` 一次性更新整批所有单聊发送方与接收方的 `uc:max` / `uc:unread`；
     - 新增 `setConversationMaxSeqBatch(Map<String, Long> maxSeqByConversation)`，底层走 `RedisClusterSafeBatchExecutor.executeSets`（附带默认 TTL）一次性写入整批 `conv:maxSeq`。
   - `ConversationService`（`common-api`）与 `ConversationServiceImpl` / `ConversationSettingsMutationService`（`business`）：
     - 新增默认方法 `createSingleChatConversationsBatch(List<CreateSingleChatConversationCommand> commands)`，在 `business` 侧合并一次 `findExisting` 查询 + Mongo `BulkOperations` 写入 + 批量缓存失效；
     - 仅当批内存在 `seq == 1` 的冷单聊会话时才触发 1 次批量 RPC；存量热会话（`minBatchSeq > 1`）零调用。

4. **Stage 5：整批 `DELIVERY` / `GROUP_FANOUT` 发布 + 1 次 `completeBatch`**
   - 汇总整批全部单聊、通知与瞬时消息至 `List<KeyedMessage<Message>> allDeliveries`，调用 **1 次** `messageProducer.publishBatch(allDeliveries)`；
   - `MessageProducer` 新增 `publishGroupFanoutBatch(List<KeyedMessage<GroupFanoutEvent>>)`，使用 `QueueAdapter.sendBatch(TopicNames.GROUP_FANOUT, payloads)`；
   - 全部下游发布取得 broker ACK 后，调用 **1 次** `ingressMessageInboxStore.completeBatch(allCompletedKeys, ownerToken)`。

### 2.4 一致性不变量与测试边界评估

| 不变量 / 既有契约 | 整批流水线化后的保证 |
| --- | --- |
| **R06（seq 唯一单调无重复）** | 仍统一走 `ConversationSeqAllocator` + `IngressMessageInboxStore.bindSequences` 固定 seq；重放严格复用原 seq。 |
| **R07（HISTORY 先于水位与投递）** | Stage 3 整批 `HISTORY` ACK 完成后才执行 Stage 4（maxSeq/未读）与 Stage 5（DELIVERY），不变量更强且无破坏。 |
| **R08（失败释放租约、不丢不重）** | 任一阶段抛异常均触发 `releaseBatch(pendingKeys, ownerToken)`，保留已绑定 seq；重放时由 `message_block`/`message_id_mapping` 确定性 `_id` upsert 与 `RedisDeliveryDedupStore` 兜底幂等。 |
| **`IngressCanonicalBatchTest` 变更点** | 以下 2 个单测原本显式断言“第 2 组失败时第 1 组已单独 `COMPLETED` 且第 3 组尚未分配 seq”：<br>- `laterCanonicalGroupFailureCompletesEarlierGroupAndReplaysOnlyPendingSeq`<br>- `partialFanoutChunksReleaseEntireUnfinishedGroupAndReuseSeqAndJobIdentity`<br>以及 `privateAndNotificationSharingProductionKeyKeepTheirOwnHistoryAndDelivery` 校验了逐条 `advanceUserMaxSeq`。<br>落地时需提供配置开关 `cheeseim.postmaster.ingress.cross-conversation-batch-enabled`（默认 `true`），并对上述单测拆分为“整批失败全批重放且 seq 100% 复用”与“逐组回退模式兼容”两组契约测试，不得弱化幂等与顺序断言。 |

### 2.5 预期收益

- 单批 50 会话的 I/O 往返从 `~400` 次压缩至 **`~7` 次**（1 次 Mongo 预取 + 4 次 Redis 批 + 2 次 Kafka `sendBatch`）；
- 单 `postmaster` 实例（8 线程）吞吐预期从 `~950 msg/s` 提升至 **`3,000–5,000 msg/s`**；
- 32 分区下 4 个 `postmaster` 实例横向扩展可达 **`12,000–20,000 msg/s`**。

---

## 三、P1 优化：`postoffice` 发送热路径去同步阻塞与权限隔离

### 3.1 合并 `send-inbox` 前置 Redis 往返

当前 `MessageSendPipeline.prepareSend` 在 broker ACK 前后执行 3 次 Redis 调用：
1. `messageSendInboxStore.claim(...)`
2. `messageSendInboxStore.bindEffectiveOfflinePush(...)`
3. `messageSendInboxStore.markAccepted(...)`

优化路径：
- 当首次 `claim` 尚未绑定 `effectiveOfflinePush` 时，先在本地/权限检查完成后将 `claim` 与 `effectiveOfflinePush` 写入合并，或在单聊默认允许且 `needOfflinePush` 未被动态覆写时跳过二次绑定（由 `claim` Lua 写入初始默认值，仅当权限决策将 `needOfflinePush` 从 `true` 改写为 `false` 时才调用 `bindEffectiveOfflinePush`）；
- 典型允许路径（99%+ 消息）从 3 次 Redis 降至 **2 次 Redis**，削减 33% 接入侧 Redis RTT。

### 3.2 消除分片线程上的同步权限 RPC 阻塞

当前 `MessageSendPipeline.checkMessagePermission` 在 `BusinessMessageExecutor` 单线程分片上同步调用 Dubbo `MessageSendPermissionService.check` / `GroupMessageSendPermissionService.check`。当 `business` 出现短暂 GC 或冷会话写入抖动时，同分片上的其它连接发送与 `AUTH` 会产生队头阻塞。

两步递进改造：
1. **`business` 线程池隔离（低风险，优先落地）**：
   - 为 `MessageSendPermissionService` 与 `GroupMessageSendPermissionService` 分配独立 Dubbo Provider 线程池（或部署独立只读副本），与 `ConversationService.createSingleChatConversation` / `syncConversations` 等重 Mongo 写读接口物理隔离，彻底消除冷会话创建引发的发送 ACK 长尾毛刺。
2. **`postoffice` 权限校验异步化 + 可选短 TTL 读缓存**：
   - 在 `MessageSendPermissionService` / `GroupMessageSendPermissionService` 增加异步调用路径（或 Dubbo `CompletableFuture` `checkAsync`），让 `ChatMessageHandler.handleAsync` 将“权限校验 → `publishAsync` → `markAccepted`”整条链非阻塞串联，仅在入队 `kafkaTemplate.send` 前按单连接串行序号器保序（或保持同连接 FIFO 门控队列）；
   - 对单聊只读权限支持可选短 TTL 本地缓存（如 `10–30s`，配合 `business` 黑名单/免打扰变更广播失效），在百万级高并发场景下将 `postoffice → business` 的权限 QPS 降低 80%+。

---

## 四、P1 优化：`postman → postoffice` 高并发直推连接池与批帧

针对 T3 中 `postman` 出现的 `11,539` 次 `direct_push` `fallback`：

1. **单节点多连接池（`NettyGatewayPushTransport`）**：
   - `GatewayPushClientProperties` 新增 `channelsPerNode`（默认 `2`，高吞吐推荐 `4`）；
   - 按 `Math.abs(userId.hashCode()) % channelsPerNode` 选路，在严格保证单用户推送保序的前提下消除单条 TCP 连接写缓冲区竞争与单 EventLoop 瓶颈。
2. **直推批帧与 Protobuf 编解码**：
   - 在 `GatewayPushFrameType` 中扩展 `DELIVERY_BATCH_REQ` / `DELIVERY_BATCH_RESP`，`DeliveryEventListener.onBatch` 将发往同一 `gatewayNode` 的多条在线推流请求聚合为 1 个批帧（按 `maxBatchFrameItems = 64` 切分），大幅降低 syscall 与 Jackson 编解码 CPU 开销；
   - 中期将 `GatewayPushFrame` payload 从 JSON 切换为 `message_protocol.proto` 内部帧定义，消除 `postman` 与 `postoffice` 两侧的 JSON 序列化开销。
3. **超时与 EventLoop 隔离**：
   - 集群高负载下将 `cheeseim.direct-push.client.request-timeout-ms` 默认值从 `150ms` 校准为 `300ms`；
   - `postoffice` 内网 `:5149` `GatewayPushServer` 使用独立于公网 `:5148` 的 Netty worker 线程组，避免公网连接风暴拖慢内网直推回执。

---

## 五、P2 优化：注册中心并发治理与多节点 5w/10w 压测

### 5.1 Consul 429 治理与注册中心演进

- **短期（本地 / 中小集群）**：
  - 本地压测与容器脚本启动 Consul 时显式设置 `-hcl 'limits { http_max_conns_per_client = 2000 }'`；
  - 开启 Dubbo `metadata-report.cycle-report=false` 与 `retry-times=3`，避免 6 服务同机并发启动触发 Consul `429`。
- **中期（50+ Pod 百万集群）**：
  - 评估在 K8s 生产 profile 切换为 **Nacos 2.x（gRPC 持久连接）** 或 **Dubbo 3 Kubernetes Native Service Discovery**，逐步退场自研 `ConsulMappingMetadataReport`。

### 5.2 多节点 2w → 5w → 10w TCP 压测方案

- 客户端使用 `tcp-loadgen --local-ips 127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4`（突破单源 IP 临时端口 `~28k` 上限）；
- 服务端按 `2 × postoffice + 2 × postmaster + 2 × postman + 1 × postbox + 1 × business` 拓扑部署；
- 验证目标：
  1. 跨 `postoffice` 节点单聊直推路由与多节点负载均衡；
  2. `5w` 并发连接下 2,000–3,000 msg/s 稳态无积压；
  3. 停掉 1 个 `postoffice` 节点时的快速断连清理（`cleanup-queue-capacity=120000`）与重连恢复。

---

## 六、分阶段实施路线与量化验收目标

| 阶段 | 核心交付 | 独立验收标准 | 回滚方式 |
| --- | --- | --- | --- |
| **Phase 6A（P0）** | `postmaster-ingress` 五段式整批流水线（`ConversationSeqAllocator.allocateBatch` + `setConversationMaxSeqBatch` + `createSingleChatConversationsBatch` + 整批 `HISTORY`/`DELIVERY`/`completeBatch`） | 1. 全部单元与一致性测试通过（R06/R07/R08 零回归）；<br>2. WSL 1w TCP T3 下单 `postmaster` 实例稳态吞吐达 **`2,000+ msg/s`**（不积压、100% 实时投递、Mongo 守恒 PASS）。 | `cheeseim.postmaster.ingress.cross-conversation-batch-enabled=false` 无损回退逐组模式。 |
| **Phase 6B（P1）** | `business` 权限线程池隔离 + `send-inbox` 免冗余绑定 + `postoffice` 权限异步化/短缓存 | 1. T3 @ 2,000 msg/s 接入侧 `brokerAckLatency` P50 `≤ 10ms`、P99 `≤ 80ms`；<br>2. 冷启动 5,000 新会话创建期间 `brokerAckLatency` P99 `≤ 150ms`。 | 独立开关关闭缓存/异步校验，回退同步路径。 |
| **Phase 6C（P1）** | `NettyGatewayPushTransport` 多连接池（`channelsPerNode`）+ 批帧推送 + `:5149` 独立 EventLoop | T3 @ 2,000 msg/s 下 `postman` `direct_push` `fallback` 比率降至 **`< 0.05%`**，E2E P99 `≤ 120ms`。 | `channelsPerNode=1` + 禁用批帧开关回退。 |
| **Phase 6D（P2）** | Consul 限流配置修复 + 多节点 `2w/5w/10w` TCP 压测与 Chaos 验证 | 6 服务同机零 `429` 启动；双 `postoffice` 节点完成 `5w` 连接稳态与节点摘除演练。 | — |

### 量化目标对照（WSL2 同机 1w TCP 压测）

| 指标（1w TCP 在线，单机微服务） | Phase 1–4 实测基线 | Phase 6A–6C 完成后目标 |
| --- | --- | --- |
| T2（500 msg/s）Broker ACK P50 / P99 | `5.1 ms` / `25.0 ms` | **`≤ 4 ms` / `≤ 15 ms`** |
| T2（500 msg/s）E2E P50 / P99 | `17.0 ms` / `182.0 ms` | **`≤ 15 ms` / `≤ 50 ms`** |
| T3（2,000 msg/s）Broker ACK P50 / P99 | `35 ms` / `1,495 ms` | **`≤ 10 ms` / `≤ 80 ms`** |
| T3 下游单 `postmaster` 实例实时稳态吞吐 | `~900–960 msg/s`（峰值 `1,078/s`） | **`≥ 2,500–3,500 msg/s`**（2,000 档零积压、`deliveryReceiveRate ≥ 0.999`） |
| T3 `postman` 直推 `fallback` 率 | `~2.1%`（11,539 / 529,318） | **`< 0.05%`** |
| 正确性红线 | 0 错 / 0 重 / 守恒 PASS | 严格保持 **0 协议错 / 0 重复 / 0 丢失 / Mongo 守恒 PASS** |

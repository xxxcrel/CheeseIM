# postman 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、纯内网批量在线投递流水线

`DeliveryEventListener` 以 `batch=true, batchSize=200` 消费 `TopicNames.DELIVERY`（集群 128 分区，`concurrency=8`），严禁访问公网厂商 SDK：

```mermaid
flowchart LR
    K["Kafka DELIVERY 批 (≤200)"] --> R["OnlineRouteService.findByUsers\n单 RTT 批量查路由"]
    R --> G["按 gatewayNode 分组"]
    G --> P["NettyGatewayPushTransport\n≤64 条二进制 Protobuf 合帧直推"]
    P -->|DELIVERED| OK["完成在线投递"]
    P -->|无路由 / NO_CONN / UNWRITABLE| OFF["批末 publishBatch(OFFLINE_PUSH)"]
    P -->|瞬态 timeout / inflight_limit| RQ["异步指数退避重投\n(保留原会话/群分区键, ≤3 次)"]
    RQ -->|超限| OFF
```

- **批量路由聚合**：整批去重收集收件人与单聊发件同步方 `userId`，经 `OnlineRouteService.findByUsers`（Redis Cluster 异步扇出）单轮拉齐在线路由，读到过期路由时由后台守护池异步清理，不阻塞投递热线程。
- **非阻塞发件人同步**：单聊多端发件人同步（`senderSync`）使用异步 `whenComplete` 收口告警，不在 Kafka 消费线程 `.join()` 阻塞。
- **有界保序退避重投**：`DeliveryEventListener.deliverBatch` 将批量投递拆为六阶段，并经 `RequeueDecision` 与 `ProtoMessageMapper` 深拷贝重试元数据（禁止原地修改批内共享消息）；局部瞬态失败按 `50ms → 100ms → 200ms → 400ms` 有界退避同步重发回 `DELIVERY`，**严格保留原投递分区键**（群聊 `g:{groupId}:{memberId}`、单聊规范会话键）防止跨分区乱序；超过重投上限（节点不可达最多 1 次，普通瞬态最多 3 次）自动转 `OFFLINE_PUSH` 兜底，杜绝无限重投风暴。

---

## 二、多通道合帧直连推流与分离熔断器

`NettyGatewayPushTransport`（位于 `common-core`，由 `postman` 装配）承担内网到 `postoffice:5149` 的零 Jackson 纯二进制 Protobuf 推流：

- **连接池与保序**：每个目标 `gatewayNode` 维护 4 条复用长连接（`channels-per-node=4`），按 `userId` 哈希选择通道保证同用户下行有序；并发冷建连通过 `AtomicReference<CompletableFuture<Channel>>` 无锁 CAS 合并。
- **二进制批帧与超时管理**：同一网关节点的批量投递按最多 64 条合为单帧 `DELIVERY_BATCH_REQ` 降低系统调用与帧头开销；每个在途请求交由 `HashedWheelTimer` 做 O(1) 500ms 超时回收。
- **断链与超时分离熔断 + AIMD**：
  - **连接故障熔断器**（阈值 `20`，熔断窗口 `2,000ms`）：节点宕机/断链时快速熔断，配合 CAS 单探针 `HALF_OPEN` 防惊群，并将积压消息快速降级离线推送；
  - **超时熔断与 AIMD 限流**（阈值 `40`）：下游短暂变慢触发在途窗口 `effectiveInFlightLimit` 乘性减半并渐进恢复，避免轻度抖动误杀整节点流量。
- **单机零回环**：`all-in-one` 模式经 `LocalAwareGatewayPushTransport` 进程内直派，跳过回环 socket 编解码。

---

## 三、控制事件多桶分片批补偿

已读（`READ_ADVANCED`）、撤回（`MESSAGE_REVOKED`）与 ACK 后群发送拒绝（`MESSAGE_SEND_REJECTED`）写入持久化 outbox 后（`DELIVERY_ADVANCED` 已退出 outbox，仅在 `ControlEventDeliveryScheduler` 保留枚举映射以兼容存量记录），在线直推未覆盖或失败的事件由 `ControlEventDeliveryScheduler` 可靠补偿：

1. **分片并发与原子锁**：将 64 个 `cursorShard` 均匀切分为 16 个轮询桶（cluster 默认 `poll-buckets=16`，`poll-interval-ms=500`），每桶独立争抢 Redis 分布式锁（5s TTL + 原子 Lua 释放）；连续空扫执行 `1 → 2 → 4 → 7` 周期指数退避降低闲时 DB 压力。
2. **全链路批处理**：
   - 每桶扫描最多 200 条候选事件后，经 `ConversationControlEventRepository.claimBatch` 一次性原子领取（Mongo `UNORDERED` bulk + 完整 `cursorShard` 路由；PG/MySQL 单事务 `FOR UPDATE SKIP LOCKED` + 批更新）；
   - 批量查询全部目标用户的 `OnlineRouteService.findByUsers`：所有目标均确认离线的事件首轮直接加入收敛列表（离线端上线经 `/control-events` 游标补齐，零无效重试）；
   - 在线目标直接调用 `ControlNotificationDispatcherImpl.dispatchBatchWithPreloadedRoutes`，复用预加载路由按节点合帧直推（消除重复 Redis 路由扇出）；
   - 本轮成功投递、全离线收敛与达最大尝试次数（3 次）的毒丸事件，统一经 `markDeliveredBatch` 单次批更新收敛为 `DELIVERED`。

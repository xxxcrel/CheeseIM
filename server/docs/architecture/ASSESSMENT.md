# CheeseIM 服务端架构评估与演进路线

> 评估对象：`server/` 全模块（Java 17 + Spring Boot 3 + Dubbo 3 + Gradle + MongoDB + Redis + Kafka）
> 事实基准：2026-12 源码全量审查与清理后的当前实现；**不含真实百万连接集群压测证据**。
> 维护原则：与代码冲突时以代码为准；各模块具体契约以对应 `server/*/ARCH.md` 为准，缺陷修复追踪以 `docs/review-remediation-plan-2026-09-30.md` 为准，百万级重设计方案与验收标准见 [MILLION_SCALE_REDESIGN.md](MILLION_SCALE_REDESIGN.md)。

---

## 一、综合判定

CheeseIM 的**分层骨架与模块边界清晰**（`postoffice` / `postbox` / `postmaster` / `postman` / `authcenter` / `business` / `api-server` + `infra-*` / `storage-*`），核心功能闭环已跑通（assertion 登录、refresh family、一次性 ticket、TCP/WS 统一 Protobuf、分段会话 seq 分配、块状历史存储、普通群异步写扩散 / 超级群读扩散、多端登录 lease、已读/撤回/送达控制流、五厂商推送适配与 OCI/Helm 基线）。

**综合现状（M1M-01 ~ M1M-06 代码级落地后）**：百万级架构第一、二批关键代码瓶颈（Redis Cluster 跨槽批量与 `EVALSHA`、Mongo E11000 死循环与 BulkWrite、群扇出批量水位、登录态权限 N+1、Netty 原生 Epoll/KQueue 与共享 EventLoop、OS 动态缓冲、WS 默认去压缩、连接锁外远端清理、心跳 EventLoop 快路径、Murmur3 抖动续租、Kafka 按主题独立分区与非事务/批提交开关、`IngressEventListener` 全批透传、`CLAIM_BATCH` 控制优先队列与用户分片多 worker 并发投递、`postman` 直读 Redis 路由、`delivery:pending` 终态瘦身、`uc:*` TTL 与控制事件空扫退避）**均已在代码与确定性单元测试层落地**（详情与逐项证据见 [MILLION_SCALE_REDESIGN.md](MILLION_SCALE_REDESIGN.md)）。

**但尚未达到可宣称“真实百万级生产验收通过”的标准**，仍余以下二期演进与实测缺口：

1. **投递面二期优化**：`NodeDeliveryPoller` 已从单线程单条 100ms 轮询升级为控制优先队列 + `CLAIM_BATCH`（64 条/批）+ 自适应退避（1–20ms）+ 用户分片多 worker 并发，但仍基于 Redis 节点队列 + `DELIVERY_OUTCOME` Kafka 回路；二期可演进为 `postman → postoffice` gRPC 双向流 / 持久 Netty 直连推送进一步砍掉中间跳数。
2. **Redis 幂等长尾内存预算**：`delivery:pending` 终态已立即 `HDEL event` 并缩短为 10 分钟 TTL、`uc:*` 已补齐默认 7 天 TTL；`idem:message-send` / `idem:ingress-message` 仍有 7 天默认 TTL，集群高吞吐部署需结合 Mongo 唯一索引下调至 5–15 分钟。
3. **Mongo 分片、边缘安全与真实多机压测**：真实 Mongo 分片键（`message_block` / `conversation` / `user_conversation_sync_point`）、`api-server` 本地 JWT 验签、真实 Redis Cluster + 10 节点 Linux Epoll 网关 1M 连接长压与 Chaos 演练尚未在分布式压测环境中实测。

---

## 二、当前已落地能力与遗留边界

### 已具备的核心骨架（值得保留并深化）

| 能力 | 当前实现 | 关键位置 |
| --- | --- | --- |
| 分段会话 seq 分配 | Redis Lua 状态机 + Mongo `findAndModify $inc` 段预分配 + cluster Redis 守卫 | `common-core/.../ConversationSeqAllocator`、`infra-state` |
| 块状消息历史 | 100 条/块 `message_block` + `message_id_mapping` 双 unordered bulk upsert | `storage-history/.../MongoMessageHistoryRepository` |
| 群扩散分层 | `NORMAL_GROUP` 经 `GROUP_FANOUT` 按 `group_member_epoch` keyset 分页写扩散；`SUPER_GROUP` 读扩散 | `postmaster/.../IngressEventListener`、`GroupFanoutEventListener` |
| 统一二进制协议 | TCP/WS 共享 `message_protocol.proto` typed envelope；网关覆盖权威字段并校验内容长度 | `postoffice/.../ChatMessageHandler`、`TcpEnvelopeCodecSupport` |
| 鉴权与会话安全 | 可信 assertion + jti 一次性消费、refresh family 轮换复用检测、WS ticket Lua 原子消费、`tokenVersion`/ban 落 Mongo | `authcenter`、`infra-state` |
| 出站背压与边界门禁 | `OutboundBackpressureHandler` + watermark；Gradle 4 项架构边界门禁隔离 storage/queue/state adapter | `postoffice`、`server/build.gradle` |
| 离线推送与运维基线 | 5 厂商真实 SDK 集成（默认关闭）、`ops-cli` DLT 受控单条 redrive、OCI/Helm/k6/chaos 基线 | `postman`、`ops-cli`、`distro/`、`server/perf/` |

### 未完成功能与正确性缺口（详见 `docs/review-remediation-plan-2026-09-30.md`）

- **正确性（R07–R18 / R20–R25）**：精确未读计数与冷恢复、历史 mapping 存量迁移、稀疏区间 gap repair continuation、安全状态缓存单调版本、同设备全凭证撤销、同步版本日志晚提交可见性、统一 Mongo 事务开关、afterCommit 缓存失效补偿、已读 outbox 重试补齐、离线推送 vendor attempt 租约重试与 canonical payload、SDK 事件溢出/连接代际/同步覆盖区间/控制快照恢复。
- **产品能力二期边界**：群管理员撤回（不限 2 分钟窗口）、已读隐私开关、群消息 read count、消息编辑、富媒体上传凭证与 `UserFacade.updateUserSettings` 真实写入。
- **真实环境验收**：真实 Kafka/Redis Cluster/Mongo sharded cluster 故障演练、多节点 k6 长压与灾备恢复演练（当前均停留在单元测试与本地 E2E）。

---

## 三、百万级演进重构路线

### 第一阶段：解除阻断性正确性与集群硬伤（代码级已落地 M1M-01 / M1M-02）

1. **修通 Redis Cluster 批量路径（已完成）**：落地 `RedisClusterSafeBatchExecutor`，Cluster 下走 Lettuce 异步跨槽批发射与 `EVALSHA` + `NOSCRIPT` 按分片回退。
2. **修复持久层写放大与死循环（已完成）**：`updateReadSeqBatch` 改纯 `_id` `$max` 批量 upsert 消除 E11000；`ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` 升级为多分桶 + Mongo `BulkOperations`；`GroupFanoutEventListener` 改调 `advanceUserMaxSeqBatch`；`ConversationPermissionServiceImpl.filterAccessible` 与 `ConversationSyncServiceImpl` 批量查 `findInGroups` 消除登录 N+1。
3. **补齐 R07–R18 剩余一致性修复**（见修复验收账本）。

### 第二阶段：重设计高吞吐投递面与网关连接层（代码级已落地 M1M-03 ~ M1M-06）

4. **网关 C100K+/节点改造（已完成，见 M1M-03）**：
   - `NettyTransportSupport` 自动选择 Linux Epoll（含 `SO_REUSEPORT`）/ KQueue / NIO 并共享 EventLoopGroup；`SO_RCVBUF`/`SO_SNDBUF` 默认 `0` 交由内核动态调优；`SO_BACKLOG=16384`；WS 默认关闭 zlib 压缩并移除 `ChunkedWriteHandler`；`@Sharable` 单例复用；认证前 15s 超时驱逐。
   - **快慢路径分离**：心跳租约有效期内直返 EventLoop；`ConnectionManager` 断连远端 Redis I/O 移出分片锁；清理池扩容至 `max(4, cores)` + 50,000 队列；`LoginLeaseHeartbeatBuffer` Murmur3 抖动分散续租；`module-postoffice.yml` 周期复核调至 300s。
5. **重设计在线投递面（一期已完成 M1M-05；二期直连流待演进）**：
   - 一期落地：`KICKOFF` 独立控制优先队列 + `CLAIM_BATCH`（64 条/批）+ 自适应退避（1–20ms）+ 独立控制线程 & 用户分片多 worker 并发投递；`DirectRedisOnlineRouteReader` 让 `postman` 直读 Redis 路由消除 Dubbo 跳数；`delivery:pending` 终态立即 `HDEL event` 并缩短为 10min TTL。
   - 二期演进：引入按 `gatewayNode` 的 gRPC 双向流 / 持久 Netty `GatewayPushTransport`，彻底省去 Redis 节点队列与 `DELIVERY_OUTCOME` Kafka 回路。
6. **重设计 Kafka 吞吐模型（已完成，见 M1M-04）**：
   - 支持 `KAFKA_TRANSACTIONAL_SEND=false` 非事务幂等直发与 `KAFKA_SINGLE_CONSUMER_ACK_MODE=BATCH` 批提交；`KafkaTopicProperties.topicPartitions` 支持按 topic 独立声明分区数且 `.DLT` 自动继承；`IngressEventListener` 启用 `@QueueListener(groupByKey=false)` 整批透传。
7. **压缩 Redis 内存占用与控制事件成本（已完成主体，见 M1M-02 / M1M-05 / M1M-06）**：
   - `uc:*` / `conv:maxSeq:*` 增加可配 7 天 TTL；`delivery:pending` 终态瘦身至 10min；`CHAT_DELIVERY` 改为确定性幂等 `eventId` + 7 天 TTL；`ControlEventDeliveryScheduler` 增加空扫指数退避；`ConversationSeqAllocator` 改抖动指数退避。剩余二期：`idem:*` 集群短 TTL 调优与控制通知事件化。

### 第三阶段：存储分片、边缘安全与实测验收

8. **Mongo 分片与索引补齐**：完成真实 mongos 分片验收；为热点集合落地分片键（`message_block` / `message_id_mapping` / `conversation_sequence` 按 `conversationId` hashed，`conversation` / `user_conversation_sync_point` / `device_conversation_delivery` 按 `userId`/`ownerUserId` hashed）；消除无索引 `sendTime` 排序扫描。
9. **边缘鉴权与限流**：`api-server` 本地验签 JWT + 撤销事件缓存，去掉每 HTTP 请求一次 `authcenter` Dubbo；限流改为登录后按 `userId` + 边缘放宽 CGNAT IP 上限。
10. **可观测性与 1M 长压/Chaos 验收**：补齐连接数、业务队列深度/拒绝率、Netty 堆外内存、投递延迟、Kafka lag 与分布式追踪，在多负载机环境完成 1M 连接与故障注入实测后才给出容量结论。

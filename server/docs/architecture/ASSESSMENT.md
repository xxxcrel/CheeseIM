# CheeseIM 服务端架构评估与演进路线

> 评估对象：`server/` 全模块（Java 17 + Spring Boot 3 + Dubbo 3 + Gradle + MongoDB + Redis + Kafka）
> 事实基准：2026-12 源码全量审查与清理后的当前实现；**不含真实百万连接集群压测证据**。
> 维护原则：与代码冲突时以代码为准；各模块具体契约以对应 `server/*/ARCH.md` 为准，缺陷修复追踪以 `docs/review-remediation-plan-2026-09-30.md` 为准。

---

## 一、综合判定

CheeseIM 的**分层骨架与模块边界清晰**（`postoffice` / `postbox` / `postmaster` / `postman` / `authcenter` / `business` / `api-server` + `infra-*` / `storage-*`），核心功能闭环已跑通（assertion 登录、refresh family、一次性 ticket、TCP/WS 统一 Protobuf、分段会话 seq 分配、块状历史存储、普通群异步写扩散 / 超级群读扩散、多端登录 lease、已读/撤回/送达控制流、五厂商推送适配与 OCI/Helm 基线）。

**但当前实现尚不满足百万级并发连接与对应吞吐目标**，主要受限于以下硬瓶颈（而非模块骨架本身）：

1. **投递吞吐硬上限极低**：`NodeDeliveryPoller` 单线程、非批量、空轮询 sleep 100ms，且每次投递同步执行 Redis Lua + `writeFuture.await(1000ms)` + Kafka 事务发布 `DELIVERY_OUTCOME`，单 `postoffice` 节点理论上限仅 ~60–140 msg/s；叠加 `KafkaQueueAdapter.send` 单条本地事务、非批量 consumer `AckMode.RECORD + syncCommits=true` 与全 topic 固定 12 分区，集群级投递吞吐瓶颈在 ~1,000–2,400 msg/s。
2. **Redis Cluster 实际不可用**：`RedisOnlineRouteService.refreshBatch`、`RedisLoginLeaseStore.renewBatch`、`RedisIngressMessageInboxStore`、`RedisCacheStore` 批操作在跨 slot key 上调用 `executePipelined`，在 Lettuce Cluster 模式下直接抛 `UnsupportedOperationException`。
3. **网关连接内存与线程模型未按 C100K+/1M 调优**：硬编码 JDK `NioEventLoopGroup`（无 Epoll/`SO_REUSEPORT`）、显式 `SO_RCVBUF`/`SO_SNDBUF=64KB` 关闭 Linux 动态调优（1M 连接约 128–256GB 内核缓冲）、每 WS 连接挂 `WebSocketServerCompressionHandler`（zlib 原生堆外内存爆炸）、`SO_BACKLOG=1024`、无认证前短超时、TCP/WS 连接生命周期在 64 分片锁内同步做多次 Redis RTT 阻塞 EventLoop、`connectionCleanupExecutor` 仅 2 线程扛不住断线风暴。
4. **心跳与刷新风暴**：默认 60s 的 `ConnectionSessionGuard` 在 1M 连接下产生 ~16,667 次/s 同步 Dubbo RPC 到 `authcenter`，并阻塞 16 个单线程 `BusinessMessageExecutor` 分片；`LoginLeaseHeartbeatBuffer` 每 60s 无抖动全量快照续租，批刷传输完整 Lua 源码而非 `EVALSHA`。
5. **Redis 内存膨胀不可控**：`idem:message-send` / `idem:ingress-message` 7 天 TTL、`delivery:pending` 投递成功后仍保留 24 小时完整 `OfflinePushEvent` JSON、`uc:max/read/unread` 无 TTL，在万级 msg/s 下会膨胀至 TB 级内存。
6. **控制事件与持久层写放大**：`CHAT_DELIVERY` 每次单聊送达落 180 天 Mongo `conversation_control_event`（6 次串行 Mongo 操作）；`ControlEventDeliveryScheduler` 每秒轮询 64 分片 × 2 状态（128 次/s Mongo 查询）；`ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` 尚未改用 Mongo `BulkOperations`，且 `updateReadSeq` 重复/回退水位触发 E11000 死循环重试；登录拉会话存在 N+1 群成员权限查询。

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

### 第一阶段：解除阻断性正确性与集群硬伤（上线前置）

1. **修通 Redis Cluster 批量路径**：将跨 slot `executePipelined` 改为按 slot 分组的 Lettuce async 批量 flush，热路径 Lua 统一 `EVALSHA`。
2. **修复持久层写放大与死循环**：`updateReadSeq` 改纯 `_id` `$max` upsert 消除 E11000 重试循环；`ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` 改为多线程分桶 + Mongo `BulkOperations`；`GroupFanoutEventListener` 成员水位更新改为批量 pipeline；`ConversationPermissionServiceImpl` 批量/缓存用户群成员集合消除登录 N+1。
3. **补齐 R07–R18 剩余一致性修复**（见修复验收账本）。

### 第二阶段：重设计高吞吐投递面与网关连接层（冲击百万连接）

4. **网关 C100K+/节点改造（`postoffice`）**：
   - Linux 切换 Netty Native Epoll + `SO_REUSEPORT` + 共享 EventLoopGroup；移除显式 `SO_RCVBUF`/`SO_SNDBUF` 交由内核动态调优；`SO_BACKLOG` 提至 `16384+`；移除每连接 `WebSocketServerCompressionHandler` 与 `ChunkedWriteHandler`；无状态 handler 标 `@Sharable`；增加 5–10s 认证前超时并在 WS 握手前纳入准入计数。
   - **快慢路径分离**：心跳纯内存处理留在 EventLoop（零 Dubbo RPC）；`ConnectionManager` 锁仅保护本地 Map，Redis 路由/租约 I/O 移出锁外并配合 generation fencing；以网关节点级心跳租约替代每连接 60s 全量续租风暴，并按时间轮抖动分批刷新；会话撤销改为推送广播 + 本地短缓存替代每分钟百万次 `isSessionValid` 轮询；清理线程池扩容并改为异步批注销。
5. **重设计在线投递面（`postman` → `postoffice`）**：
   - 用 **按 `gatewayNode` 直连异步 Push（gRPC 双向流 / 异步 Dubbo/Netty 通道）** 替代 `NodeDeliveryPoller` 单线程 Redis LIST 轮询与每条消息写 `DELIVERY_OUTCOME` Kafka 事务；立即返回 `{delivered | no_conn | unwritable}`，仅投递失败/离线时触发离线推送。
   - `postman` 直读 Redis 在线路由，去掉 `postman → postoffice` 无谓 Dubbo 跳数；踢下线控制通道与普通聊天投递分离，避免优先级反转。
6. **重设计 Kafka 吞吐模型（`infra-queue`）**：
   - 移除 `KafkaQueueAdapter.send` 单条事务包装，改用幂等 producer（`enable.idempotence=true` + `acks=all` + `linger.ms` + 批量压缩）；业务端依赖 `serverMsgId` 幂等与下游去重。
   - 消费端由 `AckMode.RECORD + syncCommits=true` 改为批量消费 + 批次提交；放开按 topic 独立分区数配置（如 `DELIVERY` 64–128 分区）；`QueueListenerBeanPostProcessor` 不再按单 key 拆散批量、隔离单条 poison pill。
7. **压缩 Redis 内存占用与控制事件成本**：
   - `idem:message-send` / `idem:ingress-message` Redis TTL 缩至 5–15 分钟，长尾幂等由 Mongo `message_id_mapping` 唯一索引兜底；在线投递成功后立即删除 `delivery:pending`（或直连 Push 彻底消除）；为 `uc:*` 热状态加 TTL + Mongo 回源。
   - `CHAT_DELIVERY` 改为轻量在线推进 + 设备高水位写合并，不再为每条单聊消息落 180 天 `conversation_control_event`；控制通知改为 Kafka 事件驱动，取消每秒 128 次空轮询。

### 第三阶段：存储分片、边缘安全与实测验收

8. **Mongo 分片与索引补齐**：完成真实 mongos 分片验收；为热点集合落地分片键（`message_block` / `message_id_mapping` / `conversation_sequence` 按 `conversationId` hashed，`conversation` / `user_conversation_sync_point` / `device_conversation_delivery` 按 `userId`/`ownerUserId` hashed）；消除无索引 `sendTime` 排序扫描。
9. **边缘鉴权与限流**：`api-server` 本地验签 JWT + 撤销事件缓存，去掉每 HTTP 请求一次 `authcenter` Dubbo；限流改为登录后按 `userId` + 边缘放宽 CGNAT IP 上限。
10. **可观测性与 1M 长压/Chaos 验收**：补齐连接数、业务队列深度/拒绝率、Netty 堆外内存、投递延迟、Kafka lag 与分布式追踪，在多负载机环境完成 1M 连接与故障注入实测后才给出容量结论。

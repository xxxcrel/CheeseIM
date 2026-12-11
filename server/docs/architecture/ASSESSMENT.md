# CheeseIM 服务端架构评估与演进路线

> 评估对象：`server/` 全模块（Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + MongoDB + Redis + Kafka + Consul）
> 事实基准：2026-12 源码全量审查与清理后的当前实现；**不含真实百万连接集群压测证据**。
> 维护原则：与代码冲突时以代码为准；各模块具体契约以对应 `server/*/ARCH.md` 为准，缺陷修复追踪以 `docs/review-remediation-plan-2026-09-30.md` 为准，百万级重设计与热路径演进方案见 [MILLION_SCALE_REDESIGN.md](MILLION_SCALE_REDESIGN.md)、[POSTBOX_RESHAPE_AND_HARDENING_PLAN.md](POSTBOX_RESHAPE_AND_HARDENING_PLAN.md) 与 [NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md](NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md)。

---

## 一、综合判定

CheeseIM 的**分层骨架与模块边界清晰**（`postoffice` / `postbox` / `postmaster` / `postman` / `business` / `api-server` + `infra-*` / `storage-*`），核心功能闭环已跑通（无状态 HS256 IM Token + S2S 管理面、TCP/WS 统一 Protobuf、分段会话 seq 分配、块状历史存储、普通群异步写扩散 / 超级群读扩散、多端登录 lease、已读/撤回/送达控制流、五厂商推送适配与 OCI/Helm 基线）。

**综合现状（百万并发全链路改造后）**：在线投递与跨节点踢线收敛为单一 Netty 多路复用二进制 Protobuf 批帧直连推流通道（`GatewayPushServer:5149` + `NettyGatewayPushTransport` 基于 `gateway_push.proto` 支持 `DELIVERY_BATCH_REQ/RESP` 64 条合帧、4 连接池与 `HashedWheelTimer` 超时管理，`DeliveryEventListener` 支持局部失败定向重投）；状态存储收敛为纯 Redis 运行时（`RedisClusterSafeBatchExecutor` 跨槽并发批执行）；鉴权收敛为无状态 HS256 IM Token + Redis 单 key 撤销态；`postoffice` 完成 `addConnection` 锁与远端 Redis I/O 解耦（1024 分片锁 + 异步超时清理）、`MessageSendPipeline` 内联默认离线推送免冗余 Redis 往返 + 独立 `prepareExecutor` 与单聊短 TTL L1 权限缓存；`ConversationSyncServiceImpl` 全面批量化读取 Redis/Mongo 水位并限制单次冷未读回源预算；`ControlEventDeliveryScheduler` 按 8 分片桶并发补偿；`GroupFanoutEventListener` 升级批消费；Mongo 分片脚本覆盖 16 张核心集合（修正 `message_id_mapping` 按 `{conversationId: "hashed"}` 分片并补齐 `conversation_control_event`/`conversation_version_log`/`message_mutation`/`group_member`/`friendships` 分片）；集群 Kafka 默认分区升级为 `ingress/history/group-fanout/offlinepush=64`、`delivery=128`。

**剩余真实分布式环境实测项**：

1. **多机 1M 容量压测**：M05 已在单机（macOS ARM64 8 核 16 GiB）完成 8 服务 + 3 主 3 从 Redis 7.4.12 Cluster + MongoDB 8.0.20 分片集（含 `enable-im-sharding.js` 与 `explain` 验证）+ Kafka 4.2.0 + Consul 2.1.1 的跨节点直连投递/互踢、k6 压测与全部 4 项 Chaos 演练（详见 `server/perf/M05_CLUSTER_VERIFICATION_REPORT.md`）；独立多机 10 节点 Linux Epoll 1M 连接容量压测待生产级硬件执行。
2. **二期产品能力**：群管理员撤回、已读隐私开关、群消息 read count、消息编辑与富媒体上传凭证；M05 暴露的三项百万连接高并发缺口已落地代码优化：`postoffice` 送达/已读/输入态拆入独立 `statusExecutor` 并发池、网关 `AuthAdmissionLimiter` 令牌桶限流配合 Go SDK `ReconnectWithBackoff` Full Jitter 退避、`application-cluster.yml` 默认非事务幂等发送 + `BATCH` ACK + 5 消费组并发参数化。

---

## 二、当前已落地能力与遗留边界

### 已具备的核心骨架（值得保留并深化）

| 能力 | 当前实现 | 关键位置 |
| --- | --- | --- |
| 分段会话 seq 分配 | Redis Lua 状态机 + Mongo `findAndModify $inc` 段预分配 + cluster Redis 守卫 | `common-core/.../ConversationSeqAllocator`、`infra-state` |
| 块状消息历史与持久化重放 | 100 条/块 `message_block` + sender 作用域 `message_id_mapping`（先块后 mapping、`$setOnInsert` 不可变、E11000 幂等收敛/冲突拒绝、`idx_message_mapping_conv_sender_client`）；`HistoryEventListener` 微批（`batchSize=200`）跨会话合并 `persistBatch`；`IngressEventListener` 整批预取已落盘映射；`HISTORY` 先行发布，inbox 过期从持久 mapping 恢复 `serverMsgId`/`seq`；历史读写统一归口 `postmaster`，有界 gap repair（单次 ≤ 16 块 / 200 条 / 100 区间 + `SeqRangePage` 真实游标） | `storage-history/.../MongoMessageHistoryRepository`、`postmaster` |
| 群扩散分层 | `NORMAL_GROUP` 经 `GROUP_FANOUT` 按 `group_member_epoch` keyset 分页写扩散；`SUPER_GROUP` 读扩散 | `postmaster/.../IngressEventListener`、`GroupFanoutEventListener` |
| 统一二进制协议 | TCP/WS 共享 `message_protocol.proto` typed envelope 与 `AbstractGatewayChannelHandler`；网关覆盖权威字段、剥离客户端 `options` 并校验内容长度 | `postoffice/.../ChatMessageHandler`、`AbstractGatewayChannelHandler`、`TcpEnvelopeCodecSupport` |
| 鉴权与会话安全 | 无状态 HS256 IM Token（`ImTokenService` / `ImTokenAuthenticator`，支持双密钥平滑轮换）+ Redis 单 key 撤销态 `TokenRevocationStore`（封禁、全端/设备水位与单 `jti` 吊销，零认证 RPC）；S2S 管理面 `/api/server/**` 由 `ServerApiAuthInterceptor` 独立隔离（双密钥 + 可选 IP/CIDR 白名单，默认 fail-closed）；`user_security_state` 落 Mongo | `common-core`、`api-server`、`postoffice`、`infra-state` |
| 会话同步、精确未读与事务补偿 | 独立 `ConversationVersionCursor` 锚点 + 连续前缀/晚提交宽限/idHash 校验；`ConversationSeqResolver` 统一 4 层水位回退；seq 感知未读更新（杜绝重放重复累加与 `maxSeq - readSeq` 伪差值）、冷缓存 Mongo 精确重算 + CAS 回填、部分已读保留准确未读、撤回失效热态未读；统一 `PersistenceTransactionExecutor`（单机关事务/cluster 原子事务，源码门禁禁止 `@Transactional`）、`PostCommitCacheInvalidator` 区域隔离与有界指数退避补偿、已读 ACK 幂等补齐 version-log 与 outbox | `business`、`common-core`、`infra-state`、`storage-business` |
| 出站背压与边界门禁 | `OutboundBackpressureHandler` + watermark、EventLoop 无阻塞断连摘除与 `connectionId` 围栏注销；Gradle 6 项架构边界与代码门禁（历史/队列/业务存储/状态 import 隔离、依赖图 `runtimeOnly` adapter 强制、全模块包名所有权与代码规范校验） | `postoffice`、`server/build.gradle` |
| 离线推送与运维基线 | 离线推送独立拆分为 `postbox` 微服务（与纯内网 `postman` 故障与网络物理隔离），5 厂商真实 SDK 集成（默认关闭）、单 key Redis Lua 租约重试/模糊结果去重/DLT 闭环、全链路规范 `s:/g:/n:/ng:` 身份与 `seq` 透传、Micrometer 低基数指标、`ops-cli` DLT 受控单条 redrive、OCI/Helm/k6/chaos 基线 | `postbox`、`ops-cli`、`distro/`、`server/perf/` |

### 未完成功能与遗留边界（详见 `docs/review-remediation-plan-2026-09-30.md`）

- **模块治理（M01–M04 均已完成代码验收）**：M01 业务职责拆分、M02 adapter `runtimeOnly` 图级门禁与零白名单例外、M03 全模块包名所有权对齐、M04 客户端与 SDK 唯一状态源收敛（CheeseBox 与 CheeseDesk 统一经 `sdks/go/engine` 驱动，应用层仅保留各自存储适配器与纯 UI 投影）。
- **产品能力二期边界**：群管理员撤回（不限 2 分钟窗口）、已读隐私开关、群消息 read count、消息编辑、富媒体上传凭证。
- **真实环境验收（M05）**：已完成单机全栈分布式集群验证与 4 项 Chaos 演练（`server/perf/M05_CLUSTER_VERIFICATION_REPORT.md`），并同步修复 8 项集群配置/自动装配/Consul 应用级发现/Hessian2 序列化/Mongo 分片 upsert 缺陷；独立多机 Linux Epoll 1M 连接容量与跨机房灾备演练待生产硬件环境补充。

---

## 三、百万级演进重构路线

### 第一阶段：解除阻断性正确性与集群硬伤（代码级已落地）

1. **修通 Redis Cluster 批量路径（已完成）**：落地 `RedisClusterSafeBatchExecutor`，Cluster 下走 Lettuce 异步跨槽批发射与 `EVALSHA` + `NOSCRIPT` 按分片回退；状态运行时收敛为纯 Redis 实现（移除 RocksDB 双实现）。
2. **修复持久层写放大与 N+1（已完成）**：`updateReadSeqBatch` 改纯 `_id` `$max` 批量 upsert 消除 E11000；`ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` / `UserMaxSeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter` 分桶 + Mongo `BulkOperations`；`GroupFanoutEventListener` 改调 `advanceUserMaxSeqBatch`；`ConversationFacade`、`GroupController.list`、`ConversationPermissionServiceImpl.filterAccessible` 与 `ConversationSyncServiceImpl` 全部消除 N+1 查群/查用户调用。
3. **补齐 R07–R08 / R11–R12 消息一致性修复（已完成）**：sender 作用域 mapping 与先块后 mapping 写入、seq 感知精确未读与冷恢复、`HISTORY` 先行发布及 inbox 过期持久恢复、有界 gap repair 扫描与 `SeqRangePage` 游标。

### 第二阶段：重设计高吞吐投递面与网关连接层（代码级已落地）

4. **网关 C100K+/节点改造（已完成）**：
   - `NettyTransportSupport` 自动选择 Linux Epoll（含 `SO_REUSEPORT`）/ KQueue / NIO 并共享 EventLoopGroup；`SO_RCVBUF`/`SO_SNDBUF` 默认 `0` 交由内核动态调优；`SO_BACKLOG=16384`；WS 默认关闭 zlib 压缩并移除 `ChunkedWriteHandler`；`@Sharable` 单例复用；认证前 15s 超时驱逐；TCP/WS 处理器共享 `AbstractGatewayChannelHandler`。
   - **快慢路径分离与异步发送**：心跳租约有效期内直返 EventLoop；`postoffice` 嵌入本地 `MessageSendPipeline` 并经 `QueueAdapter.sendAsync` 异步入队（独立回调池执行 `markAccepted`/`release`，单连接 `max-inflight-sends-per-conn=16` 返回 429）；`ConnectionManager` 断连远端 Redis I/O 移出分片锁；清理池集群默认队列 `120,000`；`LoginLeaseHeartbeatBuffer` Murmur3 抖动分散续租；`module-postoffice.yml` 周期复核调至 300s。
5. **重设计在线投递面与离线解耦（已完成）**：
   - `GatewayPushServer`（`postoffice:5149`，默认启用）与 `NettyGatewayPushTransport.pushDeliveryAsync`（`common-core`）建立按 `gatewayNode` 持久多路复用并发直连通道，统一承载在线消息投递、控制通知与跨节点 `KICKOFF`；`postman` 纯内网运行，经 `DeliveryEventListener` 微批（`batchSize=200`）+ `OnlineRouteService.findByUsers` 集群安全批查路由并发直推，离线时批量发布 `OFFLINE_PUSH` 至独立 `postbox` 服务。
6. **重设计 Kafka 吞吐模型（已完成）**：
   - 主 topic 收敛为 5 个（`ingress`/`history`/`delivery`/`group-fanout`/`offlinepush`）及各自 `.DLT`；集群默认分区升级为 `ingress`/`delivery`/`history` 32 分区、`group-fanout`/`offlinepush` 16 分区，监听并发 `8`；支持 `KAFKA_TRANSACTIONAL_SEND=false` 非事务幂等直发与 `KAFKA_SINGLE_CONSUMER_ACK_MODE=BATCH` 批提交；`ingress` / `history` / `delivery` 均启用 `@QueueListener(groupByKey=false)` 批消费。
7. **压缩 Redis 内存占用与控制事件成本（已完成）**：
   - `uc:*` / `conv:maxSeq:*` 可配 7 天 TTL；集群 `idem:message-send` / `idem:ingress-message` 默认调优至 `900s`；`CHAT_DELIVERY` 确定性 `eventId` + 7 天 TTL；控制事件在线快路径全目标送达后 CAS 标记 `DELIVERED`，消除补偿轮询重复投递；`ControlEventDeliveryScheduler` 构造器直注本地 `ControlNotificationDispatcher` 且空扫指数退避；`ConversationSeqAllocator` 抖动指数退避。

### 第三阶段：存储分片、边缘安全与实测验收

8. **Mongo 分片与索引补齐（已完成单机分片集实测）**：补齐 `friendships`/`group_member`/`message_id_mapping` 复合索引，完成 `ensure-im-indexes.js` 与 `enable-im-sharding.js` 在真实 MongoDB 8.0.20 `mongos` + 双分片集群上的幂等落地与 5 张核心集合 `explain` 单分片索引验收，并修复 `user_conversation_sync_point` / `device_conversation_delivery` upsert 缺失分片键缺陷。
9. **边缘鉴权与限流（已完成）**：`api-server` 与 `postoffice` 统一经 `ImTokenAuthenticator` 本地 HS256 验签 + Redis 单 key `TokenRevocationStore` 撤销态直查（零认证 RPC）；IP 与用户两级限流共享 `RedisFixedWindowRateLimiter`；`ApiIdempotencyInterceptor` 在下游异常或 5xx 时释放占位 key。
10. **可观测性与长压/Chaos 验收（单机全栈集群与 4 项 Chaos 已通过，多机 1M 容量待测）**：已通过 `postoffice-restart`、`redis-short-outage`、`kafka-broker-unavailable`、`mongo-primary-stepdown` 四项 Chaos 演练与 20/60/100 VU k6 压测并采集全套 `cheeseim_*` 指标；多机 1M 长压待独立 Linux Epoll 集群执行。

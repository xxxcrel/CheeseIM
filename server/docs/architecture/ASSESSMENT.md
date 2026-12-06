# CheeseIM 服务端架构评估与演进路线

> 评估对象：`server/` 全模块（Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + MongoDB + Redis + Kafka + Consul）
> 事实基准：2026-12 源码全量审查与清理后的当前实现；**不含真实百万连接集群压测证据**。
> 维护原则：与代码冲突时以代码为准；各模块具体契约以对应 `server/*/ARCH.md` 为准，缺陷修复追踪以 `docs/review-remediation-plan-2026-09-30.md` 为准，百万级重设计方案与验收标准见 [MILLION_SCALE_REDESIGN.md](MILLION_SCALE_REDESIGN.md)。

---

## 一、综合判定

CheeseIM 的**分层骨架与模块边界清晰**（`postoffice` / `postbox` / `postmaster` / `postman` / `authcenter` / `business` / `api-server` + `infra-*` / `storage-*`），核心功能闭环已跑通（assertion 登录、refresh family、一次性 ticket、TCP/WS 统一 Protobuf、分段会话 seq 分配、块状历史存储、普通群异步写扩散 / 超级群读扩散、多端登录 lease、已读/撤回/送达控制流、五厂商推送适配与 OCI/Helm 基线）。

**综合现状（M1M-01 ~ M1M-06 与二期 M2M-01 ~ M2M-04 代码级落地后）**：百万级连接一期瓶颈与二期热路径优化（`postman → postoffice` Netty 多路复用直连推流与节点队列无缝回退、`idem:*` 集群 15 分钟短 TTL、在线控制事件快路径 CAS 去重、`api-server` 本地 HS256 JWT 验签 + Redis 单 key 安全直查 + 按 `userId` 两级限流、Mongo 热点排序复合索引/分片脚本补齐、Netty 堆外内存与执行器队列深度指标）**均已在代码与确定性单元测试层落地**（详情见 [MILLION_SCALE_REDESIGN.md](MILLION_SCALE_REDESIGN.md)）。

**剩余真实分布式环境实测项**：

1. **多机集群压测与故障注入**：真实 3 主 3 从 Redis Cluster、MongoDB 分片集（执行 `enable-im-sharding.js`）、10 节点 Linux Epoll 网关 1M 连接长压与 Chaos 演练。
2. **模块与产品演进项**：`docs/review-remediation-plan-2026-09-30.md` 中的 M01–M05 模块治理/压测及二期产品能力。

---

## 二、当前已落地能力与遗留边界

### 已具备的核心骨架（值得保留并深化）

| 能力 | 当前实现 | 关键位置 |
| --- | --- | --- |
| 分段会话 seq 分配 | Redis Lua 状态机 + Mongo `findAndModify $inc` 段预分配 + cluster Redis 守卫 | `common-core/.../ConversationSeqAllocator`、`infra-state` |
| 块状消息历史与持久化重放 | 100 条/块 `message_block` + sender 作用域 `message_id_mapping`（先块后 mapping、`$setOnInsert` 不可变、E11000 幂等收敛/冲突拒绝、`idx_message_mapping_conv_sender_client`）；`HISTORY` 先行发布，inbox 过期从持久 mapping 恢复 `serverMsgId`/`seq`；有界 gap repair（单次 ≤ 16 块 / 200 条 / 100 区间 + `SeqRangePage` 真实游标） | `storage-history/.../MongoMessageHistoryRepository`、`postbox`、`postmaster` |
| 群扩散分层 | `NORMAL_GROUP` 经 `GROUP_FANOUT` 按 `group_member_epoch` keyset 分页写扩散；`SUPER_GROUP` 读扩散 | `postmaster/.../IngressEventListener`、`GroupFanoutEventListener` |
| 统一二进制协议 | TCP/WS 共享 `message_protocol.proto` typed envelope；网关覆盖权威字段、剥离客户端 `options` 并校验内容长度 | `postoffice/.../ChatMessageHandler`、`TcpEnvelopeCodecSupport` |
| 鉴权与会话安全 | 可信 assertion + jti 一次性消费、refresh family 轮换复用检测、WS ticket Lua 原子消费、`UserSecurityStateStore` 单调安全缓存、同设备代际撤销边界、`tokenVersion`/ban 落 Mongo | `authcenter`、`infra-state` |
| 会话同步、精确未读与事务补偿 | 独立 `ConversationVersionCursor` 锚点 + 连续前缀/晚提交宽限/idHash 校验；seq 感知未读更新（杜绝重放重复累加与 `maxSeq - readSeq` 伪差值）、冷缓存 Mongo 精确重算 + CAS 回填、部分已读保留准确未读、撤回失效热态未读；统一 `PersistenceTransactionExecutor`（单机关事务/cluster 原子事务，源码门禁禁止 `@Transactional`）、`PostCommitCacheInvalidator` 区域隔离与有界指数退避补偿、已读 ACK 幂等补齐 version-log 与 outbox | `business`、`common-core`、`infra-state`、`storage-business` |
| 出站背压与边界门禁 | `OutboundBackpressureHandler` + watermark、EventLoop 无阻塞断连摘除与 `connectionId` 围栏注销；Gradle 4 项架构边界门禁隔离 storage/queue/state adapter 及业务 `@Transactional` 旁路 | `postoffice`、`server/build.gradle` |
| 离线推送与运维基线 | 5 厂商真实 SDK 集成（默认关闭）、单 key Redis Lua 租约重试/模糊结果去重/DLT 闭环、全链路规范 `s:/g:/n:/ng:` 身份与 `seq` 透传、Micrometer 低基数指标（含厂商与前哨结果）、`ops-cli` DLT 受控单条 redrive、OCI/Helm/k6/chaos 基线 | `postman`、`ops-cli`、`distro/`、`server/perf/` |

### 未完成功能与遗留边界（详见 `docs/review-remediation-plan-2026-09-30.md`）

- **模块治理（M01–M04）**：`business` 内部职责收敛、feature → port adapter 图级门禁与遗留例外清零、包名与模块所有权对齐、客户端应用层与 SDK 状态源进一步收敛。
- **产品能力二期边界**：群管理员撤回（不限 2 分钟窗口）、已读隐私开关、群消息 read count、消息编辑、富媒体上传凭证。
- **真实环境验收（M05）**：真实 Kafka/Redis Cluster/Mongo sharded cluster 故障演练、多节点 k6 长压与灾备恢复演练（当前均停留在单元测试与本地 E2E）。

---

## 三、百万级演进重构路线

### 第一阶段：解除阻断性正确性与集群硬伤（代码级已落地 M1M-01 / M1M-02 / Batch 4）

1. **修通 Redis Cluster 批量路径（已完成）**：落地 `RedisClusterSafeBatchExecutor`，Cluster 下走 Lettuce 异步跨槽批发射与 `EVALSHA` + `NOSCRIPT` 按分片回退。
2. **修复持久层写放大与死循环（已完成）**：`updateReadSeqBatch` 改纯 `_id` `$max` 批量 upsert 消除 E11000；`ReadSeqPersistenceWriter` / `DeliverySeqPersistenceWriter` 升级为多分桶 + Mongo `BulkOperations`；`GroupFanoutEventListener` 改调 `advanceUserMaxSeqBatch`；`ConversationPermissionServiceImpl.filterAccessible` 与 `ConversationSyncServiceImpl` 批量查 `findInGroups` 消除登录 N+1。
3. **补齐 R07–R08 / R11–R12 消息一致性修复（已完成）**：sender 作用域 mapping 与先块后 mapping 写入、seq 感知精确未读与冷恢复、`HISTORY` 先行发布及 inbox 过期持久恢复、有界 gap repair 扫描与 `SeqRangePage` 游标。

### 第二阶段：重设计高吞吐投递面与网关连接层（代码级已落地 M1M-03 ~ M1M-06）

4. **网关 C100K+/节点改造（已完成，见 M1M-03）**：
   - `NettyTransportSupport` 自动选择 Linux Epoll（含 `SO_REUSEPORT`）/ KQueue / NIO 并共享 EventLoopGroup；`SO_RCVBUF`/`SO_SNDBUF` 默认 `0` 交由内核动态调优；`SO_BACKLOG=16384`；WS 默认关闭 zlib 压缩并移除 `ChunkedWriteHandler`；`@Sharable` 单例复用；认证前 15s 超时驱逐。
   - **快慢路径分离**：心跳租约有效期内直返 EventLoop；`ConnectionManager` 断连远端 Redis I/O 移出分片锁；清理池扩容至 `max(4, cores)` + 50,000 队列；`LoginLeaseHeartbeatBuffer` Murmur3 抖动分散续租；`module-postoffice.yml` 周期复核调至 300s。
5. **重设计在线投递面（一期 M1M-05 与二期 M2M-01 均已代码落地）**：
   - 一期：`KICKOFF` 独立控制优先队列 + `CLAIM_BATCH`（64 条/批）+ 自适应退避（1–20ms）+ 独立控制线程 & 用户分片多 worker 并发投递；`DirectRedisOnlineRouteReader` 直读 Redis 路由；`delivery:pending` 终态 `HDEL event` + 10min TTL。
   - 二期：`GatewayPushServer`（`postoffice:5149`）与 `NettyGatewayPushTransport`（`postman`）建立按 `gatewayNode` 持久多路复用直连通道，确定性送达跳过 Redis 节点队列与 Kafka 回路，全节点确定性未命中立即触发离线推送，通道不可达/熔断时无缝回退节点队列。
6. **重设计 Kafka 吞吐模型（已完成，见 M1M-04）**：
   - 支持 `KAFKA_TRANSACTIONAL_SEND=false` 非事务幂等直发与 `KAFKA_SINGLE_CONSUMER_ACK_MODE=BATCH` 批提交；`KafkaTopicProperties.topicPartitions` 支持按 topic 独立声明分区数且 `.DLT` 自动继承；`IngressEventListener` 启用 `@QueueListener(groupByKey=false)` 整批透传。
7. **压缩 Redis 内存占用与控制事件成本（已完成，见 M1M-02 / M1M-05 / M1M-06 / M2M-02）**：
   - `uc:*` / `conv:maxSeq:*` 可配 7 天 TTL；`delivery:pending` 终态瘦身至 10min；集群 `idem:message-send` / `idem:ingress-message` 默认调优至 `900s`；`CHAT_DELIVERY` 确定性 `eventId` + 7 天 TTL；控制事件在线快路径全目标送达后 CAS 标记 `DELIVERED`，消除补偿轮询重复投递；`ControlEventDeliveryScheduler` 空扫指数退避；`ConversationSeqAllocator` 抖动指数退避。

### 第三阶段：存储分片、边缘安全与实测验收

8. **Mongo 分片与索引补齐（脚本与索引已落地 M2M-04，待真实 mongos 压测）**：补齐 `friendships`/`group_member`/`message_id_mapping` 复合索引，提供 `ensure-im-indexes.js` 与覆盖 `conversation_sequence`/`user_conversation_sync_point`/`device_conversation_delivery` 的 `enable-im-sharding.js`。
9. **边缘鉴权与限流（已完成，见 M2M-03）**：`api-server` 支持 `LocalAccessTokenVerifier` 本地 HS256 验签 + Redis 单 key 安全/会话直查（冷缓存/故障 fail-closed 回退 Dubbo）；限流拆分为 CGNAT 宽松边缘 IP + 登录后按 `userId` 独立限流。
10. **可观测性与 1M 长压/Chaos 验收（指标已补齐 M2M-04，待真实多机压测）**：已补齐连接数、业务队列深度/最大分片水位/拒绝率、Netty 堆外直接内存、EventLoop 待执行任务数、直连推流与 API 鉴权指标；真实多机 1M 长压与 Chaos 演练待在分布式环境执行。

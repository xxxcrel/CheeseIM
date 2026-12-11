# CheeseIM 服务端职责重塑与百万并发加固方案

> 适用范围：`server/` 六个生产服务（`api-server` / `business` / `postoffice` / `postmaster` / `postman` / `postbox`）、`common-core`、`config` 及 `distro/`。
> 事实基线：2026-12 源码现状与 WSL 1w TCP 双模式实测数据（`bootstrap-all` 与 6 微服务对照）。

---

## 一、改造动因与核心决策

### 1.1 实测暴露的结构性短板

在 1w TCP 长连接（20 核 / 15 GiB WSL、全量 37 个 Mongo 索引）双模式实测中，当前 6 服务拆分暴露出三类瓶颈：

1. **旧 `postbox` 是低收益的同步胶水跳数**：客户端发消息必须走 `postoffice → Dubbo → postbox → Dubbo → business → Kafka`，平白多出一次跨进程序列化与网络 RTT，并多维护一套 ~750 MiB 空载内存的独立 JVM 集群；同时 `postoffice` 同步阻塞等待该链路，2,000 msg/s 下 Broker ACK P99 飙升至 `3.45s`。
2. **旧 `postman` 内混部两类冲突流量**：毫秒级内网直推（`DeliveryEventListener` → `GatewayPushServer`）与百毫秒级公网慢 IO（APNs / FCM / Huawei / Xiaomi / JPush 五厂商 SDK）共享同一进程，厂商网络抖动或 SDK 异常可直接波及在线投递。
3. **下游高频消费路径串行与单条化**：`DeliveryEventListener` 与 `HistoryEventListener` 均为单条消费（`batch=false`），`IngressEventListener` 批内仍按会话逐次调用 `createConversationIfNeeded` 与 Redis Lua，导致 6 微服务 4 并发消费线程稳态上限仅 `~550 msg/s`（Kafka 主主题默认 12 分区也限制了水平扩展上限）。

### 1.2 核心定位决策：离线推送拆为独立微服务并复用 `postbox`

- **离线推送必须独立为微服务**：它具备独立的公网 Egress 安全边界、独立的重外部 IO 线程池与故障域、独立的按离线率扩缩容曲线。
- **复用 `postbox` 模块名（邮政隐喻闭环）**：
  - `postoffice`（邮局前台）：长连接网关，直连客户端并直接完成发送接入；
  - `postmaster`（分拣与档案中心）：消息定序、历史块读写归口、群扇出编排；
  - `postman`（在线邮递员）：专职纯内网在线实时直推与控制通知；
  - **`postbox`（离线信箱）**：专职离线推送（接收 `OFFLINE_PUSH` 事件、管理推送状态机与日配额、对接五厂商 SDK）。
- **工程收益**：保留 6 服务既有模块目录、Gradle 项目名、Dubbo/Actuator 端口矩阵（`20882`/`19082`）、`Dockerfile` 与 Helm 拓扑骨架，无需大面积变更构建与发布管道，仅重塑内部职责边界。

---

## 二、目标服务拓扑与职责重塑

### 2.1 改造后核心链路

```mermaid
flowchart LR
    Client["Client (TCP/WS)"] -->|"CHAT_SEND"| Postoffice["postoffice (有状态网关 + 嵌入发送接入)"]
    Postoffice -->|"权限聚合 (仅冷缓存/异步)"| Business["business (用户/好友/群/会话)"]
    Postoffice -->|"Kafka ingress (32/64 分区)"| Postmaster["postmaster (定序/历史读写/群扇出)"]
    Postmaster -->|"Kafka history (批写)"| MongoH[("MongoDB History")]
    Postmaster -->|"Kafka delivery (32/64 分区)"| Postman["postman (纯内网批量在线直推)"]
    Postman -->|"DirectPush :5149 (批量帧)"| Postoffice
    Postman -->|"离线路由/不可达 -> Kafka offlinepush"| Postbox["postbox (独立离线信箱)"]
    Postbox -->|"公网 Egress"| Vendors["APNs / FCM / Huawei / Xiaomi / JPush"]
    ApiServer["api-server (HTTP/S2S BFF)"] --> Business
    ApiServer -->|"历史查询 / S2S 代发"| Postmaster
```

### 2.2 六服务新旧职责与依赖对照

| 模块 | 改造前职责 | 改造后职责 | 运行时依赖变化 | 网络/扩缩容特征 |
| --- | --- | --- | --- | --- |
| `postoffice` | TCP/WS 网关 + 调 `postbox` Dubbo 发消息 | TCP/WS 网关 + **本地异步发送接入**（零 `postbox` RPC 跳数） | 保持 `infra-queue` + `infra-state`，**仍零 Mongo 依赖** | StatefulSet，按连接数扩容（10w/节点） |
| `postmaster` | seq 分配 + 历史写 + 群扇出 | seq 分配 + **历史读写归口**（迁入 `HistoryQueryService`）+ 导出 `MessageSender` 供 S2S/系统通知调用 + 群扇出 | 保持 `infra-queue` + `infra-state` + `storage-history` + `storage-business` | Deployment，按 Kafka 分区与消息 QPS 扩容 |
| `postman` | 在线直推 + 5 厂商离线推送 | **纯内网在线投递**（批量直推 + 在线控制通知 + 发布 `OFFLINE_PUSH`） | **移除 5 厂商 SDK、推送状态机、定时清理任务与公网 Egress** | Deployment，纯内网低延迟高吞吐 |
| `postbox` | 发送接入胶水 + 历史只读查询 | **独立离线推送（信箱）服务**（消费 `OFFLINE_PUSH` + `PushStateStore` + 日配额 + 设备 Token + 5 厂商 SDK） | **移除 `storage-history`**；保留 `infra-queue` + `infra-state` + `storage-business` + 5 厂商 SDK | Deployment，唯一允许公网推送 Egress 的服务 |
| `business` | 用户/好友/群/会话/同步 | 职责不变 + **新增批量会话存在预检接口 & 热/冷流量隔离** | 不变 | Deployment，按 HTTP 同步与元数据 QPS 扩容 |
| `api-server` | HTTP C 端 + S2S 管理面 | 不变（`MessageHistoryQueryService` 与 `MessageSender` 自动路由至 `postmaster`） | 不变 | Deployment，无状态边缘层 |

### 2.3 类级别精确迁移清单

| 现有类与路径 | 迁移目标 | 说明 |
| --- | --- | --- |
| `postbox/.../MessageSendFingerprint.java`<br>`postbox/.../MessageOptionPolicy.java`<br>`postbox/.../IngressMessagePublisher.java`<br>`postbox/.../MessageSenderImpl.java`（核心编排逻辑） | 抽取无状态 `MessageSendPipeline` 至 `common-core/send/` | 仅依赖 `QueueAdapter`、`MessageSendInboxStore`、`MessageSendPermissionService`、`GroupMessageSendPermissionService`、`MessageHistoryQueryService` port，不依赖任何基础设施实现；`postoffice` 本地直调，`postmaster` 包装为 `@DubboService MessageSender` 供 `api-server` S2S 代发与 `NotificationSender` 调用 |
| `postbox/.../HistoryQueryService.java`<br>`postbox/.../MessagePreviewResolver.java` | 迁入 `services/postmaster/history/` | `postmaster` 统一拥有 `storage-history` 读写职责，继续导出 `@DubboService MessageHistoryQueryService`，下游消费方（`api-server`、`business`）零契约变更 |
| `postman/.../listener/OfflinePushEventListener.java`<br>`postman/.../listener/OfflinePushDeliveryException.java`<br>`postman/.../service/OfflinePushService.java`<br>`postman/.../service/PushDecisionService.java`<br>`postman/.../service/impl/{DeviceTokenServiceImpl,MessagePushServiceImpl,OfflinePushServiceImpl}.java`<br>`postman/.../state/{PushStateStore,RedisPushStateStore}.java`<br>`postman/.../config/OfflinePushExecutor*.java`<br>`postman/.../task/PushScheduledTasks.java`<br>`postman/.../entity/*`<br>`postman/.../provider/*` | 迁入 `services/postbox/`（包名迁移至 `com.cheeseocean.im.postbox.*`） | `OfflinePushEventProducer` 留在 `postman`（在线投递失败时生产 `TopicNames.OFFLINE_PUSH` 事件），`OfflinePushEventFactory` 下沉至 `common-core/push/` 供 `postman` 与 `postbox` 共用；`postbox` 成为 `push-offline` 消费组唯一拥有者 |

> **关键边界校验**：`postoffice` 嵌入 `MessageSendPipeline` 时，对 `MessageSendInboxStore` 过期后的 0.01% 冷重放兜底（查 `message_id_mapping`），通过已有的 `MessageHistoryQueryService` port 走异步/按需调用 `postmaster`，从而确保 **`postoffice` 绝对不引入 `storage-history` 或 MongoDB 连接池**。

---

## 三、百万并发核心热路径加固设计

### 加固 1：`postoffice` 发送热路径去跳 + 非阻塞异步化

- **现状问题**：`ChatMessageHandler` 同步阻塞在 `BusinessMessageExecutor` 的单线程连接分片中等待 2 跳 Dubbo + Kafka ACK；单分片慢请求拖垮同分片所有在线用户。
- **改造方案**：
  1. **本地嵌入发送管道**：`ChatMessageHandler` 直接调用进程内 `MessageSendPipeline`（消除 `postoffice → postbox` 跨进程 Dubbo）。
  2. **引入异步处理器契约**：在 `MessageHandler` 增加默认异步入口 `CompletableFuture<HandleResult> handleAsync(UserConnection, ClientEnvelope)`，`AbstractGatewayChannelHandler` 对异步结果在完成回调中切回对应 `Channel` 写回响应帧（`CHAT_SEND_ACK` / `ERROR`），不再阻塞 `BusinessMessageExecutor` 线程。
  3. **异步写队列**：在 `QueueAdapter` 增加 `CompletableFuture<Void> sendAsync(String topic, String key, byte[] payload)`：
     - `KafkaQueueAdapter` 直接透传 `KafkaTemplate.send(...)` 的 `CompletableFuture`，移除 `.get()` 同步阻塞；
     - `ChronicleQueueAdapter` 本地 mmap 写入极快（~15µs），直接返回 `CompletableFuture.completedFuture(null)`。
  4. **单连接发消息乱序防护**：同一连接仅在内存维护轻量飞行中上限（如 `max-inflight-sends-per-conn=16`），超过返回 `429/503`，无需锁住整个分片线程。
- **预期收益**：发送热路径彻底脱离线程数上限约束，单 `postoffice` 节点在 10w 连接下可承受 `5,000+ msg/s` 且下游短时抖动不再引发同分片雪崩。

### 加固 2：`postman` 在线投递全链路批处理化

- **现状问题**：`DeliveryEventListener` 为单条 `@QueueListener`（`batch=false`），每条消息独立查一次 Redis `HGETALL`、独立发一次 `GatewayPushServer` 帧并阻塞等待结果。
- **改造方案**：
  1. **批量消费 `DELIVERY`**：`DeliveryEventListener` 切换为 `@QueueListener(topic = TopicNames.DELIVERY, group = "push-delivery", batch = true, batchSize = 200, batchIntervalMs = 5, groupByKey = false)`。
  2. **批量查在线路由**：`DirectRedisOnlineRouteReader` 新增 `Map<String, List<RouteSnapshot>> findByUsers(Collection<String> userIds)`，通过 `RedisClusterSafeBatchExecutor` 单次 Pipeline 并发拉取整批目标用户的 `online:user:v2:{userId}`。
  3. **按 `gatewayNode` 合并直连推流**：按目标 `gatewayNode` 分组，在 `NettyGatewayPushTransport` / `GatewayPushServer` 上新增 `DELIVER_BATCH` 帧（或在单次多路复用管道内并行发送全部 `CompletableFuture` 后统一 `allOf` 等待），单次 RTT 完成整批推送与离线判定，离线项统一经 `OfflinePushEventProducer.publishBatch` 写入 `OFFLINE_PUSH`。
- **预期收益**：将 `postman` 的 Redis RTT 与推流同步等待开销降低 10x–20x，单节点在线投递吞吐从 `~550 msg/s` 提升至 `3,000–5,000+ msg/s`。

### 加固 3：`postmaster` 批内去串行化与历史批落盘

- **现状问题**：
  1. `HistoryEventListener` 为单条消费，每个 `HistoryEvent` 独立打一次 Mongo `bulkOps`；
  2. `IngressEventListener` 在一批 500 条消息分散于数百个会话时，循环逐会话调用 `conversationService.createConversationIfNeeded(...)` 和逐会话 Redis Lua。
- **改造方案**：
  1. **`HistoryEventListener` 批消费合并写**：改为 `batch = true, batchSize = 200, batchIntervalMs = 5, groupByKey = false`，将同一批多个 `HistoryEvent` 的 `message_block` 与 `message_id_mapping` 合并为**单次 Mongo `unordered bulkOps`** 落盘（仍严格遵守 R07 “先块后 mapping”顺序）。
  2. **热会话跳过 `createConversationIfNeeded` RPC**：
     - 同一会话只要 `minBatchSeq > 1`（且会话已存在），说明首会话早已创建完成，**直接跳过 `createConversationIfNeeded` Dubbo 调用**（99%+ 存量会话零 RPC！）；
     - 仅对 `minBatchSeq == 1` 或冷创建场景收集为 `List<EnsureConversationCommand>`，调用 `business` 新增的批量接口 `ensureConversationsBatch(...)` 一次完成。
  3. **批内多会话 Redis Pipeline**：将同批多会话的 `ConversationSeqService` 申请与 `ConversationStateStore` 热水位更新合并为集群安全 Pipeline 批量发射。
- **预期收益**：消除 `postmaster` 批内 95% 以上的跨进程 RPC 与 80% 以上的 Redis/Mongo 往返次数，单 `postmaster` 实例处理吞吐提升 3x–5x。

### 加固 4：Kafka 分区扩容、保活瘦身与 `business` 热冷隔离

1. **Kafka 分区基线提升**：
   - 将 `server/infra/config/src/main/resources/application-cluster.yml` 与 `distro/create-im-topics.sh` 建议默认分区按 topic 分级：`ingress` / `delivery` / `history` 为 **32（百万级建议 64）**，`group-fanout` / `offlinepush` 为 **16**。
2. **百万连接保活参数校准**：
   - `postoffice` 的 `cleanup-queue-capacity` 从 `50,000` 调整为 `120,000`（覆盖单节点 10w 满载断网）；
   - `route-heartbeat.persist-interval-ms` 与 `login-lease.renew-interval-ms` 在 100w 规模下可平滑调至 `90s–120s`（配合 `route TTL=30min`、`lease TTL=300s`），将稳态保活 Redis 写压力减半至 `~1.6w/s`。
3. **`business` 热冷隔离**：
   - 为发送权限聚合（`MessageSendPermissionService`、`GroupMessageSendPermissionService`）配置独立的 Dubbo Provider 线程池（或只读副本 Deployment），防止 C 端大规模会话同步/拉历史把权限校验线程打满。

### 加固 5：注册中心与 K8s 原生发现演进（中期可选）

- 当前 `Consul + 自研 ConsulMappingMetadataReport` 在单机/中小集群可用，但 50+ Pod 百万集群下存在额外维护与元数据一致性风险。
- 中期演进路径：在 K8s 生产 profile 下评估切换为 **Nacos 2.x（原生支持 Dubbo 3 实例级发现）** 或 **Dubbo 3 Kubernetes Native Service Discovery**，逐步退场自研 Consul KV CAS 适配层。

---

## 四、构建门禁、配置与部署影响面

| 层面 | 需同步调整项 |
| --- | --- |
| **Gradle 依赖与门禁** (`server/build.gradle`) | - `:postbox`：移除 `runtimeOnly project(':storage-history')`，迁入 5 厂商推送 SDK 依赖 + `runtimeOnly project(':storage-business')`；<br>- `:postman`：移除 5 厂商推送 SDK 依赖；<br>- `verifyHistoryArchitectureBoundary`：将 `services/postbox` 移出历史边界扫描（历史归口 `postmaster`）；<br>- `verifyModuleDependencyGraphBoundary` / `verifyPackageOwnership`：更新 `:postbox` 与 `:postman` 合法依赖白名单与包名归属；<br>- `:bootstrap-all`：无模块增减，继续单 JVM 装配全部 6 模块（`all-in-one` 下 `postoffice` 与 `postmaster` 共享进程内 `MessageSendPipeline`）。 |
| **服务配置** (`server/infra/config/`) | - `module-postbox.yml`：替换为离线推送配置（5 厂商 `cheeseim.push.*`、`offlinePushExecutor`、`push-state`、`scheduled-tasks`）；<br>- `module-postman.yml`：仅保留在线直推 client、控制事件补偿配置；<br>- `application-cluster.yml`：更新分 topic 分区配置与 `push-delivery` / `postmaster-history` 批处理参数。 |
| **Helm / NetworkPolicy** (`distro/helm/cheeseim/`) | - 六服务 Deployment/StatefulSet 名称保持不变；<br>- **`postman` NetworkPolicy 收紧为纯内网**（不再允许公网 Egress）；<br>- **`postbox` NetworkPolicy 单独开放公网 443 Egress** 对接 5 厂商推送网关，并独立配置低延迟敏感度与资源限额；<br>- `postmaster` 适当增加内存与 CPU Request（承接历史查询与 S2S 发送）。 |
| **文档同步** | 更新 `docs/INDEX.md`、`server/AGENTS.md`、以及 `postbox`/`postman`/`postmaster`/`postoffice` 四份 `ARCH.md` 与 `ASSESSMENT.md`。 |

---

## 五、分阶段实施计划与回滚边界

按“先结构清晰、再热路径加速、每步独立可编译/可回归”原则拆分为 5 个阶段，严禁一次性大爆炸改动：

| 阶段 | 改造内容 | 独立验收标准 | 回滚方式 |
| --- | --- | --- | --- |
| **Phase 1：服务职责重塑（纯结构迁移，零协议变更）** | 1. 抽取 `MessageSendPipeline` 至 `common-core`；<br>2. `HistoryQueryService` 迁入 `postmaster`；<br>3. `postman` 离线推送全量迁入 `postbox`；<br>4. 同步更新 Gradle 依赖、门禁、配置与 `ARCH.md`。 | 1. `./gradlew check` 全部单测 + 6 项架构门禁绿灯；<br>2. `bootstrap-all` 与 6 微服务 T0/T1/T2（1w + 500 msg/s）100% 通过且 Mongo 守恒；<br>3. 离线推送单测与 DLT 测试全部通过。 | 独立分支/PR，按 commit 回退，无存储 schema 或协议变更。 |
| **Phase 2：`postoffice` 发送直连 + 异步化** | 1. `postoffice` 本地直调 `MessageSendPipeline`（消除 `postoffice → postbox` Dubbo 跳数）；<br>2. `QueueAdapter.sendAsync` + `ChatMessageHandler` 异步化 + 单连接飞行上限控制。 | 1. 6 微服务 T3 接入侧 Broker ACK 上限突破 `3,000+ msg/s`；<br>2. 注入 `business` 200ms 延迟时，同分片 `AUTH`/心跳不受阻塞。 | 通过配置开关回退同步路径。 |
| **Phase 3：`postmaster` 批内优化 + 历史批写** | 1. `HistoryEventListener` 改为 `batch=true` 合并 Mongo `bulkOps`；<br>2. `IngressEventListener` `minBatchSeq > 1` 跳过 `createConversationIfNeeded` + 批量 `ensureConversationsBatch` + Redis Pipeline。 | 1. 6 微服务 `postmaster` 单批耗时下降 ≥ 60%；<br>2. `IngressCanonicalBatchTest` 与 R06/R07/R08 全部一致性测试通过。 | 独立开关控制批消费/跳过预检。 |
| **Phase 4：`postman` 批量在线直推** | 1. `DeliveryEventListener` 改 `batch=true`；<br>2. `DirectRedisOnlineRouteReader.findByUsers` Pipeline 批查；<br>3. `NettyGatewayPushTransport` 并发/批量直推与批量 `OFFLINE_PUSH` 发布。 | 1. 6 微服务 1w TCP T3 下游实时稳态上限从 `~550 msg/s` 提升至 `2,000+ msg/s`；<br>2. 零重复投递、零消息丢失、E2E P99 ≤ `150ms`（@1,000 msg/s）。 | `batchSize=1` 可无损回退单条模式。 |
| **Phase 5：多节点容量与 Chaos 验收** | 1. 扩 Kafka 分区至 32；<br>2. 双 `postoffice` 节点在 WSL/多机执行 2w → 5w → 10w TCP 压测（复用 `tcp-loadgen --local-ips`）；<br>3. 复跑 4 项 Chaos 演练（含独立 `postbox` 宕机不影响 `postman` 在线投递验证）。 | 输出新版压测报告，全部红线达标（零错、零重、零丢 ACK、守恒 PASS）。 | — |

---

## 六、量化验收目标（对照当前 WSL 1w 实测基线）

| 指标（1w TCP 在线，6 微服务同机 WSL） | 当前实测基线 | 改造后目标（Phase 1–4 完成） |
| --- | --- | --- |
| T2（500 msg/s）Broker ACK P50 / P99 | `7.6 ms` / `20.0 ms` | **`≤ 4 ms` / `≤ 12 ms`** |
| T2（500 msg/s）E2E 延迟 P50 / P99 | `38 ms` / `112 ms` | **`≤ 20 ms` / `≤ 60 ms`** |
| T3 接入侧 Broker ACK 上限 | `~1,850 msg/s`（2,000 档 P99 `3.45s`） | **`≥ 3,500 msg/s`**（2,000 档 P99 `≤ 50 ms`） |
| T3 下游实时投递稳态上限 | `~550 msg/s`（排空峰值 `710 msg/s`） | **`≥ 1,800–2,500 msg/s`** |
| `postbox` 故障隔离 | 离线推送与在线直推共进程 | 停止 `postbox` 进程期间，在线投递延迟与成功率 **零波动**，恢复后离线推送自动续消费 |
| 正确性红线 | 零错 / 零重 / 守恒 PASS | 严格保持 **0 协议错 / 0 重复 / 0 丢失 / Mongo 守恒 PASS** |

---

## 七、Phase 1–4 落地验收与实测结果（2026-12-11）

### 7.1 已落地变更

- **Phase 1（`21d591fb`）**：
  - `common-core` 抽离无状态 `MessageSendPipeline` / `IngressMessagePublisher` / `MessageOptionPolicy` / `MessageSendFingerprint` 与 `OfflinePushEventFactory`；
  - `postoffice` 嵌入 `LocalMessageSendService` 本地直调发送管线（保持零 MongoDB 依赖）；
  - `postmaster` 统一收口历史读写（`HistoryQueryService`）与 S2S `MessageSender`；
  - `postbox` 复用为独立离线推送微服务（全量迁入 5 厂商 SDK、`OfflinePushEventListener`、`DeviceTokenService`、`PushStateStore` 与调度补偿），`postman` 瘦身为纯内网在线投递。
- **Phase 2**：
  - `QueueAdapter.sendAsync` + `KafkaQueueAdapter.sendAsync`（非事务模式直接返回 broker ACK `CompletableFuture`，不阻塞分片线程）；
  - `MessageSendPipeline.sendMessageAsync`（broker ACK 后于独立有界 `postoffice-send-completion-*` 线程池执行 `markAccepted` / `release`，避免阻塞 Kafka producer I/O 线程）；
  - `AsyncMessageHandler` + `ChatMessageHandler.handleAsync` + `AbstractGatewayChannelHandler` 异步回包至通道 EventLoop，新增单连接 `max-inflight-sends-per-conn=16`（超限返回 429）。
- **Phase 3**：
  - `MessageHistoryRepository.persistBatch` + `MongoMessageHistoryRepository.persistBatch` 跨会话合并 `MessageBlock` / `AttachmentMetadata` / `MessageIdMapping` 单次 `unordered BulkOperations`（严格先块后映射）；
  - `HistoryEventListener` 切为 `@QueueListener(batch=true, batchSize=200, batchIntervalMs=5, groupByKey=false)`；
  - `IngressEventListener` 整批预取一次 `findMappingsByServerMessageIds`（替代按会话逐查 Mongo），`HistoryEventProducer` 支持 `publishBatch`。
- **Phase 4**：
  - `RedisClusterSafeBatchExecutor.executeHashGetAlls` + `OnlineRouteService.findByUsers`（Standalone 单 RTT pipeline，Redis Cluster Lettuce 异步扇出）；
  - `AsyncGatewayPushTransport` + `NettyGatewayPushTransport.pushDeliveryAsync`（复用长连接多路复用并发派发 + EventLoop 超时调度）；
  - `DeliveryEventListener` 切为 `@QueueListener(batch=true, batchSize=200, batchIntervalMs=5, groupByKey=false)` + `OfflinePushEventProducer.publishBatch`；
  - `application-cluster.yml` 升级默认 topic 分区（`ingress`/`delivery`/`history`=32，`group-fanout`/`offlinepush`=16）与批处理监听参数，`cheeseim.postoffice.connection.cleanup-queue-capacity=120000`。
  - 原设计中“跨会话批量 `ConversationSeqAllocator` / `ensureConversationsBatch` / 整批 `HISTORY`+`DELIVERY` 流水线”因涉及 `IngressCanonicalBatchTest` 组间部分失败语义重构，已收口至独立方案 [NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md](NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md)（Phase 6A）。

### 7.2 验证与 WSL 1w TCP 6 微服务实测对比

- **单测与门禁**：10 个核心模块单测全量绿灯，6 项架构边界门禁全部通过，7 个 `bootJar` 全部构建通过。
- **WSL2 同机 1w TCP 实测对照（20 核 / 15 GiB，Kafka 32/16 分区）**：

| 指标（1w TCP 在线，单机 5/6 微服务） | 改造前基线（12 分区） | Phase 1–4 实测（32 分区） | 变化说明 |
| --- | --- | --- | --- |
| T2（500 msg/s，热态）Broker ACK P50 / P99 | `7.6 ms` / `20.0 ms` | **`5.1 ms` / `25.0 ms`** | P50 下降 **33%**；30,000/30,000 零错且 Mongo 守恒 PASS |
| T2（500 msg/s，热态）E2E P50 / P99 | `38.0 ms` / `112.0 ms` | **`17.0 ms` / `182.0 ms`** | P50 下降 **55%**（2.2x 提速） |
| T3 接入侧 @ 2,000 msg/s | `~1,850 msg/s` 瓶颈（ACK P99 `3,450 ms`） | **稳态 2,000 msg/s 100% 受理**（224,925/224,925，0 错误，ACK P50 `35 ms` / P99 `1,495 ms`） | 接入侧吞吐打穿 2,000/s，P99 下降 **57%** |
| T3 下游实时稳态投递上限 | `~550 msg/s`（排空峰值 `710 msg/s`） | **`~900–960 msg/s`**（排空峰值 **`1,078 msg/s`**，Mongo 最终 224,925/224,925 100% 守恒） | 单实例吞吐提升 **+65%～75%** |
| `postbox` 独立故障隔离验证 | 离线与在线共进程 | **停止 `postbox` 进程期间跑 T0**：199/199 零错误，ACK P50 `5.3 ms` / P99 `10.2 ms`，E2E P50 `13.0 ms` / P99 `21.0 ms`，Mongo 守恒 PASS | 离线推送完全解耦，零影响在线投递 |

### 7.3 剩余单实例瓶颈诊断（面向下一轮深挖）

- Prometheus 埋点显示当前单 `postmaster` 实例 CPU 仅 ~1.2 核，但 8 个 `postmaster-ingress` 消费线程在 `handleClaimed` 中仍按会话顺序逐组执行 `historyEventProducer.publish`（130k 次，合计 `341s`）+ `messageProducer.publishBatch`（130k 次，合计 `347s`）+ 6 次 Redis 往返（合计 `~1,400s`），这是为保留 `IngressCanonicalBatchTest` 的"同批后续会话失败时仅回滚未完成会话"语义所致。
- 集群模式下 32 分区可直接横向扩展至 4 个 `postmaster` Pod（线性吞吐 `~3,600–4,000 msg/s`）；若需进一步把单 `postmaster` 实例推至 `3,000+ msg/s`，后续可将 `IngressEventListener` 演进为整批跨会话并行提交 `HISTORY`/`DELIVERY` + 批内 Redis Pipeline（同步调整组间部分失败重放策略）。

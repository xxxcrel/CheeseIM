# CheeseIM 服务端性能瓶颈优化演进记录

> 本文记录 CheeseIM 服务端自 1w TCP 压测套件建立至六服务百万并发热路径改造完成期间的四轮性能演进、根因剖析、关键代码变更与同口径实测数据对比。

## 一、压测环境与同口径基线定义

- **宿主机环境**：单机 WSL2 Linux（20 逻辑核 / 16 GB RAM），全部中间件（MongoDB、Redis、Consul、Kafka KRaft）与 6 个微服务进程（`business`、`postmaster`、`postbox`、`postman`、`postoffice`、`api-server`）同机部署。
- **压测工具**：`server/perf/tcp-loadgen`（Go 原生 TCP Protobuf 压测器）与 `server/perf/tcp-1w/04-run-suite.sh`，每次自动采集前后 Prometheus 快照、系统 CPU/RSS 及 Mongo `message_id_mapping` 守恒校验。
- **核心基准用例**：
  - **T2 稳态**：10,000 活跃 TCP 连接，`500 msg/s × 60s`（`30,000 msgs`，开启 `deliveryAck=true`、单聊发件人自同步、15s drain）。
  - **T3 阶梯加压**：10,000 活跃 TCP 连接，`500:45s → 1000:45s → 1500:45s → 2000:45s`（`~224,930 msgs`，开启 `deliveryAck=true`、单聊发件人自同步、20s drain）。

---

## 二、优化后热路径架构

```mermaid
flowchart LR
    C["10k TCP Clients"] -->|"CHAT_SEND (Protobuf)"| PO1["postoffice<br/>BusinessMessageExecutor (40k queue)<br/>LocalMessageSendService (sendAsync)"]
    PO1 -->|"Kafka INGRESS (32p, lz4, linger=5ms)"| PM["postmaster<br/>IngressEventListener 5段整批管线<br/>(Seq批量EVALSHA + HISTORY/DELIVERY批发布)"]
    PM -->|"Kafka HISTORY (32p, fetch=25ms/32KB)"| H["postmaster-history<br/>BlockHistoryPersistenceService<br/>Mongo Unordered Bulk"]
    PM -->|"Kafka DELIVERY (32p, fetch=2ms/4KB)"| PN["postman<br/>DeliveryEventListener 批量路由<br/>NettyGatewayPushTransport (4-ch pool, 1MB/4MB)"]
    PN -->|":5149 持久多路复用 TCP"| PO2["postoffice<br/>GatewayPushServer (65k queue)<br/>RedisDeliveryDedupStore (Lettuce async EVALSHA)<br/>OnlineDispatcherImpl.dispatchMessageAsync"]
    PO2 -->|"CHAT_RECV + SelfSync"| C
    C -->|"CHAT_DELIVERY ACK"| PO3["postoffice statusExecutor"]
    PO3 -->|"Dubbo acknowledge (<1ms)"| B["business DeliveryStateServiceImpl<br/>Redis advance + DeliverySeqPersistenceWriter (15ms linger)<br/>DeliveryNotificationBatchDispatcher (15ms 合并高水位 + appendBatch)<br/>ControlEventDeliveredBatchWriter (updateMulti $in)"]
```

---

## 三、演进阶段与根因剖析

### 阶段 0：压测基建与单机 `all-in-one` Chronicle 分片并发化

- **代表提交**：`b49a7ee5`、`f7a90225`
- **背景与瓶颈**：建立 1w TCP 双模式（`bootstrap-all` vs 微服务）压测套件；早期 `all-in-one` 模式使用单分区 `ChronicleQueueAdapter` 轮询消费，单线程吞吐触顶且空闲等待延迟高。
- **关键改造**：`ChronicleQueueAdapter` 按 key 哈希分片并发消费，并引入写入唤醒机制降低尾延迟。

### 阶段 1（Phase 1–4 基线）：六服务重塑与基础批化

- **代表提交**：`21d591fb`、`8f7c024a`、`620c7cde`、`f1d859d1`
- **关键改造**：
  - 将离线推送从 `postman` 独立至 `postbox`（5 厂商 SDK 适配、推送状态机与设备 Token 管理），`postman` 收敛为纯内网在线投递调度。
  - `postoffice` 上行 `CHAT_SEND` 改为异步入队并增加单连接在途上限（`maxInflightSendsPerConn=16`）。
  - `postmaster-history` 合并跨会话 Mongo `BulkOperations`；`postman` 批量查询 Redis 在线路由并经 `:5149` 直连推流；核心 Kafka topic 扩至 32 分区。
- **实测表现（基线瓶颈）**：
  - **T2** 通过（`brokerAck P99=25ms`，`e2e P99=182ms`，`max=380.8ms`）。
  - **T3 失败**：`deliveryReceiveRate=61.49%`（`138,305/224,925`），`e2e P50=9.3s / P99=60s`；Stage 2（1,000/s）即开始积压，实测极限停留在 `~900–960 msg/s`。

### 阶段 2（Round 1）：百万并发审计 P0/P1 改造与现场压测纠偏

- **代表提交**：`332af7a6`、`cb92302f`、`0d86c567`、`d52dd00a`、`a644f490`
- **核心根因与改造**：
  1. **`postmaster` 跨会话五段式整批管线**（`cb92302f`）：
     - 新增 `ConversationSeqAllocator.allocateBatch` + `RedisConversationSeqCacheStore.allocateBatch`（单次 `EVALSHA` 批分配热会话 seq）、`ConversationStateStore.setConversationMaxSeqBatch`、`MessageProducer.publishGroupFanoutBatch`。
     - `IngressEventListener` 重构为五段式整批管线（聚合 seq 分配 → `HISTORY` 批发布 → 热水位批推进 → `DELIVERY`/`GROUP_FANOUT` 批发布 → `completeBatch`），并对 5 分钟新鲜窗口消息跳过 `message_id_mapping` 回查。
     - `KafkaQueueConfiguration` 完整透传 `spring.kafka.producer.*`（`batch-size=128KB`、`linger-ms=5`、`buffer-memory=64MB`、`compression-type=lz4`）；`UserMaxSeqPersistenceWriter` 队列扩至 `20,000`。
  2. **网关直推连接池与全异步下行**（`0d86c567`）：
     - `NettyGatewayPushTransport` 支持按 `userId` 哈希路由的每节点 4 连接池（`channelsPerNode=4`）与 O(1) `inFlightCount`。
     - `GatewayPushServer` 独立原生 `gateway-push-io` EventLoopGroup；`TcpEnvelopeCodecSupport` 增加 `DispatchPayload` 零分配快路径并消除每帧 `new ObjectMapper()`。
     - `OnlineDispatcherImpl.dispatchMessageAsync` + `DeliveryWriteFinalizer.awaitAndFinalizeAsync` 消除 100ms `writeFuture.await` 阻塞直推工作线程。
  3. **`postbox` / `business` 控制面加固**（`d52dd00a`）：
     - `FriendRelationServiceImpl` 增加 Redis 负缓存（10m）+ 有界 L1 短缓存（5s / 100k）与精确失效，热路径黑名单 Mongo 查询降至 **0**。
     - `OfflinePushEventListener` 批消费（`batchSize=100`、64 分区、并发 8）+ 批量在线路由复核；`CommonHttpConfig` 切换池化 JDK `HttpClient`；`ControlEventDeliveryScheduler` 增加 Redis 分布式轮询租约。
  4. **首轮压测现场暴露并修复的 4 项回归**（`a644f490`）：
     - **Lua 原生 `byte[]` 解码缺陷**：`RedisClusterSafeBatchExecutor.executeLuaBatch` 返回原生 `byte[]`，`RedisConversationSeqCacheStore.parseAllocateResult` 误用 `String.valueOf` 将 `owner` 解成 `[B@...`，导致 `installLua` 锁不释放、首轮 `postmaster` 触发 248 次 514ms 超时重试 → 改用 UTF-8 解码后失败数归零（`0`）。
     - **Standalone `openPipeline()` 建连风暴**：`LettuceConnection.openPipeline()` 每次批执行新建并销毁独立 Redis 连接 → `RedisClusterSafeBatchExecutor` 改为优先复用共享 `RedisClusterAsyncCommands` 多路复用。
     - **`DeliveryWriteFinalizer` 线程池过小**：异步化后 100% `commitDelivery` 汇入该池，原默认 2 线程造成超时熔断 → 改为动态 `max(8, CPU×2)`、`queue=50,000`。
     - **内部直推通道默认 64KB 写水位**：200 条批推瞬时触发 `channel_unavailable` → 提高内部写水位至 `1MB/4MB`，超时 `500ms`、熔断阈值 `20` / 恢复 `2s`。
- **实测跃升**：
  - **T2**：`brokerAck P99` 从 `25ms → 12ms`（**-52%**），`e2e P99` 从 `182ms → 40ms`（**-78%**），`direct_push` fallback 归零（`0/60,000`）。
  - **T3 首次通关**：`deliveryReceiveRate` 从 `61.49% → 100%`（`224,930/224,930`），Stage 3（1,500/s）达到 `99.6%` 实时送达（`e2e P99=255ms`）；但 Stage 3–4 暴露出 **`50,222` 次 `CHAT_DELIVERY` 503**（`status_queue_full`）。

### 阶段 3（Round 2）：消除 `CHAT_DELIVERY` 503 与 Mongo 碎写放大

- **代表提交**：`933bf8a0`
- **Prometheus 剖析定位**：Round 1 T3 中 `174,708` 次 `CHAT_DELIVERY` 触发了 `1,007,634` 次 `business` Mongo 操作（`563.0s`）：
  - `ConversationControlEventRepositoryImpl.appendIdempotently` 单条执行 4 次同步 Mongo 往返（`findById` + `findAndModify(cursor)` + `upsert` + 再次 `findById`）。
  - `DeliveryStateServiceImpl.acknowledge` 在同步 Dubbo 线程上串行执行 outbox 落库 + Dubbo `ControlNotificationDispatcher` + `markDeliveredDirectly`，阻塞 `postoffice` `statusExecutor`。
  - `ShardedAsyncBatchWriter.pollNextBatch` 无聚合等待窗，唤醒即单条刷盘（`device_conversation_delivery` 均批 1.25，`user_conversation_sync_point` 均批 ~3）。
  - `KafkaQueueAdapter.subscribeBatch` 忽略 `batchIntervalMs`，`fetch.min.bytes=1` 导致 `ingress`/`history` 均批仅 3.1–3.6 条。
- **关键改造**：
  - `ConversationControlEventRepositoryImpl`：按分片本地预留 `256` 游标号段（`findAndModify` 降 99.6%），并改为 `insert` 快路径（仅 `DuplicateKeyException` 时回查 `findById`，`find` 降 100%）。
  - `DeliveryStateServiceImpl`：将发件人送达通知下沉至有界异步线程池，释放 `acknowledge` 同步返回路径。
  - `ShardedAsyncBatchWriter`：在 `pollNextBatch` 增加默认 `15ms` 微批聚合窗口。
  - `KafkaQueueAdapter`：透传 `batchIntervalMs` 至 `fetch.max.wait.ms` 与 `fetch.min.bytes`。
- **实测跃升**：
  - **T3 `serverErrors` 从 `50,222 → 0`（清零）**，全部 224,955 条送达回执完整进入下游；`business` Mongo 总操作数下降 **66.0%**（`1,007,634 → 342,353`），总耗时下降 **50.2%**（`563.0s → 280.3s`）。
  - 新暴露瓶颈：全量回执流入后，下行总投递升至 ~6,000/s，`postoffice` 同步 `claimDelivery`/`commitDelivery` Redis Lua RTT 使 `postman` `direct_push` 均耗升至 `101.6ms`（`40,381` 次 fallback），`business` 控制事件仍有 `179.6k` `insert` + `123.3k` `markDeliveredDirectly` `update`。

### 阶段 4（Round 3）：`postoffice` 全异步去重与 `business` 控制事件全链路批化

- **代表提交**：`8264c83e`、`8f543794`
- **关键改造**：
  1. **`postoffice` 下行去重零阻塞化**（`8264c83e`）：
     - `DeliveryDedupStore` / `RedisDeliveryDedupStore` 新增 `claimAsync` / `commitAsync` / `abortAsync`，复用 Lettuce 共享异步连接执行 `EVALSHA` + `NOSCRIPT` 回退。
     - `OnlineDispatcherImpl.dispatchMessageAsync` 与 `DeliveryWriteFinalizer.awaitAndFinalizeAsync` 全程编排非阻塞 `CompletableFuture`，`gateway-push-worker-*` 仅做微秒级提交。
     - `GatewayPushServer` `:5149` 服务端写水位同步提升至 `1MB/4MB`、工作队列扩容至 `65,536`；`ServerProperties.BusinessConfig.queueCapacity` 默认升至 `40,000`。
  2. **`business` 控制事件双端批写与高水位合并**（`8f543794`）：
     - `ConversationControlEventRepositoryImpl` 新增 `appendBatch`（单次 `BulkOperations.UNORDERED` 批插）与 `markDeliveredDirectlyBatch`（单次 `updateMulti($in)`）。
     - 新增 `DeliveryNotificationBatchDispatcher`（按 `recipient:device:conv` 在 15ms 窗口内合并最大单调 `deliveredSeq`，整批 `appendBatch` 并派发）与 `ControlEventDeliveredBatchWriter`（15ms 批刷 `markDeliveredDirectlyBatch`）。
     - `KafkaQueueAdapter` 按低延迟/异步历史分档配置 `fetch.min.bytes`（`ingress`/`delivery` 为 `2ms / 4KB`，`history` 为 `25ms / 32KB`）。
- **实测跃升**：
  - **`postman` `direct_push` 均耗从 `101.6ms → 8.84ms`（11.5× 提速），fallback 从 `40,381 → 0`（0.00%）**。
  - **`business` Mongo 总操作数从 `1,007,634`（Round 1）累计压降至 `72,683`（-92.8%，13.9× 削减），耗时从 `563.0s → 127.1s`（-77.4%）**。
  - **T3 Stage 4（2,000/s）实时送达率跃升至 `83.4%`（`75,071/89,980`），全程 `e2e P50=153ms`、`P99=10.05s`（较基线降 83.3%），Drain 前 8s 内全部排空，0 错误、100% 守恒**。

---

## 四、同口径实测总表（WSL2 1w TCP 微服务）

### 4.1 T2 稳态对比（10,000 连接，`500 msg/s × 60s = 30,000 msgs`）

| 指标 | Phase 1–4 基线 (`140540`) | Round 1 (`184203`) | Round 2 (`212832`) | Round 3 (`214530`) |
| --- | ---: | ---: | ---: | ---: |
| 结果 / Mongo 守恒 | `PASS` / `PASS` | `PASS` / `PASS` | `PASS` / `PASS` | **`PASS` / `PASS`** |
| 送达率 / 自同步 / 错误 | `100%` / `100%` / `0` | `100%` / `100%` / `0` | `100%` / `100%` / `0` | **`100%` / `100%` / `0`** |
| Auth P50 / P99 | — | `0.5` / `1.8 ms` | `0.7` / `2.0 ms` | **`0.8` / `2.2 ms`** |
| Broker ACK P50 / P99 / Max | `5.1` / `25` / `71.2 ms` | `7.8` / **`12`** / **`28.8 ms`** | `9.2` / `16` / `33.4 ms` | `9.4` / **`16`** / `36.9 ms` |
| E2E 投递 P50 / P95 / P99 / Max | `17` / `87` / `182` / `380.8 ms` | `23` / **`33`** / **`40`** / **`63.5 ms`** | `35` / `47` / `53` / `80.6 ms` | `29` / **`42`** / **`49`** / `80.6 ms` |
| `direct_push` fallback | — | **`0`** (`0.00%`) | **`0`** (`0.00%`) | **`0`** (`0.00%`) |

### 4.2 T3 阶梯加压对比（10,000 连接，`500→1000→1500→2000 msg/s × 45s`，`~224,930 msgs`）

| 指标 | Phase 1–4 基线 (`140726`) | Round 1 (`184329`) | Round 2 (`212958`) | Round 3 (`215808`) | 基线 → Round 3 |
| --- | ---: | ---: | ---: | ---: | --- |
| 综合结果 / Mongo 守恒 | **`FAILED`** | `PASS` / `PASS` | `PASS` / `PASS` | **`PASS` / `PASS`** | 100% 守恒 |
| 送达率 `deliveryReceiveRate` | `61.49%` (`138,305`) | `100.00%` | `100.00%` | **`100.00%` (`224,930`)** | **+38.51 pp** |
| `serverErrors`（503 等） | `0`（积压丢单） | `50,222` | `0` | **`0`** | 零错误 |
| Stage 2 (`1,000/s`) 实时送达 | `85.0%` (`38,212`) | `100.0%` (`44,977`) | `99.9%` (`44,961`) | **`99.9%` (`44,940`)** | 满速无积压 |
| Stage 3 (`1,500/s`) 实时送达 | `56.0%` (`37,761`) | `99.6%` (`67,224`) | `99.5%` (`67,124`) | **`99.7%` (`67,253`)** | **1,500/s 稳态满速** |
| Stage 4 (`2,000/s`) 实时送达 | `25.5%` (`22,926`) | `50.0%` (`44,941`) | `34.4%` (`30,946`) | **`83.4%` (`75,071`)** | **3.3× 实时吞吐** |
| 全程 E2E 均值 | `>15,000 ms` | `4,093 ms` | `7,763 ms` | **`1,780 ms`** | **-88%+** |
| 全程 E2E P50 / P95 / P99 | `9.3s` / `58.6s` / `60.0s` | `177ms` / `21.4s` / `25.6s` | `250ms` / `32.5s` / `37.7s` | **`153ms` / `8.2s` / `10.05s`** | **P50 -98.4%，P99 -83.3%** |
| 全程 E2E Max | `86,921 ms` | `29,522 ms` | `45,467 ms` | **`13,552 ms`** | **-84.4%（6.4×）** |

### 4.3 T3 核心中间件与内部通道 Prometheus 指标演进

| 指标（T3 单轮增量） | Round 1 (`184329`) | Round 2 (`212958`) | Round 3 (`215808`) | 变化（R1 → R3） |
| --- | ---: | ---: | ---: | --- |
| `business` Mongo 总操作数 | `1,007,634` | `342,353` | **`72,683`** | **-92.8%（13.9×）** |
| `business` Mongo 总耗时 | `563.04 s` | `280.29 s` | **`127.11 s`** | **-77.4%** |
| `conversation_control_event` `find` | `349,416` (`157.9s`) | `0` (`0.0s`) | **`0` (`0.0s`)** | **-100.0%** |
| `conversation_control_event_cursor` `findAndModify` | `174,708` (`91.3s`) | `696` (`0.59s`) | **`812` (`0.65s`)** | **-99.5%** |
| `conversation_control_event` `insert` | — | `179,554` (`126.6s`) | **`21,175` (`22.6s`)** | **-88.2%（较 R2）** |
| `conversation_control_event` `update` | `323,586` (`212.8s`) | `123,329` (`105.8s`) | **`20,151` (`49.4s`)** | **-93.8%** |
| `device_conversation_delivery` `update` | `139,924` (`94.1s`) | `28,774` (`41.8s`) | **`30,534` (`54.4s`)** | **-78.2%** |
| `user_conversation_sync_point` `update` | `110,303` (`96.9s`) | `33,808` (`61.1s`) | **`33,537` (`68.7s`)** | **-69.6%** |
| `message_block` + `message_id_mapping` `update` | 各 `71,797` | 各 `52,110` | **各 `46,750`** | **-34.9%** |
| `postman` `direct_push` 平均耗时 | `67.3 ms` | `101.6 ms` | **`8.84 ms`** | **-86.9%（较 R2 11.5×）** |
| `postman` `direct_push` fallback 数 | `29,932` (`6.2%`) | `40,381` (`8.1%`) | **`0` (`0.00%`)** | **-100.0% 清零** |

---

## 五、关键工程经验与后续演进方向

### 5.1 本轮沉淀的工程原则

1. **避免在热路径假设 Spring Data Redis `openPipeline()` 零成本**：`LettuceConnection` 默认 `shareNativeConnection=true`，调用 `openPipeline()` 会为每次批处理新建/销毁独立 TCP 连接；批量命令应直接复用 `RedisClusterAsyncCommands` 异步多路复用。
2. **原生 `EVALSHA` 返回需显式解码 `byte[]`**：经 `RedisClusterSafeBatchExecutor.executeLuaBatch` 或 `RedisClusterAsyncCommands.evalsha` 返回的 bulk string 为原始 `byte[]`，禁止直接 `String.valueOf`。
3. **异步化必须核对全部下游承接池与水位**：将同步逻辑转为异步回调后，原为“低频回退”配置的小线程池（如 `DeliveryWriteFinalizer` 原 2 线程）与 Netty 默认 `64KB` 写水位会立刻暴露为新瓶颈。
4. **单调高水位与幂等状态天然适合微批合并**：`deliveredSeq`、`userMaxSeq`、`markDeliveredDirectly` 均满足幂等/单调覆盖语义，15ms 微批聚合可将单条 Mongo RTT 压缩 5–10× 且不破坏持久性契约。

### 5.2 后续继续突破单机 2,000+ msg/s 与多节点扩展的候选点

1. **网关直推帧二进制化与批帧合并**：`GatewayPushFrame` 当前在 `:5149` 上逐条 JSON 编解码；切为 Protobuf 批帧（`GatewayPushBatchReq`）可进一步降低 `postman` / `postoffice` 的 CPU 与 GC 分配。
2. **单聊权限校验 L1 短 TTL 缓存（网关侧）**：当前每条 1v1 `CHAT_SEND` 需经 `postoffice → business` 同步 Dubbo 调用校验接收方状态与黑名单；可在网关侧引入短 TTL（如 3–5s）本地缓存并接入拉黑/封禁广播失效，进一步削减 2,000+ msg/s 下 `CHAT_SEND` 上行 RT。
3. **多节点横向扩缩容实测**：当前 WSL2 单机已将全部 6 服务 + 4 中间件同机跑至高 CPU 利用率；下一阶段应在独立中间件 + 多实例 `postoffice` / `postmaster` / `postman` / `business` 集群环境中验证 5w / 10w / 100w 连接线性扩展与故障切换。

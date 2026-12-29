# postman/ARCH.md — 纯内网在线投递服务事实快照

> 纯内网在线投递执行（`DELIVERY` 批消费 → `GatewayPushServer` 并发直连推流）+ 在线控制通知补偿 + `OFFLINE_PUSH` 批量生产。
> 核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)；五厂商离线推送由独立服务 `postbox` 承担（见 [postbox/ARCH.md](../postbox/ARCH.md)）。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `DeliveryEventListener` | `listener/DeliveryEventListener.java` | 批量消费 `TopicNames.DELIVERY`（`batch=true, batchSize=200, batchIntervalMs=5, groupByKey=false`），整批查路由、并发直推目标网关，离线时批量发布 `OFFLINE_PUSH` 交由 `postbox` |
| `NettyGatewayPushTransport` / `LocalAwareGatewayPushTransport` | **在 common-core**（`gateway/`） | 实现 `AsyncGatewayPushTransport`：远程节点按 `gatewayNode` 维护持久多路复用连接、端点缓存、断链/超时分离断路器（AIMD 限流 + `HALF_OPEN` 单探针）；同 JVM（`all-in-one`）命中本地节点经 `LocalGatewayDeliveryHandler` 零回环异步直派 |
| `OnlineRouteService` / `RedisOnlineRouteService` | **在 common-core / infra-state** | 集群安全的在线路由查询与批量 `HGETALL`（Standalone 单 RTT pipeline / Redis Cluster 异步命令） |
| `OfflinePushEventFactory` | **在 common-core**（`push/OfflinePushEventFactory.java`） | 规范 `OfflinePushEvent` 唯一构造入口（`postman` 生产与 `postbox` 消费共用） |
| `OfflinePushEventProducer` | `sender/OfflinePushEventProducer.java` | 经 `QueueAdapter.send` / `sendBatch` 将离线事件序列化为 Protobuf 字节发布至 `TopicNames.OFFLINE_PUSH` |
| `OnlineDispatcherImpl` | **在 postoffice**（`postoffice/api/OnlineDispatcherImpl.java`） | 单机或禁用直推时的降级本地/Dubbo 投递执行 |
| `ControlNotificationDispatcherImpl` | `delivery/ControlNotificationDispatcherImpl.java` | 按 `gatewayNode` 通过 `NettyGatewayPushTransport` 跨节点直推已读/撤回/输入中控制通知；`dispatchBatch` 合并批量 Redis 路由查询并按节点合帧并发直推 |
| `ControlEventDeliveryScheduler` | `task/ControlEventDeliveryScheduler.java` | 构造器直注本地 `ControlNotificationDispatcher` 与可选 `OnlineRouteService`，多桶分片（cluster 默认 16 桶、500ms 周期、每批 200 条）批量 `claimBatch` 领取 `conversation_control_event` 并批量 `markDeliveredBatch` 收敛，通过原子 Lua 释放轮询锁；整桶批量预检在线路由并复用预加载路由直调 `dispatchBatchWithPreloadedRoutes`，预加载的路由全部失效时按用户驱逐缓存并最多直读重试一次，全部目标离线时首轮直接收敛 `DELIVERED`（离线端经 `/control-events` 游标补齐）；不触发离线推送 |

## 2. 批量在线投递链路

`DeliveryEventListener.deliverBatch(List<Message>)`（6 阶段拆分 + `RequeueDecision`）：
1. 汇总整批接收方与单聊发件同步方（`shouldSyncSenderOnline`）的去重 `userId` 集合，经 `OnlineRouteService.findByUsers` 批量查询在线路由（2s 进程内正向缓存，空结果不缓存）（无直连路由存储时按接收方与发件同步方隔离回退 `onlineRouteQueryService.findByUser`）；
2. 按 `gatewayNode` 分组，经 `AsyncGatewayPushTransport.pushDeliveryAsync` 并发发出整批所有目标节点的直连推流请求至目标 `GatewayPushServer`（默认端口 `5149`）；`gatewayNode` 为空或禁用直推时降级调用 `OnlineDispatcher.dispatchMessage`；
3. 收敛每条消息的节点结果：
   - 任一目标节点返回 `DELIVERED` 即完成在线投递；若另一个节点明确报告连接失效，驱逐该用户的本地路由缓存。网关仅上报节点级结果，同节点内部分失效可能不可见。若多端同时存在其他节点瞬态失败，不触发重投与离线推送（避免重复提醒已送达端），显式记录 `cheeseim.delivery.retry{action=partial_node_gap}` 等待缺口端重连补拉；
   - 全部节点确定性失联（无路由、`NO_CONN` / `UNWRITABLE` / `endpoint_missing`）且 `needOfflinePush=true` 时收集为离线事件，批末经 `OfflinePushEventProducer.publishBatch` 一次性发布 `TopicNames.OFFLINE_PUSH`；
   - 若无节点送达且存在可重试瞬态故障：统一基于类型化 `GatewayPushFailureReason` 决策重试预算（节点不可达 `CIRCUIT_OPEN`/`CHANNEL_UNAVAILABLE`/`TRANSPORT_UNAVAILABLE` 上限 1 次，其余默认 3 次，且受 10s 累计重投时限约束），经有界退避（50ms 起步、上限 400ms）后同步定向重投至 `TopicNames.DELIVERY` 并保留原会话/群分区键与消息身份，超限转 `OFFLINE_PUSH` 兜底；无队列重投能力或定向发布失败时，背压类失败做一次有界退避就地重试（熔断按剩余时长 + 50ms，上限 `1200ms`），仍失败才抛出 `IllegalStateException` 交由队列容器整批重放/DLT；
4. 单聊发件人在线同步采用异步回调收口告警，不阻塞接收方主投递线程。

DELIVERY 采用类型化 ProtoQueueMessage 载荷，重投及移除内部重试计数后的网关投递请求均保留 `gatewayRecvAtMs`。

## 3. 群投递与去重边界

- 写扩散群消息由 `postmaster` 的 `GroupFanoutEventListener` 按成员切片写入 `TopicNames.DELIVERY`（每条已带成员 `receiverId`），`DeliveryEventListener` 统一按 `receiverId` 投递；超级群走读扩散，不进入 `DELIVERY`。
- 节点侧在线去重由 `postoffice` 的 `OnlineDispatcherImpl` + 进程本地 `LocalDeliveryDedupStore`（按 `connectionId` 维度去重，不写入 Redis）完成，仅当 Netty `ChannelFuture` 写成功时提交。

## 4. 配置

独立启动类 `PostMan` 加载 `application-postman.yml`，由该配置导入 `modules/postman.yml`：
- 直连推流客户端：`cheeseim.direct-push.client.*`（`enabled=true`、`request-timeout-ms=500`、`connect-timeout-ms=500`、`endpoint-cache-ttl-ms=10000`、`circuit-breaker-failure-threshold=20`、`timeout-circuit-breaker-failure-threshold=40`、`circuit-breaker-open-ms=2000`）；
- 队列消费组：`push-delivery`（默认并发 `3`，cluster 默认 `8`；`batch-size=200`、`batch-interval-millis=5`）；
- 控制事件补偿：`cheeseim.control-event.delivery`（默认每秒扫描、每次 100 条、30s claim lease、最多 3 次在线投递、连续空扫 `1→2→4→7` 周期指数退避，64 cursor shard 轮转扫描）；
- Actuator + Prometheus（管理端口 `19083`）；无公网厂商 SDK 依赖，仅需内网访问。

## 5. 改动评估 checklist

- [ ] 改在线 dispatch 契约必须同步 `postoffice` `OnlineDispatcherImpl` 与 `GatewayPushServer`
- [ ] 改 `OfflinePushEvent` 结构必须同步 `common-core` `OfflinePushEventFactory` 与 `postbox` `OfflinePushEventListener`
- [ ] 跨节点去重状态必须落 Redis，禁止本地 Set/Map

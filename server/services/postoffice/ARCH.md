# postoffice/ARCH.md — 网关事实快照

> TCP/WS 长连接网关 + 本地异步发送接入 + 在线路由 + 连接管理 + 心跳 + 踢下线。独立进程入口为 `PostOffice`（加载 `application-postoffice.yml`）。
> 核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)，二进制协议见 [docs/TCP_PROTOCOL.md](docs/TCP_PROTOCOL.md)，全景架构见 [ASSESSMENT.md](../../docs/architecture/ASSESSMENT.md)。

## 1. 端口与协议

| 协议 | 端口 | path | 编码 |
| --- | --- | --- | --- |
| TCP | 5148 | – | Protobuf（`TcpEnvelopeCodecSupport`） |
| WS | 5147 | `/ws` | Protobuf Binary WebSocket Frame |
| TLS | 可选 | – | 见 `modules/postoffice.yml` |

TCP/WS 共用 `ProtoClientEnvelope` / `ProtoServerEnvelope`；异步在线投递同样经 `ProtoEnvelopeMapper` 编码为 Binary Frame，不再存在 JSON 命令体分支。

TCP/WS frame 默认限制 64 KiB；`ChatSendMessageHandler` 在 Protobuf 解析前限制 envelope body，并按内容类型限制 content：文本 16 KiB、自定义 64 KiB、富媒体 metadata 32 KiB、其他 32 KiB。所有阈值在 `modules/postoffice.yml` 可通过环境变量覆盖。已读只允许 typed `CHAT_READ`。

`CHAT_SEND` 只允许 TEXT/IMAGE/VOICE/VIDEO/FILE/LOCATION/CUSTOM。网关覆盖 sender/source/platform，并清除 options/serverMsgId/time/status/seq 等服务端字段；客户端不能伪装 SYSTEM/ADMIN、系统通知或改变历史/投递策略。`ChatSendMessageHandler` 实现 `AsyncMessageHandler`，直接经 `GatewayMessageSender`（包装 `common-core` `MessageSendPipeline.forGateway` 非阻塞异步权限阶段，不注入历史仓储）完成前置内容过滤、单聊经 `SingleChatPermissionBatcher` 异步单飞/微批调用 `postbook` `checkBatch`（群聊走短 TTL 缓存代理）、确定性 `serverMsgId` 派生与 `QueueAdapter.sendAsync` 非阻塞发布；前置准备在独立有界线程池（`postoffice-send-prepare-*`，默认队列容量 `8000`、排队超时 `1500ms`，满载或超时快失败返回 `1902 SERVICE_UNAVAILABLE`）执行，broker ACK 回调零阻塞 I/O，直接内联完成响应构造并切回通道 EventLoop 回写 `CHAT_SEND_ACK` / `ERROR`，保持 `postoffice` 零数据库依赖。网关接收时间由服务端采集，经 INGRESS 内部队列的 ProtoQueueMessage 传递。单连接在途异步发送受 `max-inflight-sends-per-conn`（默认 16）限制，单连接在途状态回执受 `max-inflight-status-per-conn`（默认 32）限制，超限直接返回 `1006 RATE_LIMITED`。全网关协议错误统一经 `GatewayErrorMapper` 输出（TCP 命令 `90` / WS `ProtoServerEnvelope.error`），由 `ErrorMessageResolver` 填充安全英文默认提示。

网关通过 `ImTokenAuthenticator` 本地执行 IM Token HS256 验签（支持 `secret` / `previousSecret` 双密钥平滑轮换）并单次查询 Redis `TokenRevocationStore`，零跨进程认证 RPC。`ProtoAuthRequest` 字段 1 承载 IM Token；同一 `(userId, deviceId, platform)` 在已认证连接上重发 `AUTH` 帧可原地刷新 `jti` 与过期时间。

## 2. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `NettyTransportSupport` | `server/NettyTransportSupport.java` | 原生 Epoll（含 `SO_REUSEPORT`）/ KQueue / NIO 自动探测、TCP/WS/直连推流共享 EventLoopGroup，并绑定 `PooledByteBufAllocator` 堆外/堆内内存与 EventLoop 任务数指标 |
| `GatewayPushServer` | `push/GatewayPushServer.java` | 内部直连推流 Netty TCP 服务端（默认端口 `5149`，默认启用），按 `requestId` 多路复用在线投递与多线程跨节点踢线控制池，集群模式强制校验非空 `authToken`，并向 Redis 注册 `gateway:push:node:{nodeId}` 心跳地址 |
| `PostOfficeGatewayPushConfiguration` | `push/PostOfficeGatewayPushConfiguration.java` | 暴露同 JVM `LocalGatewayDeliveryHandler`（供 `standalone` 进程内零回环直派）与 `LocalAwareGatewayPushTransport`（底层 `NettyGatewayPushTransport` 无锁 CAS 异步建连合并）跨节点踢线客户端 |
| `AbstractGatewayChannelHandler` | `server/AbstractGatewayChannelHandler.java` | TCP/WS 共享的通道生命周期、空闲驱逐、认证超时、背压、按连接分片分发与 `AsyncMessageHandler` 异步回包基类；`WsServerHandler` 在 `channelActive` 即注册待认证连接配额，`TcpEnvelopeDecoder` 遇到非法魔数/版本/长度立即断开连接 |
| `MessageHandlerRegistry` | `handler/MessageHandlerRegistry.java` | 命令处理器注册表，启动期发现重复命令时 fail-fast 抛出异常 |
| `GatewayMessageSender` | `handler/GatewayMessageSender.java` | 网关上行消息发送器，基于 `MessageSendPipeline.forGateway`（挂载 `SingleChatPermissionBatcher` 非阻塞单聊权限阶段）执行异步发送编排（无历史库依赖）；群聊维持短 TTL 放行 L1 缓存（含抖动与局部驱逐，跨版本或群类型变更时作废旧条目并整组回源 `postbook`，禁止 `Math.max` 混用版本）；`postoffice-send-prepare-*` 池强制有界队列（默认 `8000`）与排队等待超时（默认 `1500ms`），满载或超时快失败返回 `1902 SERVICE_UNAVAILABLE`；broker ACK 回调零阻塞 I/O，直接内联完成响应构造交回 EventLoop |
| `SingleChatPermissionBatcher` | `handler/SingleChatPermissionBatcher.java` | 单聊发送权限非阻塞 L1 缓存 + `ConcurrentHashMap` single-flight 去重 + 有界异步微批聚合器（默认 `batch-size=128`、`linger-ms=4`、`queue-capacity=8000`、`max-inflight=16`、`max-wait-ms=1500`），批量调用 `MessageSendPermissionService.checkBatch`，严禁 `.join()` 阻塞 `send-prepare` 线程；仅缓存放行结果，拦截/异常 fail-closed，满载或超时快失败返回 `1902` |
| `StatusReceiptBatcher` | `handler/StatusReceiptBatcher.java` | `CHAT_DELIVERY` / `CHAT_READ` 有界异步微批聚合器（默认 `batch-size=256`、`linger-ms=8`、`queue-capacity=8000`、`max-inflight=16`、`max-wait-ms=1500`），按位置 1:1 映射独立 `CompletableFuture` 批量调用 `DeliveryStateService.acknowledgeBatch` / `ReadStateService.acknowledgeBatch`，队列满载或等待超时快失败返回 `1902` |
| `AsyncMessageHandler` | `handler/AsyncMessageHandler.java` | 异步消息处理器扩展接口，由 `ChatSendMessageHandler`、`ChatDeliveryMessageHandler` 与 `ChatReadMessageHandler` 实现以避免阻塞业务分片/状态线程 |
| `ConnectionManager` / `LocalConnectionRegistry` / `RemoteConnectionCleanupBatcher` | `connection/ConnectionManager.java`<br>`connection/LocalConnectionRegistry.java`<br>`connection/RemoteConnectionCleanupBatcher.java` | `LocalConnectionRegistry` 持纯内存连接索引、节点连接配额与分片锁；`RemoteConnectionCleanupBatcher` 提供 `<=4` 分片有界微批队列（总容量 120,000、单批 500、15ms 聚拢），以轻量值对象（含 `LOCK_BUSY` 延迟摘除折叠）批量注销路由与释放租约；`ConnectionManager` 编排认证提升、非阻塞跨节点驱逐（与清理线程解耦）、停机分块批清理与下行写入 |
| `OnlineRouteService` / `RedisOnlineRouteService` | `common-core` port + `infra-state` (`route/RedisOnlineRouteService.java`) | 在线路由注册/批量刷新/踢下线（**Lua 原子脚本** + `RedisClusterSafeBatchExecutor` 集群安全 `EVALSHA` 批刷） |
| `OnlineDispatcherImpl` | `delivery/OnlineDispatcherImpl.java` | Dubbo/本地投递入口，仅执行本节点本地 dispatch；配合 `LocalDeliveryDedupStore` 执行进程内有界原子投递去重（零 Redis 访问） |
| `LocalKickoffExecutor` | `kickoff/LocalKickoffExecutor.java` | 本节点踢线唯一执行器（精确 connectionId + generation 围栏、device/session/user 范围匹配与强制下线通知） |
| `KickoffCommandServiceImpl` | `kickoff/KickoffCommandServiceImpl.java` | Dubbo 踢下线接口，本节点走 `LocalKickoffExecutor`，跨节点经 `NodeCommandPublisher` 通过 `GatewayPushTransport.pushKickoff` 直推目标网关 |
| `HeartbeatMessageHandler` | `handler/HeartbeatMessageHandler.java` | 心跳处理 |
| `ChatReadMessageHandler` | `handler/ChatReadMessageHandler.java` | 唯一已读命令入口（实现 `AsyncMessageHandler`）：认证、payload 校验、单连接在途状态限流，经 `StatusReceiptBatcher` 异步微批调用 `ReadStateService.acknowledgeBatch` 并返回 typed ACK |
| `ChatDeliveryMessageHandler` | `handler/ChatDeliveryMessageHandler.java` | 单聊账号送达水位入口（实现 `AsyncMessageHandler`）：校验当前 device、单连接在途状态限流，经 `StatusReceiptBatcher` 异步微批调用 `DeliveryStateService.acknowledgeBatch`，不接受网关 write 结果冒充 ACK |
| `ChatTypingMessageHandler` | `handler/ChatTypingMessageHandler.java` | 输入中命令入口：认证、payload 校验、调用短 TTL `TypingStateService`；不进入普通消息链路 |
| `BusinessMessageExecutor` | `server/BusinessMessageExecutor.java` | 强序命令（AUTH/CHAT_SEND/CHAT_REVOKE）走 connection hash 单线程分片队列保序；送达/已读/输入态走独立 `statusExecutor` 并发池（送达/已读入口非阻塞投递至 `StatusReceiptBatcher`），满载均返回 `ErrorCode.SERVICE_UNAVAILABLE(1902)` |
| `AuthAdmissionLimiter` | `connection/AuthAdmissionLimiter.java` | 单节点 AUTH 令牌桶准入限流器（cluster 默认 5000/s），重连风暴下先于 `ImTokenAuthenticator.authenticate` 返回 `ErrorCode.RATE_LIMITED(1006)` 并关闭连接 |
| `ChatRevokeMessageHandler` | `handler/ChatRevokeMessageHandler.java` | typed 撤回入口：认证、调用 `MessageMutationService`、返回 ACK 并触发在线通知 |
| `ControlNotificationDispatcher` | `postmaster` | 按 `gatewayNode` 尽力直推在线控制通知，已读和撤回可从快照与变更接口恢复 |
| `TcpEnvelopeEncoder` / `Decoder` | `codec/` | Protobuf wire 编解码 |

## 3. 路由表契约

- 存储：Redis HASH key `online:user:v2:{userId}`（参见 `RedisKeys.onlineUser`），默认 600s TTL（大于长连接 300s 空闲超时）
  - Field `route:{deviceId}` = `RouteSnapshot` 的 JSON（注册/重连时整体覆盖）
  - Field `heartbeat:{deviceId}` = 最近持久化心跳
  - Field `connection:{deviceId}` = 当前连接身份，保护批刷、注销和 stale cleanup 不覆盖新连接
- 原子性：`register` / `refreshBatch` / `unregister` 均走单 key Lua；refresh/unregister 在 Redis 内比较
  connectionId；会话反向索引 `online:session:{sessionId}` 的写入/注销同样走单 key Lua 仅当当前值匹配
  `connectionId` 时删除，防止旧连接延迟清理误删同 session/device 新连接的反向索引。心跳先在
  `RouteHeartbeatBuffer` 按 connection 合并，默认 60 秒持久化一次，再用两阶段批刷先刷用户主路由、
  后刷成功项的 session 反向索引
- 路由是跨节点共享真相，读写都直连 Redis；不得接入业务 CacheStore 或本地 L1
- `findByUser` 走 `HGETALL`，Java 侧合并 `route:` / `heartbeat:` 双字段，按 `deviceId` 排序
- `gatewayNode` 经 `NodeIdentityProvider` 写入真实节点 ID；standalone 可使用进程内默认值，cluster 必须显式配置稳定 node-id
- 跨节点在线投递与踢线均通过 `GatewayPushServer`（默认端口 `5149`）直连推流执行：节点启动后注册 `gateway:push:node:{nodeId}` 地址心跳，服务端按 `requestId` 接收 `DELIVER` / `KICKOFF` 帧并在业务线程异步执行本地投递或 `LocalKickoffExecutor`，即时回写结果帧
- 网关传输默认参数：`SO_RCVBUF`/`SO_SNDBUF=0`（交由 OS 动态调优）、`SO_BACKLOG=16384`、WS 默认关闭 zlib 压缩且不含 `ChunkedWriteHandler`、`TcpEnvelopeEncoder`/`OutboundBackpressureHandler` `@Sharable` 单例复用、建连/握手后未认证 15s 自动断连、`write-timeout-ms=100`、断连批清理默认 `cleanup-threads=min(4, max(2, cores/4))`、`cleanup-queue-capacity=120000`、`cleanup-batch-size=500`、`cleanup-linger-ms=15`
- 已认证且本地租约有效的心跳经 `HeartbeatMessageHandler.tryHandleFastPath` 在 Netty EventLoop 内直返 `pong`（零线程池切换与 RPC）；`RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 均采用 Murmur3 确定性抖动并按 500 条分片批量刷写 Redis，集群默认配置 4 线程 `spring.task.scheduling.pool.size` 避免单线程互相阻塞
- `OnlineDispatcherImpl` 只做本地连接查找；跨节点命中由 postmaster 按 `gatewayNode` 分组经 `NettyGatewayPushTransport` 直连目标 `GatewayPushServer` 保证

## 4. 多端登录策略

`modules/postoffice.yml` 的 `connection` 是唯一配置入口：默认节点 TCP + WS 总连接上限 100,000、
单用户节点内上限 10、`SAME_TERMINAL_KICK`、空闲超时 300 秒。总上限在 pending 注册前用 CAS 抢占，
包含未认证连接；单用户上限在认证提升的 user 分片锁内执行。当前仍是**每节点**策略，跨节点超限不会触发。

TCP/WS 代码默认 32/64 KiB、`modules/postoffice.yml` 覆盖为 64/256 KiB Netty write-buffer watermark。在线投递经
`ConnectionManager.writeMessageToConnection` 检查 `channel.isWritable()`；不可写时与命令响应采用
统一策略：拒绝入队、使 write promise 失败并主动关闭慢连接，触发既有 claim abort/retry/补偿，
由客户端重连补齐。

TCP/WS pipeline 在业务 handler 前安装 `OutboundBackpressureHandler`，在 EventLoop 中检查
active/writable，覆盖命令 ACK、错误、建连响应及在线投递；不可写时释放消息、失败 write promise
并关闭连接。`TcpServerHandler` / `WsServerHandler` 通过 `ConnectionManager.detachAndScheduleCleanup`
在 EventLoop 内仅执行无阻塞本地摘除并释放连接槽，远端路由与登录租约清理由有界清理池异步执行；
清理池满载拒绝时本地状态与连接槽仍已释放，远端状态由既有连接/代际围栏与 TTL 收敛。

跨节点替换命令使用 `KickoffCommand.connectionId` 精确定位旧连接。消费端只在该字段缺失时才回退到
device/session/user 范围；精确目标已消失时 NOOP，禁止迟到命令误踢同设备的新连接。路由快照同步发布
稳定 `platformId`，作为全局多端策略的判定元数据。

全局策略由 `LoginLeaseStore` 承担。Redis 实现按 tenant/user 安全 hash tag 保存 active ZSET 与 metadata
HASH，CLAIM Lua 原子执行过期清理、同 device 唯一、四种策略、全局上限和 generation fencing。
RENEW/RELEASE 必须携带 connectionId + generation。节点每 60 秒主动批量续租，lease 默认 180 秒。

`cheeseim.postoffice.login-lease.enforce` 默认 false，这是滚动升级门禁而非本地降级开关：所有节点先升级
并确认支持精确 generation kickoff，随后 drain 旧连接，再集中开启。cluster 启用后 Redis 不可用必须
拒绝新登录，禁止回退节点本地策略制造 split-brain。

## 5. 连接状态机

`ConnectionState`：`PENDING → AUTHENTICATED → CLOSING → CLOSED`，本地内存维护，无持久化。

已认证连接在 IM Token 验签通过时建立本地撤销复核租约（默认 60 秒）。租约内聊天、回执、控制命令和心跳仅校验本地上下文与 Token 过期时间；到期后同一连接单飞调用一次本地 `ImTokenAuthenticator.verifyNotRevoked` 查 Redis 撤销态。主动撤销仍以跨节点 kickoff 为主，周期复核只兜底丢通知，配置为 `cheeseim.postoffice.session-validation.interval-ms`。

`CHAT_SEND/CHAT_READ/CHAT_REVOKE/CHAT_TYPING/CHAT_DELIVERY` 与心跳统一调用
`ConnectionSessionGuard.ensureSessionActive`。不发心跳但持续业务流量也会触发到期复核；invalid 或异常
不续租、不调用后续业务服务。租约内不增加逐条复核，心跳计数及 route/login lease buffer 行为保持。

`AuthMessageHandler` 在 `ImTokenAuthenticator` 验签通过后，直接交由 `ConnectionManager.addConnection` 按 4 阶段在 connection → user 分片锁内完成身份字段写入与认证状态提升。提升要求本地索引仍持有**同一实例**、channel
活跃且状态为 pending；缺失/被替换/closing/closed/disconnected 直接拒绝，在路由注册、lease claim 和多端
踢下线决策之前返回。移除在同一生命周期锁内标记 CLOSED 并只释放一次连接槽；移除先完成时，认证晚返回
不能复活对象或索引。提升先获得锁时，随后移除清理 route、lease 和全部索引。

重复 AUTH 或在线续期：已认证连接携带同一 `(userId, deviceId, platform)` 的新 IM Token 时，在分片锁内平滑迁移 `sessionConnectionMap`（移除旧 `jti`、写入新 `jti`）、更新过期时间并刷新路由，不自踢、不重占 lease；跨用户或跨设备的原地重绑直接拒绝并关闭连接。

本模块确定性验证：`ConnectionBindServiceTest` 使用真实管理器锁与 mock route/lease，覆盖 RPC 晚返回、
同 ID 替换实例、非活跃状态、提升先于移除及重复 AUTH；`CommandSessionValidationTest` 使用真实守卫覆盖
五类无心跳命令的租约复用、到期 invalid/RPC 失败、跨命令单飞及心跳回归，无真实 Redis/PostgreSQL 连接。

边界：生命周期锁将本地提升与移除串行化，不构成 route/全局 lease/kickoff 的分布式事务。若提升先通过
活跃检查并取得全局 lease，之后才断线，已有全局替换决策仍沿用现有策略；中间件故障下的释放依赖既有
fencing/TTL。租约内仍存在最长一个复核间隔的撤销窗口，主动 kickoff 为首选收敛路径。

## 6. 投递去重

`OnlineDispatcherImpl` 通过 `DeliveryDedupStore` 执行 claim/commit/abort：

- 生产环境注入 `LocalDeliveryDedupStore`，使用进程内有界并发状态表维护短租约 `IN_PROGRESS` 与 `DELIVERED` 终态（零 Redis 访问）：
  - 去重粒度为 `(deliveryId, userId, connectionId)`；`connectionId` 为单连接 UUID，仅存活于本网关 JVM 进程生命周期内，进程内去重语义完备且避免全局 Redis 流量与 `DEDUP_UNAVAILABLE` 故障面
  - 有界防护：`inFlight` 永不按容量淘汰；终态缓存按 `connectionId` 维护 O(1) 有界环形队列（断连即随连接移除释放，零全局全表扫描），防止无界增长
  - 租约 TTL 默认 30 秒（`cheeseim.delivery.dedup.claim-ttl-seconds`），送达终态 TTL 默认 600 秒（`cheeseim.delivery.dedup.ttl-seconds`）
- `ConnectionManager.writeMessageToConnection` 返回真实 `ChannelFuture`；只有 future 成功后才能 commit，失败必须 abort
- 单次 dispatch 的全部连接共用一个总等待期限（默认 100ms），不会按设备数线性放大超时
- 超时返回 `WRITE_PENDING`，并在 `ChannelFutureListener` 回调内直接提交/释放内存态 `LocalDeliveryDedupStore`；`AtomicBoolean` 保障超时与回调互斥，过载或进程崩溃依赖 claim TTL 恢复
- 测试环境不注入 `DeliveryDedupStore` 时走 NO-OP 放行，由测试用例自行断言期望的推送次数

## 7. 改动评估 checklist

- [ ] 改 `ConnectionManager` 数据结构会同时影响 dispatch / heartbeat / kick 三条链路
- [ ] 改路由表结构需同步 postmaster 的 `OnlineDispatcher` 调用
- [ ] 改 Protobuf envelope 需评估 sdks/go + CheeseBox 客户端
- [ ] 新增投递结果必须进入 `DispatchResultCode`，禁止在 postoffice/postmaster 复制字符串分类

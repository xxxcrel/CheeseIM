# postoffice 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)，二进制帧与命令定义见 [TCP_PROTOCOL.md](TCP_PROTOCOL.md)。

---

## 一、线程与执行器隔离模型

`postoffice` 严禁在 Netty EventLoop 执行任何阻塞操作（Redis、Dubbo、锁竞争），全链路按命令语义隔离到 6 类执行域：

```mermaid
flowchart LR
    Netty["公网 Netty EventLoop\n(TCP:5148 / WS:5147)"] -->|HEARTBEAT 快路径| Pong["EventLoop 直返 pong"]
    Netty -->|AUTH| AuthPool["authExecutor\n独立并发池"]
    Netty -->|CHAT_DELIVERY / CHAT_READ / CHAT_TYPING| StatusPool["statusExecutor\n独立并发池"]
    Netty -->|CHAT_SEND / CHAT_REVOKE 等强序命令| ShardPool["BusinessMessageExecutor\n按 channel.id() 分片单线程"]
    Netty -->|channelInactive| CleanupPool["connectionCleanupExecutor\n远端路由与租约清理"]
    DirectPush["内网 EventLoop\n(GatewayPushServer:5149)"] -->|DELIVER_BATCH / KICKOFF| DeliveryShards["deliveryShards + controlExecutor"]
```

- **心跳快路径**：`HeartbeatMessageHandler.tryHandleFastPath` 校验本地认证态与 60s 撤销复核租约，命中时直接在 EventLoop 回写 `pong` 并投递至 `RouteHeartbeatBuffer`。
- **认证与发送解耦**：`AUTH` 走独立 `authExecutor` 并发池（配合 `AuthAdmissionLimiter` 令牌桶，cluster 默认 5,000/s），避免重连风暴下同步 Redis 撤销校验与路由注册阻塞已在线用户的 `CHAT_SEND`。
- **状态命令解耦**：`CHAT_DELIVERY` / `CHAT_READ` / `CHAT_TYPING` 走 `statusExecutor`（默认 `clamp(CPU * 4, 16, 128)` 线程），消除同步业务 RPC 造成的同分片队头阻塞；命令处理器由 `MessageHandlerRegistry` 统一登记并对重复注册 fail-fast；任一队列满立即返回 `ErrorCode.SERVICE_UNAVAILABLE(1902)`，禁止无界内存堆积。
- **公/内网 I/O 隔离**：`GatewayPushServer`（`:5149`）使用独立 `gateway-push-io` EventLoopGroup 与 `1MB/4MB` 写水位，并通过 `requireAuthToken=true` 在集群模式强制鉴权。

---

## 二、连接状态机、分片锁与锁外远端 I/O

连接生命周期为单向状态机：`PENDING → AUTHENTICATED → CLOSING → CLOSED`。

- **内存索引分离**：`LocalConnectionRegistry` 集中管理总连接槽 CAS 抢占（默认 100,000，含未认证连接）、`connectionMap`、`channelConnectionMap`、`userConnectionMap`、`sessionConnectionMap` 与 1024 分片 `connectionLocks` / `userLocks`。
- **防死锁加锁序**：所有跨锁操作严格按 `connectionLock -> userLock` 固定顺序获取；`WsServerHandler` 在 `channelActive` 阶段即占槽并启动 15s 未认证超时断链，防止慢速 HTTP 升级绕过配额。
- **四阶段认证提升**：
  1. 锁外完成 `ImTokenAuthenticator` 本地 HS256 验签 + Redis `HMGET` 撤销检查；
  2. 锁外抢占全局 `LoginLeaseStore` 租约（若 `login-lease.enforce=true`）并写入 Redis 在线路由；
  3. 在 `connectionLock -> userLock` 内校验仍持有同一活跃连接实例（若连接已关闭则直接拒绝并异步回滚远端状态，防止晚到认证复活僵尸连接）；
  4. 锁外异步并发驱逐跨节点旧连接（携带精确 `connectionId + generation` 围栏）。
- **非阻塞断连摘除**：`channelInactive` 调用 `removeConnectionByChannelAsync`，在 EventLoop 内通过 `tryLock` 无阻塞释放本地索引与连接槽，仅将远端路由/租约清理提交至 `connectionCleanupExecutor`（默认 `max(8, CPU * 2)` 线程）；极端锁竞争且清理池满时标记 `STATUS_DISCONNECTED`，由 `UserConnection.isTimeout` 在下轮清理立即回收槽位，远端状态由 TTL 收敛。

---

## 三、在线路由、心跳批刷与全局登录租约

- **路由数据结构**：`online:user:v2:{userId}` 单 HASH 存储 `route:{deviceId}`、`heartbeat:{deviceId}`、`connection:{deviceId}`，配合会话反向索引 `online:session:v1:{sessionId}`；默认 TTL **600 秒**（大于连接空闲超时 300 秒与批刷抖动窗口），防止活跃连接路由假死。
- **分片抖动批刷**：`RouteHeartbeatBuffer` 与 `LoginLeaseHeartbeatBuffer` 共享 `ShardedPeriodicBatchBuffer`，按 Murmur3 确定性抖动将万级连接续期分散至 60s 周期内，每次以 ≤ 500 key 切片经 `RedisClusterSafeBatchExecutor` `EVALSHA` 批刷，并在 Redis 内校验 `connectionId` 围栏。
- **多端策略**：`LoginLeaseStore` 按 `online:lease:v3:{hashTag}:active/meta` 维护租约与代际号，支持同端互踢与全局上限；滚动升级期间通过 `login-lease.enforce` 两阶段切换，避免混部脑裂。

---

## 四、本地发送接入、出站背压与投递去重

- **异步发送管线**：`ChatSendMessageHandler` 校验单连接在途并发上限（`max-inflight-sends-per-conn=16`）后，直接调用 `GatewayMessageSender` → `MessageSendPipeline.forGateway(...)` → `QueueAdapter.sendAsync(INGRESS)`；单聊/群聊发送权限代理提供短 TTL `BoundedLocalCache`（集群默认 15s）与单聊进程内 single-flight，拒绝与异常始终 fail-closed 透传。
- **出站慢连接背压**：`OutboundBackpressureHandler`（`@Sharable`，`modules/postoffice.yml` 水位 `64/256 KiB`）检查 `channel.isActive() && channel.isWritable()`；不可写时立即释放 `ByteBuf`、失败 write promise 并关闭慢连接，阻止单慢连接 OOM 拖垮整节点。
- **投递幂等去重**：`OnlineDispatcherImpl` 配合 `LocalDeliveryDedupStore`（`inFlight` 永不按容量淘汰，终态按 `connectionId` 维护 O(1) 有界环形队列，断连即随连接移除释放，零全局全表扫描与零 Redis 访问），延迟写结果在 `ChannelFutureListener` 回调内直接收口内存态去重终态，不阻塞公网 Netty EventLoop。

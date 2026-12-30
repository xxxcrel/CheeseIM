# postman/ARCH.md — 独立离线推送（邮递员）服务事实快照

> 离线推送（APNs / FCM / Huawei / Xiaomi / JPush）+ 推送租约状态机 + 日配额 + 设备 Token 清理。
> 核心机制深度设计见 [docs/DESIGN.md](docs/DESIGN.md)。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `PostMan` | `PostMan.java` | 独立启动类（`application-postman.yml`，Dubbo `20882` / mgmt `19082`），启用 `@EnableScheduling` |
| `OfflinePushEventListener` | `listener/OfflinePushEventListener.java` | 消费 `TopicNames.OFFLINE_PUSH`（group=`push-offline`），批内按 `(serverMsgId, userId)` 去重抑制并发抢租约冲突（记录 `batch_dedup`），经 `OnlineRouteService.findByUsers` 直读 Redis 在线路由做发送前在线复检（记录 `online_suppressed`），使用独立 `offlinePushBatchExecutor` 并发编排批次，单条失败携带批索引抛 `BatchMessageProcessingException` 避免连坐同批健康消息 |
| `MessagePushServiceImpl` | `service/impl/MessagePushServiceImpl.java` | 离线推送编排入口，驱动 `PushStateStore` 租约状态机与去重收敛 |
| `OfflinePushServiceImpl` | `service/impl/OfflinePushServiceImpl.java` | 五厂商 fan-out 编排，使用独立有界 `offlinePushExecutor`（与批编排池物理隔离）、按厂商独立 `Semaphore` 并发舱壁与日配额原子预占，支持按设备 `vendor` 标签精准路由 Android OEM 通道 |
| `PushDecisionService` | `service/PushDecisionService.java` | 基于 `DeliveryState` 与尝试记录的推送抑制判定 |
| `DeviceTokenServiceImpl` | `service/impl/DeviceTokenServiceImpl.java` | 设备推送 Token（含可选 `vendor` 厂商标识）管理与过期清理 |
| `PushStateStore` / `RedisPushStateStore` | `state/` | 单 key Redis HASH（`cheese_im:push_state:{serverMsgId}`）租约状态机与日配额 Lua |
| `provider/*` | `provider/` | APNs / FCM / Huawei / Xiaomi / JPush 五厂商真实实现（默认 `enabled: false`） |
| `PushScheduledTasks` | `task/PushScheduledTasks.java` | 过期设备 Token 周期清理任务 |

## 2. 离线推送状态机与可靠性

- `claimPush` 在 Redis 单 key Lua 中原子拒绝 `ONLINE_CONFIRMED` / `READ` / `SUCCEEDED` / `SKIPPED` / `CANCELLED` / `TERMINAL_FAILED` 与租约内 `CLAIMED` / `AMBIGUOUS`，签发带 `ownerToken` 围栏的新租约；
- 厂商超时或模糊结果进入 `AMBIGUOUS` 并保留去重键，租约期内晚成功收敛为 `SUCCEEDED`；
- 普通离线事件每次重试前优先经 `OnlineRouteService` 直读 Redis 在线路由复检，用户已重新上线则直接抑制；
- 全链路保留规范 `conversationId`（`s:/g:/n:/ng:`）、`seq` 与 `groupId`，过滤内部 `_cheeseim_*` 控制属性。

## 3. 边界

- `postman` 负责离线推送，与 `postmaster` 的内网直推链路故障域和网络策略隔离（仅 `postman` 需要公网 443 Egress 访问厂商推送网关）；
- 推送状态机与设备 Token 全走 Redis，`application-postman.yml` 显式关闭存储域（`cheeseim.storage.enabled-domains: none`，readiness 仅含 `readinessState,redis`），DB 故障不影响离线推送；不处理客户端长连接，不承担消息发送接入与历史查询；
- 队列消费组 `push-offline` 默认并发 `3`（cluster 默认 `8`），`offlinepush` 主题集群默认 `64` 分区；批编排池 `64–128`、厂商派发池 `64–128`、单厂商 `Semaphore` 舱壁默认 `24`；`AMBIGUOUS` 租约 `15s` 与 Kafka 重试 `4s × 5` 对齐；`FCMPushProvider` 显式配置 5s/8s HTTP 超时。

# postman 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、纯 Redis 推送状态机与租约对齐

`postman` 专注离线推送执行，已全面脱钩数据库（`cheeseim.storage.enabled-domains: none`，readiness 仅检查 `readinessState,redis`），全部状态机与日配额收敛于 `RedisPushStateStore`：

```mermaid
stateDiagram-v2
    [*] --> CLAIMED: claimPush Lua (ownerToken + 15s 租约)
    CLAIMED --> SENT: 厂商返回成功 (ownerToken 围栏)
    CLAIMED --> RETRYABLE: 厂商可重试失败 / 舱壁饱和 (立即释放租约)
    CLAIMED --> AMBIGUOUS: 执行超时或结果未知 (保留 15s 冷却租约)
    CLAIMED --> TERMINAL_FAILED: 永久失败 / 无有效 Token / 达最大重试
    AMBIGUOUS --> CLAIMED: 15s 冷却期满后 Kafka 重试重新接管
    AMBIGUOUS --> SENT: LateSettlementCallback 迟到成功收敛
    RETRYABLE --> CLAIMED: Kafka 重试再次领取
```

- **单 Key Lua 原子迁移**：以 `cheese_im:push_state:{serverMsgId}`（默认 TTL 3,600s，集群覆盖 300s）保存每个接收者的 `attempt:{uid}`、`state:{uid}`、`owner:{uid}` 与 `leaseUntil:{uid}`；所有完成回写均校验 `ownerToken` 围栏，阻止超时旧任务覆盖新接管者的状态。
- **租约与 Kafka 重试窗口对齐**：`modules/postman.yml` 将 `cheeseim.push-state.lease-ms` 设为 `15,000ms`，`application-postman.yml` 将 Kafka 消费重试设为 `max-attempts=6, retry-interval-millis=4000`（5 次重试跨度 20s > 15s 冷却期），确保 `AMBIGUOUS` 超时事件在租约到期后可正常恢复重投，不会在冷却期内误入 `.DLT`。
- **上线前二次抑制**：`OfflinePushEventListener.onBatch`（`batchSize=100`, cluster `concurrency=8`）在调用厂商前先批量执行 `onlineRouteService.findByUsers`；对消费延迟期间已重连上线的用户直接跳过推送，并结合 `DeliveryStateStore` 跳过已由其他设备确认送达的消息。

---

## 二、双线程池隔离与按厂商并发舱壁

- **双池解耦防自死锁**：
  - `offlinePushBatchExecutor`（`core=64, max=128`）专供 `OfflinePushEventListener.handleBatch` 并发编排批次内各离线事件；
  - `offlinePushExecutor`（`core=64, max=128`）专供 `OfflinePushServiceImpl` 多用户/多设备厂商派发；
  - 两池物理隔离，消除早期共享线程池在批内嵌套 `.get()` 引发的自死锁。
- **单厂商 `Semaphore` 舱壁**：`OfflinePushServiceImpl` 为每个 `PushProvider`（APNs / FCM / Huawei / Xiaomi / JPush）维护独立 `Semaphore(24)`（`max-concurrency-per-vendor=24`，远低于共享派发池 `128` 上限），获取许可超时 `200ms` 即快速返回 `RETRYABLE_FAILED`。任意单一厂商发生高延迟或连接挂死时，最多占用 24 个线程，其余 4 家厂商吞吐不受影响。
- **显式超时与坏 Token 自愈**：`FCMPushProvider` 显式配置 `connectTimeout=5s, readTimeout=8s`；厂商返回未注册/失效 Token（如 APNs `BadDeviceToken` / `Unregistered`、FCM `UNREGISTERED`）时自动调用 `DeviceTokenServiceImpl.removeDeviceToken` 摘除死 Token，阻断无效重试循环。

---

## 三、Android OEM 路由与设备 Token 清理

- **OEM 精准路由**：`DeviceTokenServiceImpl.saveDeviceToken(userID, platformID, deviceToken, vendor)` 在 `cheese_im:user_device_token:{userId}` Hash 中同时保存 `<platformId> -> token` 与 `vendor:<platformId> -> vendor`；`OfflinePushServiceImpl.selectPushProvider` 优先按 `vendor` 匹配可用厂商实现，缺省时按平台默认路由。
- **零冗余查询**：`DeviceTokenServiceImpl.findUserDeviceTokenEntries` 返回 `Optional<List<DeviceTokenEntry>>`，真实无设备用户仅执行 1 次 `HGETALL` 即返回，消除二次回查。
- **过期 Token 清理**：`tokenKey` 与 `activeTimeKey` 的 Redis TTL 设置为 `cacheExpireDays + 7` 天（默认 37 天），为每 6 小时运行一次的 `PushScheduledTasks` 留出 7 天清理窗口以识别超期 Token 并同步摘除 `userTokenKey` 死字段；清理任务分布式锁使用原子 Lua 脚本释放，防止超期误删其他副本锁。

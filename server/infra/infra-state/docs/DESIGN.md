# infra-state 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、Redis Cluster 零 `CROSSSLOT` 与安全批处理

`infra-state` 面向 Redis Standalone、Sentinel 与 Redis Cluster（16,384 槽）提供统一运行时适配，严格杜绝跨槽 `CROSSSLOT` 与 `openPipeline()` 建连风暴：

- **长度前缀 Base64 `{hashTag}` 规范**：`RedisKeys` 对多 key Lua 脚本（如 `RedisLoginLeaseStore` 的 `online:lease:v3:{active,meta}` 与同设备吊销代际）使用长度前缀编码后的 URL-safe Base64 作为 `{hashTag}`，既保证同一业务实体的多 key 强制落入同一 Cluster slot，又免疫用户输入包含 `{` / `}` 引发的 hash tag 注入。
- **单 Key Lua 原则**：会话用户状态（单 HASH `uc:s:{uid}:{cid}`）、在线路由、送达高水位、Token 撤销、推送状态机、限流与分布式锁均为单 key Lua 脚本，原生兼容 Redis Cluster。
- **统一批执行器**：`RedisClusterSafeBatchExecutor.executeByMode` 自动探测运行拓扑——单机/哨兵模式走单连接管道批刷，Redis Cluster 模式绕开不兼容的 `openPipeline()`，直接通过 Lettuce `RedisClusterAsyncCommands` 按 slot 异步扇出并汇总（10s 超时保护）；所有批量 Lua 统一使用 `EVALSHA` + `NOSCRIPT` 自动回退 `EVAL`。

---

## 二、核心键空间全景与容量估算

| 键前缀 | 结构 | 默认 TTL（cluster） | 归属 Store | 百万 DAU 估算 |
| --- | --- | --- | --- | --- |
| `online:user:v2:{userId}` / `online:session:v1:{sid}` | HASH | `600s` | `RedisOnlineRouteService` | ~1.5–3 GB |
| `online:lease:v3:{tag}:active` / `:meta` | ZSET + HASH | `180s` | `RedisLoginLeaseStore` | < 1 GB |
| `uc:s:{uid}:{cid}`（字段 `r`/`m`/`u`/`d:{did}`） | HASH | `7d` | `RedisConversationStateStore` / `RedisDeliveryStateStore` | ~7–9 GB（主项，已合并原独立 `uc:delivered:*` 省去 ~5 GB Key 开销） |
| `conv:maxSeq:{cid}` / `conv:pubState:{cid}` | STRING | `7d` | `RedisConversationStateStore` | < 1 GB |
| `cheese_im:auth:rev:{tag}` | HASH | `7d`（封禁 `PERSIST`） | `RedisTokenRevocationStore` | < 0.2 GB |
| `cheese_im:push_state:{serverMsgId}` | HASH | `300s` | `RedisPushStateStore` | ~0.2 GB |
| `cheese_im:user_device_token:{uid}` / `token_active_time:*` | HASH / STRING | `30d` / `37d` | `DeviceTokenServiceImpl` | ~1 GB |

百万 DAU 活跃数据合计约 **28–38 GB**，含主从副本与碎片冗余建议配置 **64–96 GB 级 Redis Cluster**（6–8 主分片 × 16 GB，强制 `database=0`）。

---

## 三、类型化缓存防击穿与集群启动守卫

- **`RedisCacheRegion` 防击穿/雪崩**：
  - `getOrLoad(key, loader)` 内置进程内 `ConcurrentHashMap<String, CompletableFuture<T>>` single-flight，合并热 key 失效时的并发回源；
  - `put` / `putAll` 对 ≥ 10s 的 TTL 自动施加 ±10% 随机抖动，打散批量同时过期尖峰。
- **集群漏配 Fail-Fast 守卫**：`RedisConfigurationConditions.ClusterModeWithoutRedis` 校验 `isClusterRedisEndpointConfigured`——仅认显式配置的远端地址（`host` / `url` / `sentinel.nodes` / `cluster.nodes`），忽略各模块默认存在的 `spring.data.redis.database=0`，确保集群部署漏配 Redis 地址时启动即失败，绝不静默回退 `localhost:6379`。
- **读路径异步清理与短 TTL 正向路由缓存**：`RedisOnlineRouteService.findByUsers` 内置有界 L0 正向路由缓存（默认 `2s` TTL、`200,000` 上限，仅缓存非空路由列表，绝不缓存空/离线结果），批查仅对未命中用户访问 Redis，读到过期路由时交由有界守护池 `staleCleanupExecutor` 异步直删，绝不阻塞投递主线程；`register` / `unregister` / `invalidateLocalRoutes` 立即驱逐本地条目，`findByUsersFresh` 绕过本地缓存直读并刷新/失效 Redis 最新态；`DeliveryEventListener` 在全节点返回陈旧未命中（`NO_CONN` / `USER_OFFLINE`）或可重试节点故障时主动失效本地缓存并回源一次自愈。

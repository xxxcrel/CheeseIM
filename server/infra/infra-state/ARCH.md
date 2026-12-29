# infra-state/ARCH.md — Redis 状态基础设施事实快照

> Token 撤销态、在线路由、登录租约、会话水位、HTTP 幂等、delivery、typing 与 typed cache 的 Redis 运行时实现。核心机制与键空间设计见 [docs/DESIGN.md](docs/DESIGN.md)。

## 1. 模块边界

- `common-core` 只保留 Store/Cache port、状态机结果、seq allocator 和稳定业务模型；
- 本模块拥有 Redis Lua/pipeline、状态配置与自动装配；
- feature 仅编译期依赖 `common-core` port，所有 `:infra-*` / `:storage-*` adapter 统一经 `runtimeOnly` 自动装配，不再保留任何白名单例外；
- 在线路由（`RedisOnlineRouteService`，支持 `findByUsers` 批量查询）与全局登录 lease（`RedisLoginLeaseStore`）由本模块实现，端口位于 `common-core`。

## 2. 自动装配

- `StateStoreAutoConfigurer`、`IdempotencyStoreAutoConfiguration`、`ImTokenAuthAutoConfiguration`、`CacheAutoConfigurer` 通过
  `AutoConfiguration.imports` 注册；
- 默认 `cheeseim.state.auto-config-enabled=true`；`postdesk` 固定为 false，仅经 `IdempotencyStoreAutoConfiguration` 与 `ImTokenAuthAutoConfiguration` 装配最小 Redis 幂等与 Token 撤销态校验适配器；
- 运行时全部状态存储均基于 Redis；缺失 `StringRedisTemplate` 或未启用 Redis 时不做本地嵌入式存储回退；
- 每个 port 都允许业务装配层提供自定义 Bean 覆盖默认实现。

## 3. 正确性与性能不变量

- Redis 多 key Lua 必须使用同一 hash tag；跨 slot 批量读写必须通过 `RedisClusterSafeBatchExecutor`（支持 `executeGets`/`executeHashGetAlls`/`executeHashFieldGets`/`executeSets`/`executeDeletes`/`executeHashFieldDeletes`/`executeLuaBatch`，Redis Cluster 走 Lettuce 异步命令、Standalone 走 pipeline，Lua 批执行默认 `EVALSHA` + `NOSCRIPT` 回退），禁止跨 slot 直接 `executePipelined` / `MGET` / 多 key `DEL`；
- `uc:s:<userId>:<convId>`（单 HASH 字段 `r`/`m`/`u`/`d:<deviceId>`）/ `conv:maxSeq` / `conv:pubState` 热状态由 `cheeseim.state.conversation.ttl-seconds`（默认 7 天，`<=0` 关闭）与 `cheeseim.delivery-state.redis-ttl-seconds`（仅在当前 TTL 更短时延长，不缩短既有 TTL）控制 TTL，冷读回源主存储；`RedisDeliveryStateStore.advanceWithinHotMax` 在同一 `uc:s` HASH 内单 RTT 读取 `m` 并原子裁剪推进 `d:<deviceId>`（缺 `m` 或设备字段时返回 `null`，由业务层解析可见上界、加载设备持久下界后合并。共享 HASH 的各路径仅延长有限 TTL，保留已有永久键）；`conv:pubState:<convId>` 以单 key Lua 单调记录 `<seq>:<membershipVersion>` 供超级群读取并校验成员版本区间；超级群已读推进走单 HASH Lua `advanceReadSeqOnly` 仅推进 `r` 并 `HDEL` 遗留 `m`/`u`（保留 `d:<deviceId>`）；`conv:view_ready` 独立使用 `cheeseim.state.conversation.view-ready-ttl-seconds`（默认 600 秒）控制 TTL，采用单 key Lua 协议（单聊 `R`、普通群版本化 `R:<membershipVersion>`、冷探针 `P:<uuid>`、删除事务预占位 `DEL:<uuid>`、提交后失效 `D:<uuid>`），保证 Redis Cluster 单槽原子，阻断删除期回写、失效令牌淘汰后的 `null -> R` ABA 与普通群低版本覆盖高版本；
- read/max/delivery 水位只允许单调推进，禁止 `$set`/read-modify-write 导致回退；
- `TokenRevocationStore` 使用单 key Redis HASH（`HMGET`）维护封禁、全端/设备水位与单 `jti` 撤销记录；
- `RedisCacheRegion` 内置进程内 single-flight 防并发击穿与 ±10% 随机 TTL 抖动防雪崩；
- `RedisConfigurationConditions.ClusterModeWithoutRedis` 仅认显式远端连接地址（忽略默认 `database=0`），确保集群模式漏配 Redis 启动即失败；
- 状态 key、TTL 或 codec 变化必须给出存量兼容、清空或 migration 策略。

## 4. 依赖方向

```text
feature ──compile──> common-core state/cache port
   └─────runtime──> infra-state ──> common-core/common-api
                                  └── Redis
```

根构建 `verifyStateArchitectureBoundary` 与 `verifyModuleDependencyGraphBoundary` 从源码 import 与 Gradle 依赖图双层阻止 `common-core` 依赖 Redis、feature 编译期依赖 adapter 或越过 port，以及 `infra-state` 反向依赖 feature。

## 5. 包名与所有权

全部实现类与自动装配已归位至 `com.cheeseocean.im.infra.state.*`（由根构建 `verifyPackageOwnershipBoundary` 强制校验，无 split-package）。

## 6. 改动检查

- [ ] 新状态实现是否保持 Redis 结果 code 与 TTL 语义；
- [ ] 新 Lua 的全部 key 是否证明同槽并有 failover/slot migration 验收计划；
- [ ] `postdesk` 是否仍禁用完整 state auto-config；
- [ ] shutdown、backlog 和失败指标是否使用固定低基数标签；
- [ ] cluster profile 是否在缺 Redis 时启动失败。

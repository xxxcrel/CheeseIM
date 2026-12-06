# infra-state/ARCH.md — Redis 状态基础设施事实快照

> Session、refresh token、会话水位、幂等 inbox、delivery、typing、seq cache 与 typed cache 的 Redis 运行时实现。

## 1. 模块边界

- `common-core` 只保留 Store/Cache port、状态机结果、seq allocator 和稳定业务模型；
- 本模块拥有 Redis Lua/pipeline、状态配置与自动装配；
- feature 仅编译期依赖 `common-core` port，所有 `:infra-*` / `:storage-*` adapter 统一经 `runtimeOnly` 自动装配，不再保留任何白名单例外；
- 在线路由（`RedisOnlineRouteService`）与全局登录 lease（`RedisLoginLeaseStore`）已收归本模块实现，端口位于 `common-core`。

## 2. 自动装配

- `StateStoreAutoConfigurer`、`IdempotencyStoreAutoConfiguration`、`CacheAutoConfigurer`、`ConversationSeqAllocatorConfigurer` 通过
  `AutoConfiguration.imports` 注册；
- 默认 `cheeseim.state.auto-config-enabled=true`；`api-server` 固定为 false，仅经独立的 `IdempotencyStoreAutoConfiguration` 按 `IdempotencyStore` port 装配最小 Redis 幂等适配器；
- 运行时全部状态存储均基于 Redis；缺失 `StringRedisTemplate` 或未启用 Redis 时不做本地嵌入式存储回退；
- 每个 port 都允许业务装配层提供自定义 Bean 覆盖默认实现。

## 3. 正确性与性能不变量

- Redis 多 key Lua 必须使用同一 hash tag；跨 slot 批量必须通过 `RedisClusterSafeBatchExecutor`（Redis Cluster 走 Lettuce 异步命令、Standalone 走 pipeline，Lua 批执行默认 `EVALSHA` + `NOSCRIPT` 回退），禁止跨 slot 直接 `executePipelined` / `MGET` / 多 key `DEL`；
- `uc:max` / `uc:read` / `uc:unread` / `conv:maxSeq` 热状态由 `cheeseim.state.conversation.ttl-seconds`（默认 7 天，`<=0` 关闭）控制 TTL，冷读回源 Mongo；
- read/max/delivery 水位只允许单调推进，禁止 `$set`/read-modify-write 导致回退；
- refresh token family 的 rotate/reuse/revoke 必须保持单 key 原子且只保存 token hash；
- message/ingress inbox 必须保留 claim、稳定 ID/seq binding、complete/release 语义，不能退化成通用 SETNX；
- 状态 key、TTL 或 codec 变化必须给出存量兼容、清空或 migration 策略。

## 4. 依赖方向

```text
feature ──compile──> common-core state/cache port
   └─────runtime──> infra-state ──> common-core/common-api
                                  └── Redis
```

根构建 `verifyStateArchitectureBoundary` 与 `verifyModuleDependencyGraphBoundary` 从源码 import 与 Gradle 依赖图双层阻止 `common-core` 依赖 Redis、feature 编译期依赖 adapter 或越过 port，以及 `infra-state` 反向依赖 feature。

## 5. 当前迁移债务

实现类暂保留历史 package `com.cheeseocean.im.common.core.*`，避免物理拆分同时制造大规模无语义改名。
Gradle module、依赖和门禁已经强制源码所有权；后续 package 改名应作为独立机械任务。

## 6. 改动检查

- [ ] 新状态实现是否保持 Redis 结果 code 与 TTL 语义；
- [ ] 新 Lua 的全部 key 是否证明同槽并有 failover/slot migration 验收计划；
- [ ] `api-server` 是否仍禁用完整 state auto-config；
- [ ] shutdown、backlog 和失败指标是否使用固定低基数标签；
- [ ] cluster profile 是否在缺 Redis 时启动失败。

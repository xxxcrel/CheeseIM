# bootstrap-all/ARCH.md — all-in-one 单 JVM 联调入口

> 开发与本地联调入口。单 JVM 装配全部业务模块，Dubbo 走 `injvm`，队列默认走分片 Chronicle Queue。
> 详细端口/配置矩阵见 `server/AGENTS.md` §9。

## 1. 装配事实

- Spring Boot 应用，启动类为 `AllInOneApplication`
- 装配：当前 `server/` 共 17 个子模块，`bootstrap-all` 通过构建依赖装配 6 个业务服务及全部可插拔基础设施；`ops-cli` 为独立运维入口
- Dubbo：`injvm` 协议，`register:false` / `subscribe:false`，不连 Consul
- 队列：`cheeseim.queue.type=chronicle`，本地 `data/queue`，默认 8 分片并发消费（`cheeseim.queue.chronicle.partitions: 8`）
- 状态与持久化：状态与缓存统一基于 Redis（`infra-state`）；持久化主实现为 PostgreSQL（`storage-jdbc` + `storage-postgres`，设置 `CHEESEIM_STORAGE_TYPE=postgres`），可通过 `CHEESEIM_STORAGE_TYPE=mysql|mongo` 切换扩展存储适配器
- profile：`all-in-one`

## 2. 暴露端口

| 服务 | 端口 |
| --- | --- |
| HTTP API | 18079 |
| Management / Actuator | 19079 |
| WebSocket | 5147，path `/ws` |
| TCP | 5148 |
| DirectPush（内网直连推流） | 5149 |

## 3. 边界

- **all-in-one 仅用于本地联调**，不可生产部署；生产使用分模块 + `cluster` profile（见 `server/AGENTS.md` §9）。
- Chronicle 队列是单机文件，不可跨 JVM 共享；多节点必须切 `cheeseim.queue.type=kafka`。
- `injvm` Dubbo 无法模拟跨节点网络，跨节点路由与踢下线需分模块启动或集群压测验证。

## 4. 启动

```bash
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres
cd server && ./gradlew :bootstrap-all:bootRun
```

前置中间件：Redis + PostgreSQL（先导入 `distro/postgres/schema-{business,history}.sql`；也可通过 `CHEESEIM_STORAGE_TYPE=mysql|mongo` 切换扩展存储）。本地开发在 `application-all.yml` 提供默认 `CHEESEIM_TOKEN_SECRET` 与 `CHEESEIM_SERVER_API_SECRET`（可通过环境变量覆盖）。

## 5. 改动评估 checklist

- [ ] 加新模块装配需同步本文件 + `server/AGENTS.md` §1.2 依赖矩阵
- [ ] 改启动端口需同步 `application-all.yml` + 根 `README.md` 端口表
- [ ] all-in-one 一次只选择一种 `QueueAdapter`；Chronicle 用于单机默认路径，Kafka 需同时启用对应配置与 topic 校验

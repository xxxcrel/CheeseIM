# CheeseIM 存储扩展架构与 PostgreSQL 主实现

> 范围：`common-core` 存储端口、`storage-jdbc`、`storage-postgres`（主实现）、`storage-mysql`、`storage-mongo`、`distro/{postgres,mysql,mongo}`。

---

## 一、存储扩展模型（SPI 与边界）

业务服务与 `common-core` 仅依赖纯 Java 仓储接口、事务端口与健康探针抽象，不绑定具体数据库驱动：

```text
services/* · ops-cli
    └── compile ──> common-core (Repository Port + PersistenceTransactionExecutor + StorageHealthProbe + @ConditionalOnStorageEngine)
                         ├── runtimeOnly ──> storage-postgres ──> storage-jdbc  （PostgreSQL 主实现）
                         ├── runtimeOnly ──> storage-mysql    ──> storage-jdbc  （MySQL 8.0+ 扩展方言）
                         └── runtimeOnly ──> storage-mongo                      （MongoDB 扩展适配器）
```

1. **引擎全局切换**：通过 `cheeseim.storage.type`（`postgres` / `mysql` / `mongo`）选择唯一在线存储引擎，同时承载 `BUSINESS` 与 `HISTORY` 域；`StorageEngineType` 在启动期拒绝跨引擎混搭。
2. **进程域门控**：`base/storage.yml` 默认 `cheeseim.storage.enabled-domains: none`，各有状态进程按需激活域；无存储域或非 Mongo 运行时由 `StorageMongoAutoConfigurationFilter` 自动过滤 Mongo 自动装配。
3. **同构物理拆库**：关系型引擎支持通过 `cheeseim.storage.<engine>.history.url`（`CHEESEIM_HISTORY_POSTGRES_URL` / `CHEESEIM_HISTORY_MYSQL_URL`）将历史域拆至独立同构库；未配置时自动复用业务域 `DataSource`、`PlatformTransactionManager` 与 `StorageHealthProbe`。
4. **新增存储扩展路径**：
   - **关系型方言**：新建薄方言模块依赖 `storage-jdbc`，实现 `SqlDialect` SPI 与 `@ConditionalOnStorageEngine` 自动装配，继承 `storage-jdbc` `testFixtures` TCK 验证行为等价。
   - **非关系型引擎**：直接依赖 `common-core`，实现全量业务仓储、`MessageHistoryRepository`、`PersistenceTransactionExecutor` 与 `StorageHealthProbe`。

### 历史事务边界

`MessageHistoryRepository.commitBatch` 在历史域中核对 `(conversationId, senderId, clientMsgId)` 与载荷指纹。关系库按会话升序锁定序列表行，MongoDB 通过副本集事务内的序列文档写入检测并发冲突。`ConversationSeqAllocator` 仅为新身份计算序号，上界、消息、附件元数据与身份映射一起提交。同指纹重放沿用原提交结果。

业务域会话视图、Redis 热水位和队列发布在提交后推进。即使两个域共用数据源，也不能依靠历史回滚撤销这些副作用。恢复流程见[消息确认与故障恢复](ASSESSMENT.md#二消息确认与故障恢复)。

### 服务持久化域矩阵

| 服务 / 进程 | `enabled-domains` | 持久化职责 |
| --- | --- | --- |
| `postdesk` / `postoffice` / `postbox` | `none` | 无 DB 依赖（`readiness` 仅含 `readinessState,redis`） |
| `postbook` | `business` | 用户、安全态、好友、黑名单、群与 Epoch、会话、同步点、送达位点、版本日志、控制事件 |
| `postdepot` | `business` | 媒体对象元数据、分片上传会话与异步加工任务 |
| `postman` | `business` | 控制事件 outbox 补偿调度 |
| `ops-cli` | `business` | DLT 重放审计（`im_dlt_redrive_audit`） |
| `postmaster` | `business,history` | 群扇出任务、用户同步水位落库、消息历史、会话序列（`im_conversation_sequence`）、幂等映射、附件与撤回变更 |
| `bootstrap-all` | `business,history` | 单 JVM 全量联调装配 |

---

## 二、PostgreSQL 主实现（`storage-jdbc` + `storage-postgres`）

- **DDL 真相源**：权威建表脚本归口 `distro/postgres/schema-business.sql`（25 张表）与 `distro/postgres/schema-history.sql`（5 张表，含 `im_conversation_sequence`）；`storage-jdbc` 构建期由 jOOQ `DDLDatabase` 直接生成强类型表/列模型，`org.jooq.*` 严禁泄漏到业务层。
- **双风格访问**：普通实体表经 `JooqCrudSupport` 自动派生跨方言参数化 Upsert；高频并发表（历史、同步点、送达水位、序列、控制事件）使用显式 jOOQ DSL 表达 `GREATEST` 单调推进、`DSL.row(...).gt(...)` 元组游标与 `FOR UPDATE SKIP LOCKED` 批量争抢。
- **热点表与批写调优**：
  - 集群开启 `reWriteBatchedInserts=true`，9 张高频更新表设置 `fillfactor=70/75` 与激进 `autovacuum`（实测 98.5%–100% HOT 更新）；
  - 批写前在事务外完成 JSON 序列化并按主键升序分块（100 条/块），短事务捕获 `SQLState 40001 / 40P01` 有界重试最多 3 次；
  - `JdbcConversationControlEventRepository.nextCursor` 走 `REQUIRES_NEW` 独立事务，提交后才推进内存号段。
- **32 路分区与 Citus 水平扩展**：
  - [distro/postgres/schema-history-partitioned.sql](../../../distro/postgres/schema-history-partitioned.sql) 对 `im_message_history` 与 `im_message_id_mapping` 按 `conversation_id` 声明 32 路 HASH 分区，并内置 `im_conversation_sequence`；
  - `im_message_mutation` 主键为 `(conversation_id, mutation_id)`（辅索引 `idx_im_msg_mutation_id`），与 `im_conversation_sequence` 一同原生兼容 [distro/postgres/citus-sharding.sql](../../../distro/postgres/citus-sharding.sql) 共置分布。
- **PgBouncer 连接池**：生产前置 [distro/postgres/pgbouncer.ini](../../../distro/postgres/pgbouncer.ini)（`pool_mode=transaction`、`max_client_conn=4000`、`default_pool_size=64`）；在 PG 角色层固定超时参数：
  `ALTER ROLE <user> SET lock_timeout = '5s'; SET statement_timeout = '10s'; SET idle_in_transaction_session_timeout = '30s';`。
- **保留期自动清理**：`JdbcStorageRetentionScheduler` + `JdbcStorageRetentionCleaner` 每 60s 争抢 Redis `DistributedLeaseLock` 后，对业务表 `im_group_fanout_job`、`im_conversation_version_log`、`im_control_event` 执行 `FOR UPDATE SKIP LOCKED` 有界分表批删（默认每批 1,000 行、预算 15s）；持有 `history` 域的节点同时按安全保留窗口清理过期 `im_message_id_mapping`（不早于可见历史与承诺重放窗口，清理不回退 `im_conversation_sequence`）。

---

## 三、已内置扩展适配器

| 扩展模块 | 切换值 | 关键特性与部署脚本 |
| --- | --- | --- |
| `storage-mysql` | `mysql` | 复用 `storage-jdbc` + `MysqlSqlDialect`（`rewriteBatchedStatements=true`、`useServerPrepStmts=false`、`ON DUPLICATE KEY UPDATE pk = pk`）；脚本见 `distro/mysql/`（含 32 路 KEY 分区） |
| `storage-mongo` | `mongo` | 独立双域适配器（`message_block` 100 条/块稀疏子文档 + 历史提交依赖副本集多文档事务，映射按安全保留窗口清理）；索引与分片脚本见 [distro/mongo/README.md](../../../distro/mongo/README.md) |

---

## 四、扩展约束

- 引入只读副本前，验证重连时的复制延迟与读视图一致性。分页上界和消息必须来自同一读视图。
- 当前历史表按会话散列分区，一个分区含不同时间的消息。按时间归档不能直接删除整个散列分区，清理还需覆盖可见历史和幂等重放窗口。

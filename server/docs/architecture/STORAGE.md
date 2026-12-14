# CheeseIM 存储架构与分片运维规范

> 范围：`common-core` 存储端口、`storage-mongo`、`storage-jdbc`、`storage-postgres`、`storage-mysql`、`distro/{mongo,postgres,mysql}`。

---

## 一、核心原则与服务域矩阵

1. **在线引擎全局同构**：通过 `cheeseim.storage.type`（`mongo` / `postgres` / `mysql`，默认 `mongo`）指定单一在线引擎，同时承载 `BUSINESS` 与 `HISTORY` 域；`StorageEngineType` 在启动期拒绝跨内核混搭配置（如 `business=postgres + history=mongo`）。
2. **进程级域门控**：`common.yml` 默认 `cheeseim.storage.enabled-domains: none`，各有状态进程在 `module-*.yml` 显式声明所需域；非 Mongo 运行时或无存储域进程由 `StorageMongoAutoConfigurationFilter` 自动排除 Spring Boot Mongo 自动配置。
3. **同构物理拆库**：PostgreSQL / MySQL 支持通过 `cheeseim.storage.<engine>.history.url`（或 `history-url`）为历史域配置独立数据库与 Hikari 连接池；未配置独立地址时自动复用业务域 `DataSource`、`PlatformTransactionManager` 与 `StorageHealthProbe`（避免同一数据库重复探活）。MongoDB 进程内共用唯一 `MongoTemplate`。

| 服务 / 进程 | `enabled-domains` | 持久化职责 |
| --- | --- | --- |
| `api-server` | `none` | 无 DB 依赖（仅 Redis + Dubbo） |
| `postoffice` | `none` | 无 DB 依赖（仅 Redis + Queue） |
| `postbox` | `none` | 无 DB 依赖（推送状态机与设备 Token 全走 Redis） |
| `business` | `business` | 用户、安全态、好友、黑名单、群、成员与 Epoch、会话、同步点、送达位点、版本日志、控制事件 |
| `postman` | `business` | 控制事件 outbox 补偿调度 |
| `ops-cli` | `business` | DLT 重放审计（`dlt_redrive_audit`） |
| `postmaster` | `business,history` | 会话 seq 号段、群扇出任务、消息历史、幂等映射、附件与撤回变更 |
| `bootstrap-all` | `business,history` | 单 JVM 全量联调装配 |

---

## 二、消息历史存储模型与分片/分区

### 2.1 MongoDB（默认引擎，`storage-mongo`）

- **分块存储**：`message_block` 按 `BLOCK_SIZE = 100`（`_id = {conversationId}:{blockNo}`）将同会话连续消息以稀疏子文档 `messages.{slot}` 聚合存储，批量 `UNORDERED` bulk upsert 写入；`message_id_mapping` 独立维护幂等三元组 `(conversationId, senderId, clientMsgId)` 及 90 天 TTL 索引 `ttl_message_mapping_created_at`；`message_mutation` 以叠加层记录撤回变更，不物理删除原消息块。
- **分片集群规范**：生产部署先执行 [ensure-im-indexes.js](../../../distro/mongo/ensure-im-indexes.js)，再执行 [enable-im-sharding.js](../../../distro/mongo/enable-im-sharding.js)（16 张分片集合，重复执行幂等）：

| 集合 | Shard Key | 关键写路由约束 |
| --- | --- | --- |
| `message_block` / `message_id_mapping` / `message_mutation` | `{conversationId: "hashed"}` | 所有历史写入与变更均携带 `conversationId` |
| `conversation` / `user_conversation_sync_point` | `{ownerUserId: 1, conversationId: 1}` / `{userId: 1, conversationId: 1}` | 批写 `bulkOps` 过滤条件必须包含完整 shard key |
| `device_conversation_delivery` | `{userId: 1, deviceId: 1, conversationId: 1}` | 批写 `$max` 按复合 shard key 路由 |
| `conversation_control_event` | `{cursorShard: 1, _id: 1}` | `findAfter`、`claim`/`claimBatch`、`markDelivered`/`markDeliveredBatch` 必须携带 `cursorShard` |
| `conversation_version_log` | `{ownerUserId: 1, versionId: 1}` | `owner_version_id_version` 唯一索引 + 30 天 TTL（`2592000s`） |
| `group_member` / `group_member_epoch` | `{groupId: 1, userId: 1}` | `group_member` 额外维护 `idx_user_group {userId: 1, groupId: 1}` 支撑批量权限查询；`upsertEpochs` 携带 `groupId + userId` |
| `friendships` | `{ownerUserId: 1, friendUserId: 1}` | `saveAll` / `updateFields` / `find` 均携带完整 shard key |
| `conversation_delivery_preference` | `{conversationId: 1, ownerUserId: 1}` | 屏蔽/免打扰双写读模型 |
| `conversation_sequence` / `conversation_version_cursor` / `group_fanout_job` / `dlt_redrive_audit` | `{_id: "hashed"}` | 单文档原子 `$inc` / 租约争抢 |

### 2.2 PostgreSQL & MySQL 8.0+（`storage-jdbc` + `storage-postgres` / `storage-mysql`）

- **DDL 单一真相源**：权威建表脚本归口于 `distro/postgres/schema-{business,history}.sql` 与 `distro/mysql/schema-{business,history}.sql`（21 张业务表 + 4 张历史表）；`storage-jdbc` 构建期由 jOOQ `DDLDatabase` 直接基于 PG DDL 生成强类型表/列模型，`org.jooq.*` 严禁泄漏到业务模块。
- **双风格访问**：普通实体表通过 `JooqCrudSupport` 自动派生跨方言参数化 Upsert；高频并发表（历史、同步点、送达水位、序列、控制事件）采用显式 jOOQ DSL 表达 `GREATEST` 单调推进、`DSL.row(...).gt(...)` 元组游标与 `FOR UPDATE SKIP LOCKED` 批量争抢。
- **32 路声明式分区与 Citus 水平分片**：
  - 历史分区脚本 [distro/postgres/schema-history-partitioned.sql](../../../distro/postgres/schema-history-partitioned.sql) 与 [distro/mysql/schema-history-partitioned.sql](../../../distro/mysql/schema-history-partitioned.sql) 对 `im_message_history` 与 `im_message_id_mapping` 按 `conversation_id` 声明 32 路 HASH / KEY 分区，保留主键 `(conversation_id, seq)` 与 `(conversation_id, sender_id, client_msg_id)`；
  - `im_message_mutation` 采用复合主键 `(conversation_id, mutation_id)` 并建辅助索引 `idx_im_msg_mutation_id`，原生兼容 [distro/postgres/citus-sharding.sql](../../../distro/postgres/citus-sharding.sql) 与 `im_message_history` 按 `conversation_id` 共置分布。

---

## 三、关系型并发、连接池与保留期治理

1. **驱动与事务硬约束**：
   - PostgreSQL 集群开启 `reWriteBatchedInserts=true`，9 张热点更新表设置 `fillfactor=70/75` 与激进 `autovacuum`（实现 98.5%–100% HOT 更新）；
   - MySQL 开启 `rewriteBatchedStatements=true` 并强制关闭 `useServerPrepStmts=false`（防止动态 `IN` 打爆 `max_prepared_stmt_count`），禁用宽泛 `INSERT IGNORE`，冲突忽略统一使用 `ON DUPLICATE KEY UPDATE pk = pk`；
   - 批写前在事务外完成 JSON 序列化并按主键升序分块（100 条/块），独立短事务捕获 `SQLState 40001 / 40P01` 有界重试最多 3 次；
   - `JdbcConversationControlEventRepository.nextCursor` 走 `REQUIRES_NEW` 独立事务，提交成功后才推进内存号段，防止外层回滚导致游标撞号。
2. **PgBouncer 与连接池收敛**：
   - `common.yml` 默认每池 `maximum-pool-size: 32`，百万 DAU 集群下各服务直连数可达 1,000–2,300，PostgreSQL 生产必须前置 [distro/postgres/pgbouncer.ini](../../../distro/postgres/pgbouncer.ini)（`pool_mode=transaction`、`max_client_conn=4000`、`default_pool_size=64`）；
   - 因 PgBouncer 忽略启动 `options` 参数，上线前必须在 PG 角色层执行 `ALTER ROLE ... SET lock_timeout = '5s'; SET statement_timeout = '10s'; SET idle_in_transaction_session_timeout = '30s';`。
3. **保留期自动清理**：
   - MongoDB 依赖 TTL 索引自动回收 `conversation_control_event`（7 天）、`conversation_version_log`（30 天）、`message_id_mapping`（90 天）、`group_fanout_job`（8 天）；
   - PG / MySQL 由 `JdbcStorageRetentionScheduler` + `JdbcStorageRetentionCleaner` 定时执行（默认每 60s、每批 1,000 行、单轮预算 15s），先争抢 Redis `DistributedLeaseLock` 再对 `im_group_fanout_job`、`im_conversation_version_log`、`im_control_event`（含目标表）、`im_message_id_mapping` 四张表做 `FOR UPDATE SKIP LOCKED` 公平分表批删。

---

## 四、长期冷热分层演进边界

当前 32 路 HASH/KEY 分区解决了单会话热读写剪枝与 B-Tree 高度问题；当历史体量进入百亿行以上时，按以下两步演进：
1. 在 `StorageJdbcDataSourceFactory` 接入只读副本路由，隔离重连全量同步与历史翻页读流量；
2. 引入按时间范围分区的历史归档作业，将超过保留期（如 90–180 天）的不可变分区导出 Zstd/Parquet 块至对象存储（S3/OSS/MinIO），校验通过后执行 `DROP PARTITION` 回收在线存储。

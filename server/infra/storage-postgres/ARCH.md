# storage-postgres/ARCH.md — PostgreSQL 主存储适配器

> 状态：权威。存储扩展模型见 [STORAGE.md](../../docs/architecture/STORAGE.md)，共享内核见 [../storage-jdbc/ARCH.md](../storage-jdbc/ARCH.md)。

## 1. 职责

`storage-postgres` 是 CheeseIM 的 PostgreSQL 主存储适配器，只拥有：

- `PostgresSqlDialect`（`ON CONFLICT DO NOTHING`、`reWriteBatchedInserts` 驱动参数）；
- `StoragePostgresProperties`（`cheeseim.storage.postgres.*`）；
- `BusinessPostgresAutoConfiguration`（`@ConditionalOnStorageEngine(domain = BUSINESS, engine = POSTGRES)`，导入 `JdbcBusinessRepositoryConfiguration` 注册业务仓储、`JdbcPersistenceTransactionExecutor` 与 `JdbcStorageRetentionCleaner`）；
- `HistoryPostgresAutoConfiguration`（`@ConditionalOnStorageEngine(domain = HISTORY, engine = POSTGRES)`，同引擎且未显式指定独立 `history.url` 时直接复用 `businessPostgresDataSource`，注册 `JdbcMessageHistoryRepository` 与只读/下界 `JdbcConversationSequenceRepository`）；
- `schema-history-postgres.sql` 与 `schema-business-postgres.sql`（19 张业务表 + 5 张历史表含 `im_conversation_sequence`；生产脚本见 `distro/postgres/schema-history.sql`、`distro/postgres/schema-business.sql`，含热点表 `fillfactor=70` 与 `autovacuum` 调优）；
- `PostgresMessageHistoryContractTest`、`PostgresBusinessP2ContractTest`、`PostgresBusinessP3ContractTest`（继承 `storage-jdbc` TCK 在 H2 PostgreSQL 模式验证）与业务/历史自动装配测试。

## 2. 切换配置

- 全局切换：`cheeseim.storage.type=postgres`（`CHEESEIM_STORAGE_TYPE=postgres`）；同构双域需保持引擎一致（禁止在线跨引擎混搭），同引擎物理拆库可通过 `history.url` 独立指向历史库
- 连接配置：`cheeseim.storage.postgres.url`（历史拆库可覆写 `history.url`）、`username`、`password`、`schema-init-enabled`（默认 `false`）

- `im_user_conversation_sync_point` 保存用户会话的 `read_seq`、`delivered_seq`、`min_seq` 与 `deleted_seq`。删除标记默认 -1，逻辑隐藏期间仍保留会话行。

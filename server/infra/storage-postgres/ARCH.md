# storage-postgres/ARCH.md — PostgreSQL 存储方言适配器

> 状态：权威。修改本模块前先读根 `AGENTS.md`、`server/AGENTS.md` 与 `storage-jdbc/ARCH.md`。

## 1. 职责

`storage-postgres` 是面向 PostgreSQL 的薄方言模块，只拥有：

- `PostgresSqlDialect`（`ON CONFLICT DO NOTHING`、`reWriteBatchedInserts` 驱动参数）；
- `StoragePostgresProperties`（`cheeseim.storage.postgres.*`）；
- `BusinessPostgresAutoConfiguration`（`@ConditionalOnStorageEngine(domain = BUSINESS, engine = POSTGRES)`，导入 `JdbcBusinessRepositoryConfiguration` 注册全量 18 个业务仓储、`JdbcPersistenceTransactionExecutor` 与 `JdbcStorageRetentionCleaner`）；
- `HistoryPostgresAutoConfiguration`（`@ConditionalOnStorageEngine(domain = HISTORY, engine = POSTGRES)`，同引擎且未显式指定独立 `history-url` 时直接复用 `businessPostgresDataSource`）；
- `schema-history-postgres.sql` 与 `schema-business-postgres.sql`（21 张业务表 + 4 张历史表；生产脚本见 `distro/postgres/schema-history.sql`、`distro/postgres/schema-business.sql`，含热点表 `fillfactor=70` 与 `autovacuum` 调优）；
- `PostgresMessageHistoryContractTest`、`PostgresBusinessP2ContractTest`、`PostgresBusinessP3ContractTest`（继承 `storage-jdbc` TCK 在 H2 PostgreSQL 模式验证）与业务/历史自动装配测试。

## 2. 切换配置

- 全局切换：`cheeseim.storage.type=postgres`（`CHEESEIM_STORAGE_TYPE=postgres`）
- 按域独立切换：`cheeseim.storage.business.type=postgres` / `cheeseim.storage.history.type=postgres`
- 连接配置：`cheeseim.storage.postgres.url`（历史拆库可覆写 `history-url`）、`username`、`password`、`schema-init-enabled`（默认 `false`）

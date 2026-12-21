# storage-mysql/ARCH.md — MySQL 存储扩展适配器

> 状态：权威。存储扩展模型见 [STORAGE.md](../../docs/architecture/STORAGE.md)，共享内核见 [../storage-jdbc/ARCH.md](../storage-jdbc/ARCH.md)。

## 1. 职责

`storage-mysql` 是面向 MySQL 8.0+ / TiDB 的扩展方言模块，只拥有：

- `MysqlSqlDialect`（`ON DUPLICATE KEY UPDATE pk = pk`、`useServerPrepStmts=false` / `rewriteBatchedStatements=true` 驱动参数）；
- `StorageMysqlProperties`（`cheeseim.storage.mysql.*`）；
- `BusinessMysqlAutoConfiguration`（`@ConditionalOnStorageEngine(domain = BUSINESS, engine = MYSQL)`，导入 `JdbcBusinessRepositoryConfiguration` 注册业务仓储、`JdbcPersistenceTransactionExecutor` 与 `JdbcStorageRetentionCleaner`）；
- `HistoryMysqlAutoConfiguration`（`@ConditionalOnStorageEngine(domain = HISTORY, engine = MYSQL)`，同引擎且未显式指定独立 `history.url` 时直接复用 `businessMysqlDataSource`，注册 `JdbcMessageHistoryRepository` 与只读/下界 `JdbcConversationSequenceRepository`）；
- `schema-history-mysql.sql` 与 `schema-business-mysql.sql`（25 张业务表 + 5 张历史表含 `im_conversation_sequence`；生产脚本见 `distro/mysql/schema-history.sql`、`distro/mysql/schema-business.sql`）；
- `MysqlMessageHistoryContractTest`、`MysqlBusinessP2ContractTest`、`MysqlBusinessP3ContractTest`（继承 `storage-jdbc` TCK 在 H2 MySQL 模式验证）与业务/历史自动装配测试。

## 2. 切换配置

- 全局切换：`cheeseim.storage.type=mysql`（`CHEESEIM_STORAGE_TYPE=mysql`）；同构双域需保持引擎一致（禁止在线跨引擎混搭），同引擎物理拆库可通过 `history.url` 独立指向历史库
- 连接配置：`cheeseim.storage.mysql.url`（历史拆库可覆写 `history.url`）、`username`、`password`、`schema-init-enabled`（默认 `false`）

- 会话视图修复检查点表 `im_conversation_view_repair_checkpoint` 与同步点原始主键页共用 JDBC 实现；仓储 revision CAS 可参与调用者本地事务；当前同步自愈先提交各页视图与版本日志事务，全部页处理成功后再独立执行检查点 CAS，两者不共享提交。实时权限和普通群类型在补建事务前检查，事务内锁同步点后仅复核删除/清空水位；回绕不重置修订号。

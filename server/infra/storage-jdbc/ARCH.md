# storage-jdbc/ARCH.md — 关系型存储共享内核

> 状态：权威。修改本模块前先读根 `AGENTS.md`、`server/AGENTS.md` 与本文件。

## 1. 职责

`storage-jdbc` 是 PostgreSQL / MySQL 共享的 JDBC 存储内核，不绑定具体数据库驱动，只拥有：

- `table/`（`TableSpec<R>`、`Column<R, V>`）：零反射类型安全持久化表描述符，统一列名、主键、参数绑定与结果集映射，不侵入 `common-api` 领域模型；
- `SqlDialect` SPI：基于 `TableSpec` / `Column` 原语收口 PostgreSQL / MySQL 在原子 upsert、单调高水位、原子累加、冲突忽略与驱动超时参数上的差异；
- `StorageJdbcProperties`、`StorageJdbcDataSourceFactory`、`StorageJdbcRuntime`、`BusinessJdbcContext`、`JdbcStorageHealthProbe`：统一 HikariDataSource、连接池参数、可选建表初始化、同引擎同库连接池复用，以及基于 `SELECT 1` 的统一 `storage` 就绪探针；
- `JdbcMessageHistoryRepository`：面向 `(conversation_id, seq)` 按行布局的历史消息、附件元数据、消息映射与撤回变更统一实现；
- `JdbcPersistenceTransactionExecutor`：基于 `TransactionTemplate` 的关系型事务执行器（`isTransactionsEnabled() == true`）；
- `business/`（18 个全量业务域 JDBC 仓储与 `JdbcStorageRetentionCleaner`）：
  - 基础与账号域：`JdbcUserRepository`、`JdbcUserSecurityStateRepository`、`JdbcBlacklistRepository`、`JdbcFriendshipRepository`、`JdbcFriendRequestRepository`、`JdbcGroupRepository`、`JdbcGroupRequestRepository`、`JdbcConversationSequenceRepository`、`JdbcDltRedriveAuditStore`；
  - 群成员与会话域：`JdbcGroupMemberRepository`、`JdbcGroupMemberEpochRepository`、`JdbcUserConversationRepository`、`JdbcConversationDeliveryPreferenceRepository`；
  - 热路径水位与控制面：`JdbcUserConversationSyncPointRepository`、`JdbcDeviceConversationDeliveryRepository`、`JdbcGroupFanoutJobStore`、`JdbcConversationVersionLogRepository`、`JdbcConversationControlEventRepository`；
  - 过期清理：`JdbcStorageRetentionCleaner`（替代 Mongo TTL 索引清理已完成扇出任务、旧版本日志与过期控制事件）；
- `JdbcBusinessRepositoryConfiguration`：非自动装配的共享 `@Configuration`，由各具体方言自动装配类通过 `@Import` 引入；
- `testFixtures`：`AbstractMessageHistoryRepositoryContractTest`、`AbstractBusinessP2ContractTest`、`AbstractBusinessP3ContractTest` 共享契约测试基类，供各数据库方言模块继承验证行为等价。

## 2. 边界与依赖方向

```text
business / postmaster / postman / postbox / ops-cli
    │
    ├──> common-core: Business/History Repository + PersistenceTransactionExecutor + @ConditionalOnStorageEngine
    ├──> storage-mongo: Mongo adapter（默认）
    ├──> storage-postgres ──> storage-jdbc（PostgresSqlDialect + pgjdbc）
    └──> storage-mysql    ──> storage-jdbc（MysqlSqlDialect + mysql-connector-j）
```

- 不引入 `spring-boot-starter-jdbc`，避免在默认 Mongo 模式下触发 Spring Boot 全局 `DataSourceAutoConfiguration`；
- 不依赖具体 JDBC 驱动，由 `storage-postgres` / `storage-mysql` 各自引入；
- 业务模块严禁直接 import `com.cheeseocean.im.storage.(jdbc|postgres|mysql).*` 或 `org.springframework.jdbc.*`（由 `verifyBusinessStorageArchitectureBoundary` 强制校验）。

## 3. 不变量

- 历史消息：`persistBatch` 在单一本地事务内按 `(conversation_id, seq)` 排序后依次批插 `im_message_history` → `im_attachment_metadata` → `im_message_id_mapping`；映射冲突时回查 `(server_msg_id, seq)`，一致则幂等收敛，不一致抛 `DataIntegrityViolationException` 触发整批回滚；
- 历史查询：`findMessagesBySeqRange` 采用 `LIMIT (limit + 1)` 单次范围扫；`countUnreadMessages` 通过单条标准 SQL（`CONCAT` + `LEFT JOIN im_message_mutation`）排除自身发送、`need_unread_count = FALSE`、槽位 `REVOKED` 与撤回 overlay；
- 热点水位：`JdbcUserConversationSyncPointRepository` 与 `JdbcDeviceConversationDeliveryRepository` 均先按主键排序合并批次并基于 `SqlDialect.upsertMonotonicMax` 单语句 `GREATEST` 原子推进，保证单调递增与死锁免疫；
- 序列与租约：`JdbcConversationSequenceRepository`、`JdbcGroupFanoutJobStore`、`JdbcConversationVersionLogRepository` 通过 `FOR UPDATE` 行锁与代次（`generation`）/幂等键保障并发互斥；
- 控制事件 outbox：`JdbcConversationControlEventRepository` 主表存 `im_control_event`、目标用户拆至 `im_control_event_target(target_user_id, cursor_val, event_id)`，64 分片游标通过本地号段预留压缩数据库写往返。

# storage-jdbc/ARCH.md — 关系型存储共享内核

> 状态：权威。跨引擎存储与分片运维规范见 [STORAGE.md](../../docs/architecture/STORAGE.md)。

## 1. 职责

`storage-jdbc` 是 PostgreSQL / MySQL 共享的 JDBC 存储内核，不绑定具体数据库驱动，只拥有：

- jOOQ DDL 代码生成与运行时装配（`org.jooq:jooq`，构建期经 `DDLDatabase` 直接从权威 `distro/postgres/schema-{business,history}.sql` 生成 30 张表的强类型 `Tables.*` / `*Record` 至 `build/generated-src/jooq/main`）：
  - `StorageJdbcDataSourceFactory.createDslContext(...)`：通过 `TransactionAwareDataSourceProxy` 参与 Spring `TransactionTemplate` 事务（支持 `REQUIRED` / `REQUIRES_NEW`），挂载 `SpringJooqExceptionTranslator` 将 `SQLException` 翻译为 Spring `DataAccessException`；
  - `JooqSupport`：收口 PostgreSQL / MySQL / H2 冲突忽略插入差异（MySQL 强制 `ON DUPLICATE KEY UPDATE pk = pk`，禁用宽泛 `INSERT IGNORE`；PostgreSQL/H2 使用 `ON CONFLICT DO NOTHING`）与大小写无关包含查询；
  - `JooqCrudSupport`（单引擎双风格）：普通业务实体仓储（用户、群配置、群成员、好友、黑名单、好友/入群申请、投递偏好）直接基于生成表主键与 `UpdatableRecord` 自动派生跨方言参数化 Upsert/批写，消除手写列清单与位置绑定；高频并发、状态机与历史仓储继续使用显式 SQL DSL；
- `SqlDialect` SPI：收口 PostgreSQL / MySQL 的 `jooqDialect()`、默认驱动类、DDL 资源路径与 Hikari 驱动超时/批写参数；
- `StorageJdbcProperties`、`StorageJdbcDataSourceFactory`、`StorageJdbcRuntime`、`BusinessJdbcContext`、`JdbcStorageHealthProbe`：统一 HikariDataSource、连接池参数、可选建表初始化、同引擎同库连接池复用，以及基于 `SELECT 1` 的统一 `storage` 就绪探针；
- `JdbcMessageHistoryRepository`：面向 `(conversation_id, seq)` 按行布局的历史事务原子提交（`commitBatch`：锁 `im_conversation_sequence`、批查重与 `VALUES JOIN`、无状态 `ConversationSeqAllocator` 分号、历史/附件/带 `payload_fingerprint` 映射同事务提交）与历史读路径，支持 `minSeq` 与多区间 `visibleVersionRanges` 过滤及 `findCommittedMaxSeq(Batch)` / `findMaxPersistedSeq(Batch)`；
- `JdbcPersistenceTransactionExecutor`：基于 `TransactionTemplate` 的关系型事务执行器（`isTransactionsEnabled() == true`），仅在顶层非嵌套事务边界对可重试死锁（SQLState `40P01` / `40001`、MySQL `1213` / `1205`）执行完整事务回滚后有界重试，严禁在已进入 `rollback-only` 的嵌套事务内局部重跑；
- `business/`（业务域 JDBC 仓储、`JdbcStorageRetentionCleaner` 与 `JdbcStorageRetentionScheduler`）：
  - 基础与账号域：`JdbcUserRepository`、`JdbcUserSecurityStateRepository`、`JdbcBlacklistRepository`、`JdbcFriendshipRepository`、`JdbcFriendRequestRepository`、`JdbcGroupRepository`、`JdbcGroupRequestRepository`、`JdbcDltRedriveAuditStore`；`JdbcConversationSequenceRepository` 仅保留历史域序列表的只读诊断查询与 `min_seq` 清理下界更新（不再由业务域装配写号段）；
  - 群成员与会话域：`JdbcGroupMemberRepository`、`JdbcGroupMemberEpochRepository`（按指定用户和群列表分块读取全部成员生命周期区间）、`JdbcUserConversationRepository`、`JdbcConversationDeliveryPreferenceRepository`；
  - 热路径水位与控制面：`JdbcUserConversationSyncPointRepository`、`JdbcDeviceConversationDeliveryRepository`、`JdbcGroupFanoutJobStore`、`JdbcConversationVersionLogRepository`、`JdbcConversationControlEventRepository`；
  - 过期清理：`JdbcStorageRetentionCleaner` 与 `JdbcStorageRetentionScheduler`（按时间预算有界批删已完成扇出任务、旧版本日志、过期控制事件；`history` 域持有的映射按不早于可见历史与承诺重放窗口的安全边界清理）；
- `JdbcBusinessRepositoryConfiguration`：非自动装配的共享 `@Configuration`，由各具体方言自动装配类通过 `@Import` 引入；
- `testFixtures`：`AbstractMessageHistoryRepositoryContractTest`、`AbstractBusinessP2ContractTest`、`AbstractBusinessP3ContractTest` 共享契约测试基类，供各数据库方言模块继承验证行为等价。

## 2. 边界与依赖方向

```text
postbook / postdepot / postmaster / postman / postbox / ops-cli
    │
    ├──> common-core: Business/History Repository + PersistenceTransactionExecutor + @ConditionalOnStorageEngine
    ├──> storage-postgres ──> storage-jdbc（主实现：PostgresSqlDialect + pgjdbc + jOOQ POSTGRES）
    ├──> storage-mysql    ──> storage-jdbc（扩展：MysqlSqlDialect + mysql-connector-j + jOOQ MYSQL）
    └──> storage-mongo                    （扩展：MongoDB 双域适配器）
```

- 不引入 `spring-boot-starter-jdbc` 或 `spring-boot-starter-jooq`，避免在无存储域进程或非 JDBC 扩展引擎下触发 Spring Boot 全局 `DataSourceAutoConfiguration` / `JooqAutoConfiguration`；
- 不依赖具体 JDBC 驱动，由 `storage-postgres` / `storage-mysql` 各自引入；
- `common-api`、`common-core`、`services/*` 与 `ops-cli` 严禁直接 import `com.cheeseocean.im.storage.(jdbc|postgres|mysql).*`、`org.springframework.jdbc.*` 或 `org.jooq.*`（由 `verifyHistoryArchitectureBoundary` 与 `verifyBusinessStorageArchitectureBoundary` 强制校验）。

## 3. 不变量

- 历史提交与查询：`commitBatch` 在开启事务前准备指纹/附件/JSON 序列化，进入单一本地事务后按会话升序补缺并锁定 `im_conversation_sequence`，批查映射与已有槽位（PG 使用参数化 `VALUES JOIN`）校验 `payload_fingerprint` 与一致性；`replayOnly` 只能恢复已有映射，缺失映射按 `originalIndex` 冲突拒绝并回滚；首次群消息的候选成员版本必须为正数。随后委托 `ConversationSeqAllocator.assignBatchSeqs` 计算新身份序号，按主键升序分块（100 条/块）批写 `im_conversation_sequence`、`im_message_history`、`im_attachment_metadata`、`im_message_id_mapping`；多物理库分片按原序分段提交。冲突抛 `HistoryIdentityConflictException(originalIndex)` 回滚整批，映射槽位损坏抛 `HistoryIntegrityException`，死锁/瞬态故障整笔回滚重试（最多 3 次）。`findMessagesBySeqRange` 采用 `LIMIT (limit + 1)` 单次范围扫；`countUnreadMessages` 通过 `LEFT JOIN im_message_mutation` 排除自身发送、`need_unread_count = FALSE`、槽位 `REVOKED` 与撤回 overlay；
- 热点水位：`JdbcUserConversationSyncPointRepository` 与 `JdbcDeviceConversationDeliveryRepository` 先按主键排序合并批次并经 jOOQ 单语句 `GREATEST` upsert 原子推进（`max_seq` / `read_seq` / `min_seq` / `deleted_seq` 互不覆盖），保证单调递增与死锁免疫；`lockByKeys` 按 `(user_id, conversation_id)` 升序补齐缺失行并执行 `ORDER BY user_id ASC, conversation_id ASC FOR UPDATE`；`findViewRepairPage` 按 `(user_id, conversation_id)` 主键范围 seek 截取原始同步点页，视图/水位/权限由业务层在有界页内判断，权限与普通群类型在补建事务前检查，事务内锁同步点后仅复核删除/清空水位；`im_conversation_view_repair_checkpoint` 以永不归零的 revision CAS 推进，回绕同时增加 generation，仓储 CAS 使用本地事务原子完成初始化与更新，可加入调用者事务；当前同步自愈先提交视图与版本日志事务，再独立执行检查点 CAS，两者不共享提交，旧请求不能覆盖新一轮位置；
- 会话视图条件插入：`JdbcUserConversationRepository.createIfAbsent`/`createIfAbsentBatch` 在 PostgreSQL 上使用 `ON CONFLICT (owner_user_id, conversation_id) DO NOTHING [RETURNING owner_user_id, conversation_id]` 规避 `reWriteBatchedInserts` 返回 `SUCCESS_NO_INFO` 且不污染外层事务；在 MySQL 与 H2 上按主键升序分片插入并在命中唯一冲突（SQLState `23505` / MySQL `1062`）时仅退化该分片为逐行唯一插入，消除 `CLIENT_FOUND_ROWS` 歧义；
- 版本日志并发与锁序：`JdbcConversationVersionLogRepository.appendBatch(List<VersionLogEntry>)` 将全部分片收口至同一可重试本地事务（顶层 `executeWithUpsertRetry`），按全局 `owner_user_id` 升序分片先幂等初始化游标再显式 `SELECT ... ORDER BY owner_user_id ASC FOR UPDATE` 锁定，随后统一批量更新游标与插入日志，消除单/多增量拆分导致的反序锁竞争；
- 序列与租约：`JdbcConversationSequenceRepository` 仅提供历史库 `im_conversation_sequence` 只读查询与 `min_seq` 更新（写入收口在 `JdbcMessageHistoryRepository.commitBatch`）；`JdbcGroupFanoutJobStore` 通过 `FOR UPDATE` / `FOR SHARE` 行锁与代次（`generation`）/幂等键保障并发互斥，并对可重试死锁（SQLState `40001` / `40P01`、MySQL `1213` / `1205`）做有界退避重试；
- 控制事件 outbox：`JdbcConversationControlEventRepository` 主表存 `im_control_event`、目标用户拆至 `im_control_event_target(target_user_id, cursor_val, event_id)`，64 分片游标经独立 `REQUIRES_NEW` 事务预留号段，并在提交成功后才推进内存游标段；支持 `claimBatch`（单事务 `FOR UPDATE SKIP LOCKED`）与 `markDeliveredBatch` 批处理。
- 撤回表主键：`im_message_mutation` 主键为 `(conversation_id, mutation_id)`（辅以 `idx_im_msg_mutation_id`），原生兼容 Citus 按 `conversation_id` 共置分布。

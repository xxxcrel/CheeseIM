# CheeseIM 存储架构收敛、并发加固与冷热分层设计方案

> 状态：已落地（Stage 1–4 实施完成，全量 18 模块门禁与真实 PostgreSQL 17 集成验证通过）
> 范围：`common-core` 存储 SPI、`infra/storage-*`、`infra/config`、`distro/{postgres,mysql,mongo}` 与全服务运行时装配。

---

## 1. 设计目标与架构原则

面向自托管部署与高并发演进，CheeseIM 存储层收敛为三条核心原则：

1. **在线存储整站同构（Single Online Engine）**
   - 每次部署在 `postgres`、`mysql`、`mongo` 中选择**单一在线数据库引擎**同时承载业务域（`BUSINESS`）与历史域（`HISTORY`）。
   - **取消运行期跨内核异构混搭**（如 `business=postgres + history=mongo` 或反向组合），避免双套高可用、双套备份恢复、双套连接与故障语义带来的运维与装配复杂度。
2. **同构物理拆库（Optional Physical Split）**
   - 在同一引擎内核内，允许历史域按需配置独立的数据库地址、凭据与连接池（`history.*`）；未配置时自动复用业务库连接池与事务管理器。
   - 小规模单库零配置起步；中大规模通过独立历史实例实现 I/O、磁盘介质、备份窗口与连接池隔离。
3. **异构收敛到冷归档层（Tiered Cold Storage）**
   - 在线热历史与业务域保持同构；长周期海量历史消息的成本优化通过「在线热库分区 + 对象存储（S3 / OSS / MinIO）冷归档」解决，而非在在线热路径混用两套 B-Tree 数据库。

### 1.1 按规模阶段的演进矩阵

| 规模阶段 | 典型体量 | 在线架构 | 历史留存与扩展策略 |
| --- | --- | --- | --- |
| **Phase A：自托管 / 中小规模** | DAU ≤ 100w，总历史 < 10 亿条，TB 级以内 | 单引擎同库（PG / MySQL / Mongo 任选一） | 历史表按时间或 `conversation_id` 分区，热数据常驻 SSD |
| **Phase B：中大规模** | DAU 100w ~ 1000w，总历史 10 亿 ~ 100 亿条，数十 TB | 同构物理拆库（Business 实例 + History 实例） | History 仅保留 30~180 天热分区；超期分区压缩导出至对象存储后 `DROP PARTITION` |
| **Phase C：超大规模** | DAU > 1000w，总历史百亿 ~ 千亿条，百 TB ~ PB 级 | Business 留分布式关系库；History 演进至 LSM 宽表/KV + 对象存储 | 经统一 `MessageHistoryRepository` 端口替换在线历史引擎，上层服务零感知 |

---

## 2. 模块拓扑、服务域边界与装配收敛

### 2.1 服务-存储域归属矩阵

并非所有服务都需要全量存储域。任何服务进程只能初始化其**声明拥有**的存储域连接池、仓储与健康探针：

| 服务 / 运行入口 | 拥有存储域 | 职责说明 |
| --- | --- | --- |
| `api-server` | 无 | HTTP 入口与无状态鉴权，仅依赖 Redis 与 Dubbo |
| `postoffice` | 无 | TCP/WS 网关与连接路由，仅依赖 Redis 与队列 |
| `business` | `BUSINESS` | 用户、好友、黑名单、群、会话、权限、同步点与控制流 |
| `postman` | `BUSINESS` | 投递偏好、设备送达状态、控制事件补偿调度 |
| `postbox` | `BUSINESS` | 离线推送元数据与投递状态 |
| `ops-cli` | `BUSINESS` | DLT 审计记录读写（`DltRedriveAuditStore`） |
| `postmaster` | `BUSINESS`, `HISTORY` | 序号分配、群扇出任务、历史读写与幂等映射 |
| `bootstrap-all` | `BUSINESS`, `HISTORY` | 单 JVM 全量开发/压测装配 |

### 2.2 模块结构与域激活机制

针对当前「Mongo 按域拆（`storage-business`/`storage-history`）、关系型按引擎合（`storage-postgres`/`storage-mysql` 同时打包双域自动装配）」导致的非历史服务误拉历史连接池问题，采取以下约束：

1. **进程级域声明（强制门禁）**
   - 在 `common.yml` 默认 `cheeseim.storage.enabled-domains: ""`（无存储域）；
   - 各有状态服务在其 `module-*.yml` 中显式声明所拥有的域：
     - `module-business.yml` / `module-postman.yml` / `module-postbox.yml` / `application-ops.yml`：`cheeseim.storage.enabled-domains: business`
     - `module-postmaster.yml` / `application-all.yml`：`cheeseim.storage.enabled-domains: business,history`
   - `@ConditionalOnStorageEngine(domain = ..., engine = ...)` 必须同时满足：
     1. `domain` 在当前进程 `cheeseim.storage.enabled-domains` 中；
     2. 全局生效引擎 `cheeseim.storage.type` 等于 `engine`。
2. **模块命名对称化（已收敛）**
   - 原 `storage-business` / `storage-history` 已合并为单一 `storage-mongo`（内部通过 `BusinessMongoAutoConfiguration` / `HistoryMongoAutoConfiguration` 按域隔离），与 `storage-postgres`、`storage-mysql` 形成完全对称的「按引擎分模块、按域条件装配」拓扑。
3. **同构配置契约与启动期 Fail-Fast**
   - 保留 `cheeseim.storage.type`（`CHEESEIM_STORAGE_TYPE`，默认 `mongo`）作为唯一在线引擎开关。
   - 若环境中出现相互冲突的遗留配置（如 `cheeseim.storage.business.type` 与 `cheeseim.storage.history.type` 指向不同引擎），启动期直接抛出 `IllegalStateException` 拒绝启动，消除隐式混合态。
   - 关系型独立历史库补全完整配置项：
     ```yaml
     cheeseim:
       storage:
         type: ${CHEESEIM_STORAGE_TYPE:mongo}
         postgres:
           url: ${CHEESEIM_POSTGRES_URL:}
           username: ${CHEESEIM_POSTGRES_USERNAME:}
           password: ${CHEESEIM_POSTGRES_PASSWORD:}
           maximum-pool-size: ${CHEESEIM_POSTGRES_MAX_POOL_SIZE:32}
           minimum-idle: ${CHEESEIM_POSTGRES_MIN_IDLE:4}
           query-timeout-seconds: ${CHEESEIM_POSTGRES_QUERY_TIMEOUT_SECONDS:10}
           lock-timeout-ms: ${CHEESEIM_POSTGRES_LOCK_TIMEOUT_MS:5000}
           socket-timeout-seconds: ${CHEESEIM_POSTGRES_SOCKET_TIMEOUT_SECONDS:30}
           schema-init-enabled: ${CHEESEIM_POSTGRES_SCHEMA_INIT_ENABLED:false}
           history:
             url: ${CHEESEIM_HISTORY_POSTGRES_URL:}
             username: ${CHEESEIM_HISTORY_POSTGRES_USERNAME:${cheeseim.storage.postgres.username}}
             password: ${CHEESEIM_HISTORY_POSTGRES_PASSWORD:${cheeseim.storage.postgres.password}}
             maximum-pool-size: ${CHEESEIM_HISTORY_POSTGRES_MAX_POOL_SIZE:${cheeseim.storage.postgres.maximum-pool-size}}
             minimum-idle: ${CHEESEIM_HISTORY_POSTGRES_MIN_IDLE:${cheeseim.storage.postgres.minimum-idle}}
     ```
     `mysql` 保持完全对称结构；判定是否独立历史库时对 `url` 与 `history.url` 做 `trim()` 归一化比较。

### 2.3 零 Mongo 运行时、就绪探针与边界门禁

- **零 Mongo 过滤**：`StorageMongoAutoConfigurationFilter` 改为检查「当前进程是否声明了至少一个存储域 **且** 全局 `cheeseim.storage.type == mongo`」；非 Mongo 引擎或无存储域服务一律过滤 Spring Boot Mongo 自动装配。
- **同池去重与探针脱敏**：
  - 当 `HISTORY` 借用 `BUSINESS` 连接池时（`runtime.isOwned() == false`），复用业务域的 `JdbcTemplate`、`PlatformTransactionManager` 与 `StorageHealthProbe`，不再重复注册第二个 `DataSourceTransactionManager`，也不在每次 K8s readiness 探活时对同一数据库连续执行两次 `SELECT 1`。
  - `StorageHealthProbe` 必须使用独立短超时（≤ 2s），失败详情仅输出脱敏后的异常类名与错误码，禁止泄漏 JDBC URL、主机端口或原始 SQL。
- **Gradle 架构边界门禁补全（`server/build.gradle`）**：
  - `verifyHistoryArchitectureBoundary` 与 `verifyBusinessStorageArchitectureBoundary` 覆盖范围扩大至全部 6 个微服务与 `ops-cli`；
  - `common-core` 禁止导入范围新增 `com.mongodb.*`、`java.sql.*`、`javax.sql.*`、`com.zaxxer.hikari.*`、`org.postgresql.*`、`com.mysql.*`；
  - `verifyModuleDependencyGraphBoundary` 新增规则：禁止 `storage-jdbc` 依赖具体方言模块，禁止 `storage-mongo` 与 `storage-jdbc` 互相依赖。

---

## 3. 关系型内核重构：`SqlDialect` 原语与并发安全

### 3.1 `SqlDialect` 从“25 条静态 SQL 字典”重构为“语义原语 SPI”

当前 `SqlDialect` 仅提供 25 个 `insertXxxIgnoreSql()` 字符串，迫使所有仓储通过多步 SQL 模拟 upsert 与原子自增，直接造成 MySQL InnoDB 死锁与批写放大。重构后的 `SqlDialect` 按操作语义收口差异：

| 原语类别 | PostgreSQL 实现 | MySQL 8.0+ 实现 | 解决的问题 |
| --- | --- | --- | --- |
| **幂等单表 Upsert** | `INSERT ... ON CONFLICT (pk) DO UPDATE SET col = EXCLUDED.col` | `INSERT ... AS new_row ON DUPLICATE KEY UPDATE col = new_row.col` | 消除 `INSERT IGNORE + UPDATE` 双倍写与 S→X 锁升级死锁；兼容 MySQL 8.0.20+（不使用已废弃的 `VALUES()`） |
| **单调高水位 Upsert**（`read_seq` / `max_seq` / `delivered_seq`） | `INSERT ... ON CONFLICT (pk) DO UPDATE SET col = GREATEST(t.col, EXCLUDED.col)` | `INSERT ... AS new_row ON DUPLICATE KEY UPDATE col = GREATEST(col, new_row.col)` | 1 RTT 原子推进；消除 `UPDATE miss → INSERT IGNORE → UPDATE` 3 倍写放大与 Gap Lock 死锁 |
| **单调号段递增**（`conversation_sequence` / `control_event_cursor` / `group.membership_version` / `user_security_state`） | 单语句 `INSERT ... ON CONFLICT (pk) DO UPDATE SET val = t.val + EXCLUDED.val RETURNING val` | 热路径先执行单语句 `UPDATE t SET val = val + ? WHERE pk = ?` + `LAST_INSERT_ID(val)`；仅 0 行命中时执行 `INSERT ... ON DUPLICATE KEY UPDATE val = val + ?` | 彻底消除 `INSERT IGNORE → SELECT FOR UPDATE` 的 S→X 死锁，降低锁持有时间 |
| **严格冲突忽略插入**（仅用于真只插入不更新表） | `INSERT ... ON CONFLICT (pk) DO NOTHING` | `INSERT ... ON DUPLICATE KEY UPDATE pk = pk`（或结合唯一键捕获，**禁用宽泛 `INSERT IGNORE`**） | 杜绝 MySQL `INSERT IGNORE` 将 `NOT NULL` 违约与 `VARCHAR` 超长截断静默降级为 Warning |
| **元组游标比较** | `(a, b, c) > (?, ?, ?)` | `(a, b, c) > (?, ?, ?)` | 替代 `OR` 展开条件，恢复单次 B-Tree range seek |
| **受控批量删除 / 争抢** | `DELETE FROM t WHERE pk IN (SELECT pk FROM t WHERE ... ORDER BY pk LIMIT ? FOR UPDATE SKIP LOCKED)` | `SELECT pk ... ORDER BY pk LIMIT ? FOR UPDATE SKIP LOCKED` + 按 PK 批删 | 防止大事务锁表、主从复制延迟与多节点清理死锁 |

#### 3.1.1 基于 DDL 代码生成的 jOOQ 强类型 SQL DSL

在 `storage-jdbc` 内部采用 **jOOQ OSS（`org.jooq:jooq`，Apache 2.0，由 Spring Boot BOM 管理版本）** 替代手写 SQL 字符串与手维护表元数据，与 `common-api` 领域模型彻底解耦：

- 构建期任务 `prepareJooqInputs` / `generateJooq` 通过 `org.jooq.meta.extensions.ddl.DDLDatabase` 直接以 `distro/postgres/schema-{business,history}.sql` 为唯一事实源生成全部 25 张表的强类型表对象与 `Record`（输出到 `build/generated-src/jooq/main`，不污染源码树，且无需连接外部数据库）；
- `StorageJdbcDataSourceFactory.createDslContext(...)` 将 Hikari `DataSource` 包装为 `TransactionAwareDataSourceProxy` 并挂载 `SpringJooqExceptionTranslator`，使全部 jOOQ 语句透明参与 Spring `TransactionTemplate`（含 `REQUIRED` 与 `REQUIRES_NEW`）并将 `SQLException` 统一翻译为 Spring `DataAccessException`；
- 全量 19 个关系型仓储采用 **“单引擎、双风格”** 编写，统一使用同一 `DSLContext` 与 `DataSourceTransactionManager`（零第二套 ORM 与一级缓存冲突）：
  - **普通业务实体表**（`im_user`、`im_group`、`im_group_member`、`im_friendship`、`im_blacklist`、`im_friend_request`、`im_group_request`、`im_conversation_delivery_preference`）：经 `JooqCrudSupport` 直接基于生成表主键与 `UpdatableRecord` 自动派生跨方言参数化 Upsert（PG `ON CONFLICT (pk...) DO UPDATE` / MySQL 8.0+ `AS excluded ON DUPLICATE KEY UPDATE`）与冲突忽略插入，新增列仅需修改 `toRecord`/`toDomain` 映射；
  - **高频并发、状态机与消息历史表**：采用显式 jOOQ 类型安全 SQL DSL 精确表达 `GREATEST` 单调高水位、`DSL.row(...).gt(...)` 元组游标、`forUpdate().skipLocked()` 跳过锁抢占/批删、参数化 `dsl.batch(template).bind(...)`（保持 PG `reWriteBatchedInserts=true` 生效），并通过 `JooqSupport.insertIgnore(...)` 在 MySQL 下强制渲染 `ON DUPLICATE KEY UPDATE pk = pk`（禁用宽泛 `INSERT IGNORE`）；
- `storage-jdbc` 不引入 `spring-boot-starter-jooq` / `spring-boot-starter-jdbc`（保持默认 Mongo 模式零 JDBC/jOOQ 自动装配），并由 `server/build.gradle` 的架构门禁禁止 `common-api`、`common-core`、`services/*` 与 `ops-cli` 导入 `org.jooq.*`。

### 3.2 并发与锁顺序硬约束

1. **禁止两类 InnoDB 死锁反模式**：
   - 严禁在事务内先 `INSERT IGNORE` 再 `SELECT ... FOR UPDATE` / `UPDATE`；
   - 严禁先 `SELECT ... FOR UPDATE` / `UPDATE` 未命中再 `INSERT IGNORE`（如 `GroupFanoutJobStore.claim`、`DltRedriveAuditStore.claim` 改为先尝试插入新任务行或 `ON DUPLICATE KEY` 原子租约抢占）。
2. **批写强制确定性排序 + 固定分块**：
   - 凡多行 `batchUpdate`（含历史表、附件表、映射表、同步点表、设备送达表、控制事件主表与目标表、`saveAll`），在入事务前必须按**目标表主键升序**排序，并按固定上限（历史含大 payload 建议 100~200 行/批，轻量元数据 200~500 行/批）分块提交，防止锁顺序反转与超 MySQL `max_allowed_packet`。
   - 全部动态 `IN (...)` 查询统一经过 `JdbcSqlSupport.chunked(...)` 分块（补齐 `JdbcGroupRepository.findJoinSortedGroupIds`/`pageJoinedGroups`、`JdbcGroupRequestRepository.pageByUser`/`pageByGroups`）。
3. **死锁有限重试边界**：
   - 对独立短事务写操作（如 `claim`、号段分配、单批水位刷盘），识别 `SQLState 40001`（MySQL 1213 / PG serialization）与 `40P01`（PG deadlock），在非外层嵌套事务场景下提供最多 3 次带随机抖动（5~30ms）的自动重试。

### 3.3 彻底解除对 `batchUpdate` 返回计数（`SUCCESS_NO_INFO`）的错误依赖

启用 `reWriteBatchedInserts=true`（PG）或 `rewriteBatchedStatements=true`（MySQL）后，驱动会合法返回 `Statement.SUCCESS_NO_INFO (-2)`。后续实现必须遵守：

- **业务 upsert**：全面改用单语句方言 upsert，彻底删除 `JdbcSqlSupport.filterNotInserted(...)` 两阶段模式。
- **控制事件批写（`JdbcConversationControlEventRepository.appendBatch`）**：
  - 按 `event_id` 批内先去重并排序；
  - 写前单次批量查询已存在的 `event_id`（`WHERE event_id IN (...)`）或在 PG 上使用 `INSERT ... ON CONFLICT (event_id) DO NOTHING RETURNING event_id` 精确识别真实新插入集合；
  - 仅对真实新插入的事件写入 `im_control_event_target`，对已存在事件统一从持久化态回填，消除 `count == 0` 漏判 `-2` 导致的错误 `cursor` 与虚假 `PENDING` 状态。
- **历史消息批写（`JdbcMessageHistoryRepository.persistBatch`）**：
  - 同事务内写入历史表、附件表、映射表；
  - 校验逻辑不再把 `-2` 无条件当冲突全批回查，改为：
    - **PG**：对 `im_message_history` 和 `im_message_id_mapping` 通过批量写入或明确检查插入行数（若 `reWriteBatchedInserts=true` 导致 `-2`，仅在 `affected` 异常或通过 `ON CONFLICT (conversation_id, seq) DO NOTHING RETURNING conversation_id, seq` 精准识别缺失行），**同时校验 `(conversation_id, seq)` 冲突与 `(conversation_id, sender_id, client_msg_id)` 冲突**，发现不同 `server_msg_id` 占用同一 `(conversation_id, seq)` 时必须抛出 `DataIntegrityViolationException` 回滚整批，杜绝“历史丢行 + 映射成功”的静默裂脑。
    - **MySQL**：对历史写入使用精确行计数模式（关闭 `rewriteBatchedStatements` 或通过 `ON DUPLICATE KEY UPDATE` + 差异回查），确保任何 `(conversation_id, seq)` 碰撞都能被精确捕获并回滚。

### 3.4 事务传播、MVCC 快照、驱动参数与资源生命周期

1. **游标号段分配隔离（`REQUIRES_NEW`）**
   - `JdbcConversationControlEventRepository.nextCursor` 必须持有独立的 `PROPAGATION_REQUIRES_NEW` `TransactionTemplate`，确保 `im_control_event_cursor` 推进与提交独立于外层业务事务，且在**事务提交成功后**才更新内存 `ShardCursorRange`，避免外层事务回滚导致游标倒退与撞号。
2. **版本日志幂等写消除脏快照**
   - `JdbcConversationVersionLogRepository.appendIdempotent` 取消事务起始的普通快照 `SELECT`，改为直接锁定 `im_conversation_version_cursor` 行后，使用**锁定读（`FOR SHARE` / 当前读）**检查 `(owner_user_id, idempotency_key)` 是否存在，彻底消除 MySQL `REPEATABLE READ` 下并发提交不可见导致的版本空洞与幽灵返回值。
3. **MySQL 驱动参数修正**
   - **关闭 `useServerPrepStmts=true`**（改用客户端预编译 `useServerPrepStmts=false`），避免动态 `IN (?,?,...)` × 连接池 × 多实例打爆 MySQL `max_prepared_stmt_count`（16,382）。
   - 显式附加 `connectionTimeZone=UTC`、`forceConnectionTimeZoneToSession=true`、`connectTimeout`、`socketTimeout`，避免跨节点时区漂移与 TCP 黑洞卡死连接池。
4. **超时与建表失败关池**
   - `JdbcTemplate` 设置 `queryTimeout`（默认 10s），`TransactionTemplate` 设置 `timeout`（默认 15s），PG 连接参数设置 `connectTimeout` / `socketTimeout` / `lock_timeout`。
   - `StorageJdbcDataSourceFactory.createBusinessDataSource` / `createHistoryDataSource` 中 `initializeSchema(...)` 纳入 `try/catch`，任何异常先执行 `dataSource.close()` 再抛出，防止 Hikari 线程池泄漏。
5. **防御性边界校验**
   - `ConversationSequenceRepository.allocate(conversationId, size)` 强制校验 `size > 0`；
   - `UserConversationSyncPointRepository` / `DeviceConversationDeliveryRepository` 拒绝负 `seq`；
   - `UserConversationRepository.updateFields` 先校验用户入参字段非空且全部合法，再追加 `updatedAt`，避免空变更触发无效 `UPDATE`；
   - `JdbcDltRedriveAuditStore.claim` 与 `JdbcGroupFanoutJobStore.claim` 强制校验非空字段与 `leaseMillis > 0`，并对 `reason` 在写前按列宽归一化截断以保持重试幂等一致性。

### 3.5 仓储实现级细节加固

1. **历史消息 JSON 序列化与未读统计优化（`JdbcMessageHistoryRepository`）**
   - `options_json` / `attributes_json` 在进入写事务前完成序列化，避免在持有 DB 连接与行锁期间执行 Jackson 编码；空 Map 与默认 `MessageOptions` 写 `NULL` 而非 `"{}"`，读路径直接跳过空值反序列化。
   - `readOptions`、`readAttributes`、`extractAttachmentId` 解析异常禁止静默吞掉，必须记录带 `conversationId`/`seq`/`serverMsgId` 上下文的告警日志。
   - `countUnreadMessages` 避免在 `LEFT JOIN im_message_mutation` 条件中使用 `CONCAT(m.server_msg_id, ':REVOKED')` 触发隐式 collation 转换导致索引失效，改为按 `im_message_mutation (server_msg_id, mutation_type)` 直接等值匹配（并补充对应复合索引）或显式指定一致排序规则。
2. **控制事件仓储一致性细节（`JdbcConversationControlEventRepository`）**
   - `appendIdempotently` 与 `appendPartitioned` 统一对 `targetUserIds` 去重；
   - `partitionTargets` 按 `shardId` 升序排列后再分配游标与落库，消除跨分片锁序反转；
   - `claim` 在同一事务内回填 `targetUserIds`（避免事务外回查撞上并发过期删除返回空目标集）；
   - `markDeliveredDirectlyBatch` 按 `event_id` 排序后再分块更新。
3. **上下文事务模板与清理器装配解耦（`BusinessJdbcContext` / `JdbcBusinessRepositoryConfiguration`）**
   - `BusinessJdbcContext` 持有 `PlatformTransactionManager` 并按需派生只读/标准/独立（`REQUIRES_NEW`）`TransactionTemplate`，避免全部 18 个仓储与事务执行器共享同一个可变 `TransactionTemplate` 实例；
   - `JdbcStorageRetentionCleaner` 改为按清理能力接口（如 `List<JdbcRetentionTarget>` 或独立可选依赖）装配，避免替换任意一个具体 `Jdbc*` Bean 导致全量过期清理被 `@ConditionalOnBean` 意外禁用。

---

## 4. Schema、索引、唯一约束与过期清理治理

### 4.1 DDL 单一真相源（Single Source of Truth）

- 禁止在 `distro/{postgres,mysql}/` 与 `server/infra/storage-{postgres,mysql}/src/main/resources/` 维护两份手工修改的 SQL 文件。
- 统一以 `distro/{postgres,mysql}/schema-{business,history}.sql` 为唯一权威源，构建脚本（Gradle `processResources`）自动同步进模块 classpath；H2 兼容差异仅允许留在测试夹具（`testFixtures`）中做最小方言转换，严禁反向删减生产 DDL 的 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci` 或 PostgreSQL `fillfactor=70 / autovacuum` 参数。

### 4.2 关系型 Schema 与索引修正清单

| 表名 | 现存缺陷 | 目标修正 |
| --- | --- | --- |
| `im_message_id_mapping` | 冗余 `mapping_id VARCHAR(384)` 主键（最大拼接 401 字符溢出；InnoDB 二级索引每条冗余 1.5KB 主键） | **去冗余主键**：以 `(conversation_id, sender_id, client_msg_id)` 为复合主键（或 `BIGINT` 代理主键 + 唯一键），删除重复 `mapping_id` 列或仅在领域模型按三元组合成 ID |
| `im_message_history` / `im_message_mutation` / `im_attachment_metadata` / `im_message_id_mapping` | MySQL 使用 `TIMESTAMP(6)`（上限 2038 年，下限 `1970-01-01 00:00:01` UTC，初始同步传 `Instant.EPOCH` 严格模式异常） | 统一改为 `BIGINT NOT NULL`（UTC 毫秒时间戳），与业务域 21 张表完全一致 |
| `im_message_history` | 缺时间归档维度与分区策略 | 规划按月时间分区（PG Declarative Partitioning / MySQL Range Partitioning，将 `send_time` 或 `created_at_bucket` 纳入分区键）或按 `conversation_id` HASH 分区 + 独立归档任务 |
| `im_group_member` | MySQL 缺 `DESC` 混合方向索引致 `Using filesort`；全引擎缺 `(user_id, group_id)` 索引影响登录权限批查 `findInGroups` | MySQL 显式建 `(group_id, role_level DESC, join_time ASC)` 与 `(user_id, role_level DESC, join_time ASC)`；双引擎补建 `idx_im_group_member_user_group (user_id, group_id)` |
| `im_user_conversation` | 缺 `(owner_user_id, receive_opt, updated_at DESC)` 索引；MySQL 缺 `DESC` | 补齐 `idx_im_user_conv_owner_opt_updated (owner_user_id, receive_opt, updated_at DESC)` 与 MySQL `DESC` 索引 |
| `im_group_member_epoch` | 活跃索引未加 `UNIQUE`（与 Mongo 约束分裂） | 改为部分唯一索引（PG：`CREATE UNIQUE INDEX ... WHERE left_version_exclusive = 9223372036854775807`）或唯一约束 `uk_im_group_epoch_active (group_id, user_id, left_version_exclusive)` |
| `im_conversation_version_log` | 缺 `(owner_user_id, version_id, version)` 唯一约束 | 升级为 `UNIQUE (owner_user_id, version_id, version)` |
| `im_group_fanout_job` | 清理查询 `WHERE status = ? AND expire_at <= ?` 缺复合索引 | 补建 `idx_im_fanout_job_status_expire (status, expire_at)` |
| `im_control_event` / `im_control_event_target` | `findClaimableInShardRange` 按 64 分片发 128 次串行查询；目标索引未覆盖 `event_id` | 目标索引升级为 `(target_user_id, cursor_val ASC, event_id)` 实现 Index-Only Scan；`findClaimableInShardRange` 改为单条 `cursor_shard BETWEEN ? AND ?`（或按分片集合一次拉取） |
| `im_user` / `im_group` | `idx_im_user_nickname`、`idx_im_group_name` 被 `LOWER(col) LIKE '%kw%'` 完全绕过 | 移除无效普通 B-Tree 索引；管理端模糊检索在 PG 可选 `pg_trgm` GIN 索引，或在 MySQL 收敛为前缀检索 / 独立检索服务 |

### 4.3 MongoDB 生产索引补全（`distro/mongo/ensure-im-indexes.js`）

保持 Mongo 引擎作为一等选项时，同步修复 [ensure-im-indexes.js](file:///Users/xxxcrel/Develop/backend/java/CheeseIM/distro/mongo/ensure-im-indexes.js) 与实体声明的漂移：
- `conversation_version_log`：`owner_version_id_version` 补回 `{unique: true}`，补建缺失的 `owner_idempotency_key`（`{ownerUserId: 1, idempotencyKey: 1}, {unique: true, partialFilterExpression: {idempotencyKey: {$exists: true}}}`）；
- `conversation`：补建 `{conversationId: 1, ownerUserId: 1}`；
- `friendships`：补建 `{friendUserId: 1}`；
- `users` / `groups`：补建 `{appManagerLevel: 1, createTime: -1}` 与 `{status: 1, createTime: -1}`。

### 4.4 过期数据清理调度落地（替代 Mongo TTL）

`JdbcStorageRetentionCleaner` 必须从无调用的孤立 Bean 升级为可运维、可观测的受控清理机制：

1. **调度归属**：仅在 `BUSINESS` 域且非 Mongo 引擎下由独立定时调度器（如 `JdbcStorageRetentionScheduler`，可配置 `cheeseim.storage.retention.enabled=true`，默认间隔 `60s`）驱动；集群多副本部署通过 Redis 分布式短租约（或 DB `FOR UPDATE SKIP LOCKED`）避免全副本同时争抢清理。
2. **全表有界分批删除**：
   - `im_group_fanout_job`、`im_conversation_version_log`、`im_control_event`（级联清理 `im_control_event_target`）三条清理链路**全部强制带 `LIMIT`（默认 500~1000 行/批）**，单轮调度内循环执行直到删除行数 `< batchSize` 或达到单轮时间预算（如 5s），既能追平突发积压，又避免长事务与主从复制延迟。
3. **清理指标与保留窗口配置**：
   - 暴露配置：`cheeseim.storage.retention.version-log-days`（默认 180，与 Mongo `180d` 对齐）、`batch-size`、`interval-ms`、`max-duration-ms`。
   - 暴露 Micrometer 指标：`cheeseim_storage_retention_deleted_total{table=...}`、`cheeseim_storage_retention_duration_seconds`。

---

## 5. 历史消息冷热分层（Tiered Storage）演进设计

当在线历史表体量进入十亿~百亿级时，通过以下分层架构实现 5~10 倍存储成本压缩，同时保持在线数据库引擎同构与 `postmaster` 业务无感知：

```mermaid
flowchart LR
    PM["postmaster\n(HistoryEventListener / HistoryQueryService)"] --> Repo["TieredMessageHistoryRepository\n(实现 MessageHistoryRepository)"]
    Repo -->|"写入 + 热窗口读取\n(近 90~180 天)"| HotDB["Online History DB\n(PG / MySQL 分区表)"]
    Repo -->|"早于热水位回源读"| ColdStore["HistoryColdArchiveStore\n(S3 / OSS / MinIO)"]
    Archiver["HistoryArchiveWorker\n(离线定时归档任务)"] -->|"1. 扫描超期不可变分区\n2. Zstd 压缩块上传"| ColdStore
    Archiver -->|"3. 登记归档元数据\n(conv/time -> objectKey)"| HotDB
    Archiver -->|"4. 校验完成后\nDROP PARTITION"| HotDB
```

### 核心约束

1. **写入热路径零冷层耦合**：`persistBatch` 只写在线热库，不触碰对象存储，保证写入 p99 稳定。
2. **归档幂等与安全删除**：
   - 归档以不可变时间分区为粒度，生成按 `(conversation_id, seq)` 排序的分块文件（含页脚索引与 SHA-256 校验和）上传至对象存储；
   - 仅当对象存储写入成功、元数据索引表落库且抽样/校验和通过后，才推进热水位并 `DROP PARTITION`。
3. **透明读路由**：
   - 90%+ 的近期消息查询直接命中在线热库；
   - 仅当请求 `beginSeq` 落在已归档区间时，经元数据索引定位对象存储分段（HTTP Range Read）解压返回，并可选做短期缓存；
   - 归档边界通过 `HistoryColdArchiveStore` SPI 隔离，未开启冷归档时默认直通热库实现，零额外依赖。

---

## 6. 跨引擎契约一致性与真实数据库验证体系

### 6.1 跨引擎统一端口契约

| 端口方法 | 统一行为不变量（Mongo / PG / MySQL 必须一致） |
| --- | --- |
| `MessageHistoryRepository.persistBatch` | 同一 `(conversationId, seq)` 若已存在且 `serverMsgId` 相同则幂等成功；若 `serverMsgId` 不同则拒绝覆盖并抛出数据完整性异常 |
| `MessageHistoryRepository.findRecentMessages` / `findMessagesBySeqRange` | 强制上界保护（如 `MAX_PAGE_LIMIT = 500`），禁止透传 `Integer.MAX_VALUE` 导致 OOM |
| `ConversationSequenceRepository.allocate` | `size <= 0` 抛 `IllegalArgumentException`；并发分配严格单调无重叠 |
| `ConversationSequenceRepository.getMaxSeqBatch` | 仅返回 `maxSeq > 0` 的会话或明确统一约定，消除 `0L` 返回值差异 |
| `UserConversationSyncPointRepository.updateReadSeqBatch` / `updateMaxSeqBatch` | 单调非递减（`max` / `GREATEST`），拒绝负数，高并发无死锁、无 E11000 |

### 6.2 验证矩阵升级

保留 H2 作为本地快速单测反馈，同时引入 **Testcontainers 真实引擎验证套件**（按 CI profile 或标签触发，覆盖 PostgreSQL 17、MySQL 8.4、MongoDB 8）：

1. **批写参数真实性测试**：在 `rewriteBatchedInserts=true` 条件下验证 `persistBatch`、`appendBatch`（含批内重复与跨批重复）、`updateReadSeqBatch`、`updateDeliveredSeqBatch`、`saveAll` 的精确语义与零写放大。
2. **MySQL InnoDB 并发死锁回归测试**：32 线程并发压测 `ConversationSequenceRepository.allocate`、`GroupFanoutJobStore.claim`（同群相邻新 seq）、`DltRedriveAuditStore.claim`、`UserConversationSyncPointRepository.updateReadSeqBatch`、`ConversationControlEventRepository.nextCursor` 与 `ConversationVersionLogRepository.appendIdempotent`，要求零 `Deadlock (1213)`、零版本空洞、零幽灵数据。
3. **装配与隔离测试**：
   - 验证 `business` / `postman` / `postbox` / `ops-cli` 在开启独立 `history.url` 时**零历史连接池、零历史健康探针**；
   - 验证冲突双引擎配置启动期 fail-fast；
   - 验证纯 PG / 纯 MySQL 启动零 `MongoClient` Bean 且 readiness `storage` 正常。
4. **清理调度测试**：验证 `JdbcStorageRetentionCleaner` 多批循环清理、分批上限生效与无跨节点重复删错。

---

## 7. 分阶段落地路线图

| 阶段 | 范围 | 验收标准 |
| --- | --- | --- |
| **Stage 1：装配收敛与边界封闭** | 引入 `enabled-domains` 域声明、同构引擎校验、`history.*` 独立凭据配置、同池探针去重与脱敏、补全 `server/build.gradle` 边界门禁 | 非历史服务拆库零历史连接池；混合引擎配置 fail-fast；`./gradlew check` 全绿 |
| **Stage 2：`SqlDialect` 原语化与 P0 并发缺陷根治** | 重构 `SqlDialect` 原语；消除 8 处 InnoDB 死锁模式；修复 `appendBatch` `-2` 静默损坏、`persistBatch` `(conversation_id, seq)` 冲突检测、`nextCursor` `REQUIRES_NEW`、`appendIdempotent` 锁读；落地 3.5 节 JSON/控制事件/事务模板细节加固；关闭 MySQL `useServerPrepStmts`；补全超时与异常关池 | 真实 PG 17 + MySQL 8.4（含 `rewriteBatchedInserts=true`）并发死锁与幂等回归测试 100% 通过 |
| **Stage 3：DDL 单源化、索引补全与清理调度** | 统一 `distro/` 为唯一 DDL 源；去除 `mapping_id` 宽主键、统一历史表 `BIGINT` 毫秒时间；补齐 MySQL `DESC` 索引、`(user_id, group_id)` 索引、元组游标查询、`findClaimableInShardRange` 单查询优化与 `ensure-im-indexes.js` 漏建索引；上线 `JdbcStorageRetentionScheduler` 与指标 | 双引擎 `EXPLAIN` 无热点 `filesort` / 全表扫；清理任务持续运行无表膨胀；1w TCP 压测回归通过 |
| **Stage 4：冷热分层预留与模块对称化** | 定义 `HistoryColdArchiveStore` SPI 与分区归档方案；将 `storage-business`/`storage-history` 收敛命名对齐 `storage-postgres`/`storage-mysql` | 历史冷热分层设计可插拔接入，模块命名与依赖图完全对称 |

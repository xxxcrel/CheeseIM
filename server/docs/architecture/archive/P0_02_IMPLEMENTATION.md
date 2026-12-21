# CheeseIM Server P0-02 专项整改实施报告

> 过程记录 · 会话创建与删除重放专项实施。现行设计见[架构评估](../ASSESSMENT.md)。

| 项目 | 内容 |
| --- | --- |
| 整改项 | [MILLION_DAU_REMEDIATION.md](MILLION_DAU_REMEDIATION.md#p0-02) — P0-02 首条有效序号大于 1 时仍创建会话 |
| 基线状态 | P0-01 三轮整改与独立复验已通过（[P0_01_ACCEPTANCE_REVIEW.md](P0_01_ACCEPTANCE_REVIEW.md) §16）；本轮不修改 Kafka 错误处理器 |
| 主责与协作模块 | `postmaster`、`postbook`、`common-api`、`common-core`、`infra-state`、`storage-jdbc`、`storage-mongo` |
| 验收状态 | 代码改造、10 模块离线回归（620/621 通过、1 项外部 PostgreSQL 用例按环境变量跳过）与文档已完成；**待独立审查会话执行最终独立验收** |

---

## 1. 原始故障与修复前实测

### 1.1 代码根因定位

1. **会话存在性错误耦合 `seq == 1`**：
   - `IngressEventListener.finalizeSeqAssignment` 以 `messages.stream().anyMatch(ctx -> ctx.msg().getSeq() == 1L)` 推导 `SeqAssignmentResult.newConversation()`；
   - `IngressEventListener.createConversationIfNeeded` 与 `buildGroupFanoutEvent` 依赖该布尔值决定是否调用 `ConversationService.createSingleChatConversation` 或向 `GroupFanoutEvent` 写入 `createConversation=true`；
   - `ConversationSeqAllocator` 采用号段预留机制，合法允许空洞（`bindSequences` 失败重试、Redis 号段缓存丢失或节点崩溃导致号段废弃）。首条有效消息序号大于 1（如 `seq=2`、`seq=101`）或单侧会话缺失时，HISTORY 与 DELIVERY 正常发布，但建会话逻辑被跳过，用户无法在会话列表发现会话。
2. **建会话先读后写导致并发重复写 `INSERT` 版本日志**：
   - `ConversationSettingsMutationService.createParticipantConversation` 先执行 `stateRepository.findOne`，未命中后调用无返回值的 `stateRepository.createIfAbsent`，再无条件执行 `versionLogRepository.append(..., INSERT)`；
   - `ConversationSettingsMutationService.createGroupChatConversations` 先调用 `findExistingOwnerUserIds`，再调用无返回值的 `createIfAbsentBatch`，并对全部候选成员无条件调用 `versionLogRepository.appendBatch(..., INSERT)`；
   - 两个并发写者同时读到不存在时，虽底层唯一约束拦截重复行，但双方均追加 `INSERT` 版本日志，且双方首发 `A→B` / `B→A` 未按 `ownerUserId` 排序，在 `im_conversation_version_cursor` 行锁上存在 AB-BA 死锁风险。
3. **热状态先于建会话暴露**：
   - 修复前 `IngressEventListener.handleRuns` 先执行 `advanceUserMaxSeq` / `setConversationMaxSeq` / `userMaxSeqPersistenceWriter.enqueue`，再执行 `createConversationIfNeeded`，导致建会话 RPC 失败后热水位已提前推进。
4. **全仓 `seq == 1` 相关分支甄别**：
   - `IngressEventListener.finalizeSeqAssignment` / `buildGroupFanoutEvent`、`ConversationSeqService.SeqBatch.isNewConversation()`：属错误会话存在性判断，本轮移除并替换；
   - `RedisConversationStateStore` Lua 中 `if minBatchSeq == 1 then`：属冷缓存未读初始化保护（`minBatchSeq > 1` 时故意保持热未读键缺失，交由 `ConversationSyncServiceImpl` 回源持久化历史精确重算未读），语义正确，保持不变；
   - `ConversationVersionSyncCoordinator` 中 `anchorVersion == 1L`：属会话版本流首版本晚提交宽限判断，与消息序号无关，保持不变。

### 1.2 修复前红测实测记录

改造生产代码前编写 6 项基线红测并执行 `./gradlew --offline :postbook:test --tests '*ConversationCreationIdempotencyTest' :postmaster:test --tests '*IngressP002ConversationCreationTest' --rerun-tasks`：

| 用例 | 故障条件 | 修复前实际结果（红测） |
| --- | --- | --- |
| `ConversationCreationIdempotencyTest.concurrentSingleChatCreationShouldAppendExactlyOneInsertVersionLogPerParticipant` | 两线程在 `findOne == null` 后并发调用 `createSingleChatConversation` | **失败**：`u1` 的 `INSERT` 版本日志期望 `1`，实际 `2` |
| `ConversationCreationIdempotencyTest.concurrentGroupChatCreationShouldAppendExactlyOneInsertVersionLogPerMember` | 两线程在 `findExistingOwnerUserIds` 为空后并发调用 `createGroupChatConversations` | **失败**：成员 `u1` 的 `INSERT` 版本日志期望 `1`，实际 `2` |
| `IngressP002ConversationCreationTest.scenario02FirstSeqBindFailureRetryGetsSeq2MustStillCreateBothConversations` | `seq=1` 分配后 `bindSequences` 失败，重试拿到 `seq=2` | **失败**：HISTORY 与 DELIVERY 均发布 `seq=2`，`u1` 会话视图为 `null` |
| `IngressP002ConversationCreationTest.scenario03AbandonedInitialSegmentFirstEffectiveSeq101MustCreateBothConversations` | 首个号段 1..100 废弃，首条有效 `seq=101` | **失败**：HISTORY 确认 `seq=101`，`u1` 会话视图为 `null` |
| `IngressP002ConversationCreationTest.scenario13NormalGroupFirstEffectiveSeqGreaterThanOneMustCreateMemberConversations` | 普通群首条有效消息 `seq=101` | **失败**：`GroupFanoutEvent.isCreateConversation()` 期望 `true`，实际 `false` |
| `IngressP002ConversationCreationTest.scenario10SenderHasConversationReceiverMissingMustRepairMissingSideOnly` | 发送者已有 `s:u1:u2`，接收者缺失，新消息 `seq=11` | **失败**：接收者 `u2` 会话视图仍为 `null` |

---

## 2. 实际调用链

### 2.1 单聊（`PRIVATE`，`s:{min}:{max}`）

```text
IngressEventListener.handleRuns
  ├── Stage 2: bindStableSeqsAcrossRuns（复用 inbox seq / 历史映射 seq / ConversationSeqAllocator 批量分配）
  ├── Stage 3: HistoryEventProducer.publish / publishBatch（取得 broker ACK）
  ├── Stage 4a: ensureConversationsIfNeeded
  │     ├── ConversationStateStore.getConversationViewReadyTokens(checkConvIds)
  │     │     └── Redis conv:view_ready:{convId} 单次批查（命中 "R" 直接跳过，零 Dubbo / 零 DB）
  │     ├── 未命中 "R" 的 PRIVATE 按 conversationId 合并 max(triggerSeq)
  │     │     └── 1 次 Dubbo RPC: ConversationService.ensureSingleChatConversations(unconfirmed)
  │     │           └── ConversationSettingsMutationService.ensureSingleChatConversations
  │     │                 ├── UserConversationRepository.findExistingKeys（全存在则零事务直接返回 ready）
  │     │                 ├── 缺失键批量查 UserConversationSyncPointRepository.findByKeys
  │     │                 │     └── 仅 triggerSeq > max(maxSeq, minSeq) 允许补建（阻断旧重放复活）
  │     │                 ├── PersistenceTransactionExecutor.execute（按 owner,convId 升序）
  │     │                 │     ├── UserConversationRepository.insertIfAbsent / insertIfAbsentBatch
  │     │                 │     └── 仅对原子新插键调用 ConversationVersionLogRepository.append / appendBatchEntries(INSERT)
  │     │                 └── 提交后 ConversationViewCache.evictAfterCommit(plan)
  │     └── 仅对返回的 confirmedReady 会话执行 ConversationStateStore.markConversationViewsReadyIfUnchanged（单 key CAS Lua）
  ├── Stage 4b: advanceUserMaxSeq / advanceUserMaxSeqBatch + UserMaxSeqPersistenceWriter.enqueue + setConversationMaxSeq
  └── Stage 5: MessageProducer.publishBatch(DELIVERY) → IngressMessageInboxStore.completeBatch
```

### 2.2 普通群（`NORMAL_GROUP`，`g:{groupId}` / `ng:{groupId}`）

```text
IngressEventListener.handleRuns
  ├── Stage 4a: 同批读取 conv:view_ready:{g:/ng:}（不额外发 Dubbo）
  └── Stage 5: buildGroupFanoutEvent(..., createConversation = !"R".equals(token))
        └── 发布 TopicNames.GROUP_FANOUT（持久化可重放任务）→ inbox completeBatch

GroupFanoutEventListener.handle
  ├── createConversation == false：直接按页 fanoutBatch，零 ConversationService 调用、零就绪键读写
  └── createConversation == true：
        ├── 页前读取 expectedToken = getConversationViewReadyToken(convId)
        ├── 按 membershipVersion 分页读取 group_member_epoch（有界本地快照缓存）
        ├── 每页先调用 ConversationService.ensureGroupChatConversations(groupId, convId, members, maxSeq)
        │     ├── findExistingOwnerUserIds 过滤已存在成员
        │     ├── 缺失成员按 findByKeys 校验 maxSeq > max(maxSeq, minSeq)
        │     ├── 事务内 insertIfAbsentBatch → 仅对新插成员 appendBatch(INSERT)
        │     └── 提交后 evictAfterCommit
        ├── 再执行 fanoutBatch（发布 DELIVERY + advanceUserMaxSeqBatch + UserMaxSeqPersistenceWriter.enqueue）
        └── 仅当自首页起全部成员页完成（多页 job 须 requireCompleted）且无被抑制成员时，
            执行 markConversationViewReadyIfUnchanged(convId, expectedToken)
```

### 2.3 删除会话（`deleteConversation`）

```text
ConversationServiceImpl.deleteConversation(ownerUserId, conversationId)
  └── ConversationSettingsMutationService.deleteConversation
        ├── 事务前 resolveDeleteWatermark = max(syncPoint.maxSeq, uc:max, conv:maxSeq)
        ├── PersistenceTransactionExecutor.execute
        │     ├── UserConversationRepository.delete(ownerUserId, conversationId)
        │     ├── ConversationDeliveryPreferenceRepository.remove(ownerUserId, conversationId)
        │     ├── UserConversationSyncPointRepository.updateMaxSeq(ownerUserId, conversationId, deleteWatermark)（单调 GREATEST）
        │     └── ConversationVersionLogRepository.append(ownerUserId, conversationId, DELETE)
        ├── 提交后 ConversationViewCache.evictAfterCommit(plan)
        └── 提交后 ConversationStateStore.invalidateConversationViewReady(conversationId)（写入唯一 "D:<uuid>" 令牌）
```

---

## 3. 方案比较及最终选择依据

| 维度 | 方案 A（仅依赖 `conv:maxSeq` / `uc:max` 存在性判断） | 方案 B（本轮选型：`postbook` 批量条件建会话 + Redis 共享就绪令牌 CAS + 水位边界） | 方案 C（依赖 `HISTORY` 消费端或新增异步事件建会话） |
| --- | --- | --- | --- |
| 正确性依据 | `deleteConversation` 不删除 `conv:maxSeq` / `uc:max`，单侧删除后新消息误判为已存在而漏建；普通群在 `Ingress` 先设 `conv:maxSeq` 后 fanout，易提前跳过 | 以 DB 唯一约束 + `UserConversationSyncPoint` 水位为真相源；Redis `conv:view_ready` 仅作可失效的就绪提示，单 key CAS 阻止并发删除被旧确认覆盖 | `DELIVERY` 先于 `HISTORY` 异步建会话到达客户端，存在“收到消息但拉会话列表为空”的可见性竞态；耦合历史写库与业务库 |
| 正常热路径新增网络调用 | 需额外读取 `conv:maxSeq` / `uc:max` 才可判定 | 单聊每批 1 次 Redis 批读（500 条同会话仅 1 次 GET，多会话 1 次并发批读），**0 次 Dubbo RPC、0 次 DB 查询**；热群 fanout 阶段 **0 次额外调用** | 需将每批历史事件转发或回调业务库，增加 `HISTORY` 写路径放大 |
| 首次创建成本 | 同批多次单调 RPC | 同批合并为 **1 次批量 Dubbo RPC**；`postbook` 内按 200 键分片批查、批插与批量版本日志 | 异步延迟高且失败后 `HISTORY` 与业务会话状态难对账 |
| 批量发送放大倍数 | 无跨会话合并时 O(会话数) 次 RPC | 500 条消息分布在 1/10/500 个会话均收敛为 **1 次批量 RPC**（热态 **0 次**） | 历史微批引入业务库写锁竞争，拉大 `durableSeq` 滞后 |
| 崩溃后恢复机制 | 若先更新热状态再建会话，崩溃重试丢失信号 | 单聊在 inbox 完成前同步完成建会话；普通群在 `GROUP_FANOUT` 持久化任务内按页幂等补建；重放复用已绑定 seq 且不重记 `INSERT` 日志 | 需维护独立补偿责任与重放对账，偏离最小化原则 |
| 缓存丢失后行为 | Redis 丢失后逐条触发单次 RPC | Redis `conv:view_ready` 丢失后按批发起 1 次幂等 `ensure`，`postbook` 走 `findExistingKeys` 零事务快速返回并重建 `R` 标记 | 不依赖就绪缓存但仍受异步竞态制约 |
| 删除与清空处理 | 无法区分删除后旧消息重放与新消息 | 删除时单调落盘删除水位并写入 `D:<uuid>`；旧重放（`triggerSeq <= max(maxSeq, minSeq)`）不复活且不标记 `R`，删后新消息（`triggerSeq > floor`）立即重建并重新标记 `R` | 需在历史消费端跨服务查同步水位，增加耦合 |
| 普通群与超级群影响 | 普通群易与 fanout 脱节 | 普通群在 `GroupFanoutEventListener` 按 `membershipVersion` 快照页幂等补建，全部页完成后标记 `R`；超级群零扇出、零成员枚举 | 无法自然复用 `GroupFanoutEventListener` 的成员页快照与 checkpoint |

**最终选择**：方案 B。未新增微服务、Kafka Topic、第二套序号分配器、分布式事务、独立状态机、全局分布式锁、无界本地缓存、定时全表扫描、数据库表或 Protobuf 协议字段。

---

## 4. 修改文件及职责

| 模块 | 文件 | 职责变更 |
| --- | --- | --- |
| `common-api` | [EnsureSingleConversationRequest.java](../../../common/common-api/src/main/java/com/cheeseocean/im/common/api/dto/conversation/EnsureSingleConversationRequest.java) | 新增消息驱动单聊会话保障 DTO（携带 `triggerSeq`） |
| `common-api` | [ConversationService.java](../../../common/common-api/src/main/java/com/cheeseocean/im/common/api/conversation/ConversationService.java) | 保留既有方法，新增默认兼容的 `ensureSingleChatConversations` 与 `ensureGroupChatConversations` |
| `common-core` | [RedisKeys.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/constants/RedisKeys.java) | 新增 `convViewReady(conversationId)` 键契约（`conv:view_ready:{convId}`） |
| `common-core` | [ConversationStateStore.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/conversation/ConversationStateStore.java) | 新增 `VIEW_READY_VALUE` 与视图就绪令牌批查、CAS 标记、失效默认契约 |
| `common-core` | [UserConversationRepository.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/business/repository/UserConversationRepository.java) | 保留 `void createIfAbsent/Batch`，新增精确返回新插结果的 `insertIfAbsent`、`insertIfAbsentBatch` 与批量存在检查 `findExistingKeys` |
| `common-core` | [UserConversationSyncPointRepository.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/business/repository/UserConversationSyncPointRepository.java) | 新增多键批量同步位点查询 `findByKeys` |
| `common-core` | [ConversationVersionLogRepository.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/business/repository/ConversationVersionLogRepository.java) | 新增跨会话批量版本日志条目 `VersionLogEntry` 与 `appendBatchEntries` |
| `infra-state` | [RedisConversationStateStore.java](../../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java) | 实现 `conv:view_ready` 集群安全批查、单 key CAS Lua 批写与 `D:<uuid>` 失效写入 |
| `storage-jdbc` | [JdbcSqlSupport.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcSqlSupport.java) | `isDuplicateKey` 同步识别 MySQL 错误码 `1062` 与 SQLState `23505` |
| `storage-jdbc` | [JdbcUserConversationRepository.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcUserConversationRepository.java) | 实现方言安全原子条件插入（PG `ON CONFLICT DO NOTHING RETURNING`，MySQL/H2 唯一冲突捕获与分片降级）与 `findExistingKeys` |
| `storage-jdbc` | [JdbcUserConversationSyncPointRepository.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcUserConversationSyncPointRepository.java) | 实现 tuple `IN` 分片 `findByKeys` |
| `storage-jdbc` | [JdbcConversationVersionLogRepository.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcConversationVersionLogRepository.java) | 实现 `appendBatchEntries`（支持单用户同批多条会话连续版本分配）并统一 `appendBatch` |
| `storage-mongo` | [UserConversationRepositoryImpl.java](../../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/UserConversationRepositoryImpl.java) | 实现基于 `UpdateResult.getUpsertedId()` 与 `BulkWriteResult.getUpserts()` 的精确条件插入及 `findExistingKeys` |
| `storage-mongo` | [UserConversationSyncPointRepositoryImpl.java](../../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/UserConversationSyncPointRepositoryImpl.java) | 实现 `_id IN (...)` 批量 `findByKeys` |
| `storage-mongo` | [ConversationVersionLogRepositoryImpl.java](../../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/ConversationVersionLogRepositoryImpl.java) | 实现多会话批量版本日志 `appendBatchEntries` 并统一 `appendBatch` |
| `postbook` | [ConversationServiceImpl.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationServiceImpl.java) | 注入 `UserConversationSyncPointRepository` 与 `ConversationStateStore`，委托 `ensure*` 能力 |
| `postbook` | [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java) | 消除先读后写双写日志、按 `ownerUserId` 升序防死锁、实现 `ensureSingleChatConversations`/`ensureGroupChatConversations` 与删后水位快照/就绪失效 |
| `postmaster` | [IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) | 移除 `seq == 1` 建会话判定，调整 Stage 4a 位于 HISTORY 后与热水位/DELIVERY 前，按会话合并批调 `ensureSingleChatConversations` 并按就绪令牌驱动 `GroupFanoutEvent.createConversation` |
| `postmaster` | [GroupFanoutEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java) | 调用 `ensureGroupChatConversations(..., maxSeq)`，仅在首页起全部成员页完成且全员就绪时 CAS 标记 `conv:view_ready` |
| `postmaster` | ConversationSeqService.java（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/ConversationSeqService.java`） | 移除未调用的 `SeqBatch.isNewConversation()`（原 `startInclusive == 1L`） |

---

## 5. 并发创建与事务语义

1. **存储层唯一约束原子返回语义**：
   - **PostgreSQL（`SQLDialect.POSTGRES`）**：单条走 `INSERT ... ON CONFLICT (owner_user_id, conversation_id) DO NOTHING` 判断 `execute() > 0`；批量走 200 行分片 `INSERT ... VALUES (...), (...) ON CONFLICT (owner_user_id, conversation_id) DO NOTHING RETURNING owner_user_id, conversation_id`。不抛 `23505`（避免 PostgreSQL 事务进入 `25P02` 中止态），且规避 `reWriteBatchedInserts=true` 导致 JDBC `executeBatch()` 返回 `Statement.SUCCESS_NO_INFO (-2)` 的问题。
   - **MySQL 8.0+ 与 H2（`SQLDialect.MYSQL` / `SQLDialect.H2`）**：规避 MySQL Connector/J 默认 `CLIENT_FOUND_ROWS` 下 `ON DUPLICATE KEY UPDATE pk = pk` 对已存在行返回 `1` 的歧义，同时保持禁用宽泛 `INSERT IGNORE`。单条直接执行 `INSERT` 并捕获唯一键冲突（SQLState `23505` / MySQL `1062`）返回 `false`（MySQL 与 H2 单语句冲突不中止外层事务）；批量先执行 200 行分片多行 `INSERT`，无并发冲突时 1 次往返全部确认，仅命中冲突时将该分片退化为逐行唯一插入，精确筛出本事务新插键。
   - **MongoDB**：单条走 `upsert` + `$setOnInsert`，以 `UpdateResult.getUpsertedId() != null` 判定新插，并发 E11000（`DuplicateKeyException`）返回 `false`；批量走 `UNORDERED` `BulkOperations`，从 `BulkWriteResult.getUpserts()`（含全 11000 `BulkOperationException.getResult().getUpserts()`）按操作索引精确映射新插主键。
2. **版本日志唯一写入与防死锁**：
   - `ConversationSettingsMutationService` 仅对 `insertIfAbsent` 返回 `true` 或 `insertIfAbsentBatch` 返回的新插键追加 `INSERT` 版本日志，并添加到 `EvictPlan`；
   - 单聊、批量单聊、群聊写入前统一按 `(ownerUserId, conversationId)` 升序排序，消除双方并发首发（`A→B` 与 `B→A`）在 `im_conversation_version_cursor` 上的 AB-BA 死锁。
3. **事务提交与缓存失效边界**：
   - 视图写入与版本日志写入处于同一 `PersistenceTransactionExecutor.execute(...)` 事务中；事务异常回滚时绝不调用 `viewCache.evictAfterCommit(plan)`；
   - 全部目标视图已存在时（冷缓存恢复或丢响应重放），`findExistingKeys` / `findExistingOwnerUserIds` 直接返回，不开启数据库写事务。
   - `deleteConversation` 在事务提交后写入唯一令牌 `D:<uuid>`；`postmaster` 的 `markConversationViewReadyIfUnchanged` 使用单 key CAS Lua 核对调用 `postbook` 前读到的令牌，防止并发删除被已过期的就绪回写覆盖。

---

## 6. 崩溃恢复与重放行为

| 中断点 | 当前状态 | 重放行为与最终收敛 |
| --- | --- | --- |
| `seq=1` 分配后、`bindSequences` 前崩溃 | inbox 未绑定 seq，seq 分配器已前进，无 HISTORY/DELIVERY/视图 | 重试分配新有效序号（如 `seq=2` 或 `seq=101`）→ HISTORY 确认 → `conv:view_ready` 未命中 → `postbook` 补建双方视图（1 条 `INSERT` 日志/侧）→ 推进热状态 → 发布 DELIVERY → 完成 inbox |
| `bindSequences` 后、HISTORY 发布前崩溃 | inbox 保留 `assignedSeq` 并释放租约，无视图与热状态 | 重试复用原 `assignedSeq`，不分配第二序号，后续流程完整建会话 |
| HISTORY 成功、建会话 RPC 失败 | HISTORY 已确认；Stage 4b 热状态、`sync_point`、DELIVERY 与 `completeBatch` 均未执行 | inbox 释放并保留 `assignedSeq`；Kafka 不推进位点；重试复用原 seq，重发幂等 HISTORY，成功建会话后继续完成后续阶段 |
| 建会话事务提交成功、RPC 响应丢失 | DB 已落双方视图与 1 条 `INSERT` 日志；`conv:view_ready` 未标记，inbox 未完成 | 重试调用 `ensureSingleChatConversations`：`findExistingKeys` 命中已存在视图，零写事务、零重复 `INSERT` 日志，返回 ready 后标记 `R` 并完成 DELIVERY 与 inbox |
| 建会话与热状态成功、DELIVERY 发布失败 | DB 已落视图，Redis `uc:max` 已推进，inbox 未完成 | 重试复用原 seq：`conv:view_ready` 已为 `R`（0 次 RPC），`advanceUserMaxSeq` 因 `requested <= current` 不重复增加未读，补发 DELIVERY 并完成 inbox |
| 普通群 `GROUP_FANOUT` 第 1 页成功、第 2 页失败 | 第 1 页成员已建视图并 checkpoint，第 2 页未建，`conv:view_ready` 未标记 | 重放同一 `GroupFanoutEvent`（仍携带 `createConversation=true`）：多页任务从第 2 页续跑补建剩余成员；第 1 页成员零重复 `INSERT` 日志；下一条常规消息经单次只读确认后标记 `R` |
| 批内含重复消息与确定性冲突（P0-01 协同） | 前序 A 需先完成 HISTORY + 建会话 + 热状态 + DELIVERY + inbox | A（即使 `seq=2`）完整建会话并完成后再抛 `BatchMessageProcessingException(originalIndex)`；若 A 建会话系统失败则整批按系统异常释放重放、不产可提交索引 |

---

## 7. 删除、清空、群成员权限边界

| 业务场景 | 当前实现边界与验证结果 |
| --- | --- |
| 1. `PRIVATE` 单聊 | `persistHistory=true && !notification` 维护发送者与接收者双方 `s:{min}:{max}` 视图（自聊自动去重），与 `seq == 1` 无关 |
| 2. `NORMAL_GROUP` 普通群 | `Ingress` 不枚举成员，按 `conv:view_ready` 决定 `GroupFanoutEvent.createConversation`；`GroupFanoutEventListener` 按事件 `membershipVersion` 不可变快照页调用 `ensureGroupChatConversations` |
| 3. `SUPER_GROUP` 超级群 | 维持读扩散：不发布 `GROUP_FANOUT`，不枚举全量成员，不调用 `ensureGroupChatConversations` / `createGroupChatConversations` |
| 4. `NOTIFICATION` 通知 | `MessageOptionPolicy` / `NotificationSender` 归入 `storageNotificationList`（`n:{receiverId}`），不触发 `UserConversation` 创建，保持既有语义 |
| 5. 带 `notification` 标志的 `PRIVATE` / `GROUP` | `PRIVATE + notification=true`（`n:{receiverId}`）不建会话；`NORMAL_GROUP + notification=true`（`ng:{groupId}`）经 `GroupFanoutEvent` 在未就绪时补建 `ng:` 成员视图，与既有语义一致 |
| 6. 瞬时消息（`needHistory=false`） | 归入 `transientList`，不分配 seq，不调用 `ConversationService` |
| 7. `senderSync` 不同配置 | `senderSync` 为 Wire 兼容保留位（见 `MessageOptions` 与 `postmaster/ARCH.md` §7），`true`/`false` 均不改变双方单聊视图维护语义 |
| 8. 用户主动删除会话 | `deleteConversation` 事务内删除视图并单调落盘 `sync_point.max_seq = max(syncPoint.maxSeq, uc:max, conv:maxSeq)`，提交后写入 `conv:view_ready = D:<uuid>`；旧消息重放（`triggerSeq <= floorSeq`）不复活已删除会话且不误标 `R`；删除后真正新消息（`triggerSeq > floorSeq`）自动补建缺失侧并写 1 条新 `INSERT` 日志 |
| 9. 用户主动清空历史 | 清空边界由 `UserConversationSyncPoint.minSeq` 表达；旧消息重放（`triggerSeq <= minSeq`）不修改 `minSeq`，已删且清空时不复活会话，`pullMessagesBySeqRanges` 继续按 `minSeq + 1` 截断历史 |
| 10. 退群与重新加入 | `ConversationPermissionServiceImpl` 始终按实时 `GroupMemberRepository` 过滤，退群成员即使存在旧视图也立即不可见且不出现在新 `membershipVersion` fanout 页中；重新入群由 `GroupFacade.inviteMembers` 显式调用 `createGroupChatConversations` 幂等补建（保留已有视图时不重复写 `INSERT` 日志） |
| 11. 已撤回消息的重放 | 撤回记录持久化于 `im_message_mutation` 并失效接收方热未读；旧消息经 `im_message_id_mapping` 重放时复用原 seq，不覆盖撤回 overlay、不复活已删除会话、不凭空恢复虚假热未读 |

**当前数据模型边界说明**：`im_user_conversation` 无独立 `deleted_at`/`deleted_seq` 列，删后防复活依赖 `im_user_conversation_sync_point(max_seq, min_seq)` 单调水位。若某会话在 `seq=0`（尚未有任何消息）时即被用户删除，后续第一条消息（`seq >= 1`）严格大于 `0` 会自然重建会话；若系统存在跨机极短竞态使得“某条在途新消息 `seq=k` 尚未落 `conv:maxSeq` 且未投递，同时用户基于 `seq=k-1` 执行删除”，由于 `k > k-1`，该在途新消息按“删除后到达的新消息”重建视图，符合 IM 语义；历史中若因遗留故障出现过“删除发生在 `uc:max` 已过期且 `UserMaxSeqPersistenceWriter` 异步队列未落库且 `conv:maxSeq` 也缺失”的极端三重冷态，无法从单表区分“从未创建”与“零水位删除”，该边界已在本报告 §11 显式记录，不引入新表扩大变更面。

---

## 8. 测试场景逐项结果

### 8.1 业务场景 01–24 与撤回重放（`IngressP002ConversationCreationTest` + `ConversationCreationIdempotencyTest`）

| 编号 | 场景 | 对应测试 | 核对项 | 结果 |
| --- | --- | --- | --- | --- |
| 01 | 首条有效 `seq=1` 正常创建 | `scenario01FirstEffectiveSeq1CreatesBothViewsAndDiscoverable` | 双方视图、会话列表可发现性、各 1 条 `INSERT` 日志、HISTORY/DELIVERY、inbox 完成、未读 `0/1` | 通过 |
| 02 | `seq=1` 分配后绑定前失败，重试 `seq=2` | `scenario02FirstSeqBindFailureRetryGetsSeq2MustStillCreateBothConversations` | 首次无 HISTORY/DELIVERY，重试 `seq=2` 双方建视图与各 1 条日志、inbox 完成 | 通过 |
| 03 | 首个号段废弃，首条有效 `seq=101` | `scenario03AbandonedInitialSegmentFirstEffectiveSeq101MustCreateBothConversations` | `seq=101` HISTORY/DELIVERY、双方视图与可发现性、各 1 条 `INSERT` 日志 | 通过 |
| 04 | `seq` 已绑定，HISTORY 发布失败后重试 | `scenario04SeqBoundHistoryPublishFailureRetryReusesSeqAndCreatesViews` | 失败释放保留 `seq=2` 且零视图/零 DELIVERY；重试复用 `seq=2` 完成闭环 | 通过 |
| 05 | HISTORY 成功，建会话失败后重试 | `scenario05HistorySuccessCreateConversationFailureRetryCreatesViewsWithoutDoubleUnread` | 失败时不推进 `uc:max`/不发 DELIVERY/不标 `R`；重试复用 `seq=2` 完成闭环 | 通过 |
| 06 | 建会话成功但响应丢失 | `scenario06CreateConversationSuccessButRpcResponseLostRetryIsIdempotent` | 首次已落视图与 1 条日志；重试零新增 `INSERT` 日志并完成 DELIVERY/inbox/`R` | 通过 |
| 07 | 建会话成功，DELIVERY 失败后重试 | `scenario07CreateConversationSuccessDeliveryFailureRetryPreservesSingleInsertLogAndUnread` | 重试复用 `seq=1`，`INSERT` 日志仍为 1，接收方未读保持 `1` 不翻倍 | 通过 |
| 08 | 双方同时首次发送 | `scenario08BothSidesConcurrentlySendFirstMessageProducesSingleViewAndSingleInsertLogEach` | 并发 `u1→u2` 与 `u2→u1`，双方各 1 视图、各 1 条 `INSERT` 日志、无死锁 | 通过 |
| 09 | 多线程重复创建同一会话 | `scenario09MultiThreadedRepeatedCreationOfSameConversationProducesExactlyOneInsertLogEach` + `AbstractBusinessP3ContractTest`（H2 PG/MySQL 8 线程） | 8 线程并发调用，精确仅 1 次原子插入，各 1 条 `INSERT` 日志 | 通过 |
| 10 | 发送者已有会话，接收者缺失 | `scenario10SenderHasConversationReceiverMissingMustRepairMissingSideOnly` | `u1` 零新增日志，`u2` 补建并写 1 条 `INSERT` 日志 | 通过 |
| 11 | 接收者已有会话，发送者缺失 | `scenario11ReceiverHasConversationSenderMissingMustRepairMissingSideOnly` | `u2` 零新增日志，`u1` 补建并写 1 条 `INSERT` 日志 | 通过 |
| 12 | 双方均已有会话 | `scenario12BothSidesAlreadyExistSkipsWriteAndSubsequentHotMessageSkipsRpc` | 首次冷复核 0 写库/0 日志并标 `R`；后续热消息 0 RPC/0 DB 查询 | 通过 |
| 13 | 普通群首条有效 `seq > 1` | `scenario13NormalGroupFirstEffectiveSeqGreaterThanOneMustCreateMemberConversations` | `seq=101` 携带 `createConversation=true` 全员建视图并标 `R`；下条消息 `false` 零 RPC | 通过 |
| 14 | 普通群部分成员已存在 | `scenario14NormalGroupPartialMembersExistRepairsOnlyMissingMembers` | 已有成员 `u1/u2` 零日志，缺失成员 `u3/u4` 各补建 1 条 `INSERT` 日志 | 通过 |
| 15 | 群 fanout 部分页失败后重放 | `scenario15GroupFanoutPartialPageFailureReplayCompletesAllMembersWithoutDuplicateLogs` | 第 2 页失败不标 `R`；重放续跑第 2 页，全部 4 成员视图完整且各 1 条日志 | 通过 |
| 16 | 超级群禁止逐成员写扩散 | `scenario16SuperGroupForbidsPerMemberWriteFanoutAndConversationCreation` | 仅发 HISTORY，0 fanout、0 DELIVERY、0 建会话 RPC | 通过 |
| 17 | 通知消息与 `notification` 标志保持原语义 | `scenario17NotificationMessagesAndFlaggedPrivateGroupPreserveExistingSemantics` | `n:` 零单聊建会话，`ng:` 普通群在 `seq=11` 经 fanout 补建视图 | 通过 |
| 18 | 瞬时消息与 `senderSync` 保持原语义 | `scenario18TransientMessagesAndSenderSyncVariantsPreserveExistingSemantics` | `needHistory=false` 零建会话；`senderSync=true/false` 均正常建双方视图 | 通过 |
| 19 | 已删除会话遇旧消息重放 vs 删后新消息 | `scenario19DeletedConversationBlocksOldReplayResurrectionAndRecreatesOnNewMessage` + `deleteConversationShouldBlockOldReplayResurrectionAndAllowNewMessageRecreation` | 删除后旧 `seq=1`/`5`/`10` 重放不复活且不标 `R`；新 `seq=3`/`11` 重建并标 `R` | 通过 |
| 20 | 已清空会话遇旧消息重放 | `scenario20ClearedConversationOldReplayPreservesMinSeqAndBlocksResurrection` + `clearedHistoryMinSeqShouldPreventOldReplayResurrectionAndPreserveClearBoundary` | `minSeq` 保持不变、无多余日志，清空并删除后旧重放不复活 | 通过 |
| 21 | 已存在草稿、置顶、静音配置 | `scenario21ExistingDraftPinnedMuteSettingsNeverOverwritten` + `ensureSingleChatShouldFastPathWhenAllExistAndPreserveExistingSettingsOnSingleSidedRepair` | `attachedInfo`、`pinned`、`receiveOpt` 原样保留 | 通过 |
| 22 | 本地/Redis 缓存丢失 | `scenario22RedisAndCacheLossSafelyReverifiesIdempotentlyAndRewarmsCache` | 清空 Redis 后自动幂等复核（0 写库/0 日志）并重建 `R`，后续恢复零 RPC | 通过 |
| 23 | 跨会话批次交错 | `scenario23CrossConversationInterleavedBatchMergesIntoSingleBatchedRpc` | 5 条跨 3 会话交错合并为 1 次批量 RPC（3 会话）并全部建齐 | 通过 |
| 24 | 同批含重复消息与确定性失败 | `scenario24BatchWithDuplicateAndDeterministicConflictPreservesP001AndCreatesPrefixConversation` | 保留原冲突下标 2，前序 `A(seq=2)` 先完成建会话/inbox，后项 `C` 重放完成 | 通过 |
| 补充 | 退群重入与已撤回消息重放 | `leaveGroupAndRejoinShouldEnforceLiveMembershipAndIdempotentRejoinViewCreation`、`scenario25RevokedMessageReplayDoesNotResurrectDeletedConversationOrIncreaseUnread` | 退群立即不可见、重入幂等补建；撤回消息重放不复活删除会话且不恢复虚假热未读 | 通过 |

### 8.2 多模块全量离线回归（JUnit XML 实际汇总）

执行命令：

```bash
cd server
./gradlew --offline compileJava \
  :common-core:test :infra-state:test :storage-jdbc:test :storage-postgres:test \
  :storage-mysql:test :storage-mongo:test :postbook:test :postmaster:test \
  :postdesk:test :infra-queue:test --rerun-tasks
git diff --check
```

| 模块 | 测试套件数 | 测试总数 | 成功数 | 失败数 | 错误数 | 跳过数 | 备注 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `:common-core:test` | 27 | 72 | 72 | 0 | 0 | 0 | — |
| `:infra-state:test` | 11 | 45 | 45 | 0 | 0 | 0 | 含新增 `conv:view_ready` CAS 集群安全测试 |
| `:infra-queue:test` | 10 | 88 | 88 | 0 | 0 | 0 | P0-01 全量回归（含真实嵌入式 KRaft Broker） |
| `:storage-jdbc:test` | 2 | 5 | 5 | 0 | 0 | 0 | 含 PG `ON CONFLICT DO NOTHING RETURNING` SQL 渲染 |
| `:storage-postgres:test` | 7 | 31 | 30 | 0 | 0 | 1 | 跳过项为既有需外部 PostgreSQL 的 `RealPostgresStorageIntegrationTest` |
| `:storage-mysql:test` | 6 | 30 | 30 | 0 | 0 | 0 | H2 MySQL 模式含 8 线程并发条件插入 TCK |
| `:storage-mongo:test` | 11 | 51 | 51 | 0 | 0 | 0 | 含 `insertIfAbsent`/`insertIfAbsentBatch`/`findExistingKeys` 契约验证 |
| `:postbook:test` | 17 | 105 | 105 | 0 | 0 | 0 | 含新增 `ConversationCreationIdempotencyTest` 7 项 |
| `:postmaster:test` | 16 | 131 | 131 | 0 | 0 | 0 | 含新增 `IngressP002ConversationCreationTest` 26 项 |
| `:postdesk:test` | 16 | 63 | 63 | 0 | 0 | 0 | 兼容校验 `ConversationService` 契约 |
| **合计** | **123** | **621** | **620** | **0** | **0** | **1** | `compileJava`、全部架构边界任务与 `git diff --check` 全绿 |

---

## 9. 性能调用次数前后对比

以下数据来源于 `IngressP002ConversationCreationTest.benchmarkMillionDauCallCountsAcrossAllSixWorkloads` 实测调用计数与 `JdbcUserConversationRepository`/`JdbcConversationVersionLogRepository` 分片大小（200）推演的固定批次数；**仅反映同输入下的调用放大倍数，不作为真实生产 QPS 或 P99 延迟签收依据**。

| 工作负载 | 阶段 | 改造前 Dubbo 调用 | 改造后 Dubbo 调用 | 改造后 Redis 就绪键调用（批查/CAS） | 改造前 DB 查询/写入（含版本日志） | 改造后 DB 查/写调用与版本日志 |
| --- | --- | ---: | ---: | --- | --- | --- |
| 单条热会话消息 | 热态 | 0 | **0** | 1 GET / 0 CAS | 0 查 / 0 写 / 0 日志 | **0 查 / 0 写 / 0 日志** |
| 同会话 50 / 200 / 500 条 | 冷首发（`seq > 1`） | 0（**漏建**） | **1**（整批合并为 1 会话） | 1 GET / 1 CAS | 0（漏建） | 1 批查 / 2 行插 / 2 日志 |
| 同会话 50 / 200 / 500 条 | 热态 | 0 | **0** | 1 GET / 0 CAS | 0 查 / 0 写 / 0 日志 | **0 查 / 0 写 / 0 日志** |
| 500 条分布在 10 个会话 | 冷首发 | 10 次串行（`seq=1`）或 0（`seq>1` 漏建） | **1**（合批 10 会话） | 1 批查 / 1 批 CAS | 20 `findOne` + 20 单插 + 20 串行日志 | 1 批查（20 键）/ 1 批插（20 行）/ 1 批日志（20 条） |
| 500 条分布在 10 个会话 | 热态 | 0 | **0** | 1 批查（10 键）/ 0 CAS | 0 / 0 / 0 | **0 / 0 / 0** |
| 500 条分布在 500 个会话 | 冷首发 | 500 次串行（`seq=1`）或 0（`seq>1` 漏建） | **1**（合批 500 会话） | 1 批查（500 键）/ 1 批 CAS | 1,000 `findOne` + 1,000 单插 + 1,000 串行日志 | 5 分片批查 + 5 分片批插（1,000 行）+ 5 分片批日志（1,000 条） |
| 500 条分布在 500 个会话 | 热态 | 0 | **0** | 1 批查（500 键）/ 0 CAS | 0 / 0 / 0 | **0 / 0 / 0** |
| 已存在 500 人普通群持续发送（10 条） | 热态 | 0 | **0** | 10 次单键 GET（`Ingress`）/ fanout 0 次 | 0 / 0 / 0 | **0 查 / 0 写 / 0 日志** |
| 首次创建 500 人普通群（`seq=101`） | 首次 | 0（**漏建**） | **1**（每页 500 人 1 次） | 2 GET / 1 CAS | 0（漏建） | 1 次 `findExistingOwnerUserIds` + 3 分片批插（500 行）+ 3 分片批日志（500 条） |

---

## 10. 首次上线范围界定（无存量生产数据迁移）

CheeseIM 处于首次上线（Greenfield）阶段，不存在历史生产数据、历史版本客户端与新旧服务混部兼容需求。第二轮整改已移除面向历史存量数据的扫描/批量补建 SQL 方案及兼容分支，直接修改初始化 Schema（`distro/postgres/schema-business.sql`、`distro/mysql/schema-business.sql`）并重新生成 jOOQ 代码，收敛全部内部接口与调用方；当前版本自身的崩溃恢复、中断重放、删除/清空与并发边界由本报告 §12 覆盖。

---

## 11. 剩余风险及待独立验收事项

1. **真实外部中间件联调待补测**：
   - 本轮使用 H2 PostgreSQL/MySQL 模式、Mockito MongoDB 与内存状态存储完成了 620 项自动化回归与 8 线程并发测试；真实 PostgreSQL 17（`reWriteBatchedInserts=true` 下 `ON CONFLICT DO NOTHING RETURNING`）、真实 MySQL 8.0（`CLIENT_FOUND_ROWS` + `rewriteBatchedStatements=true`）、真实 MongoDB 副本集事务与真实 Redis Cluster（跨槽 `conv:view_ready` 批查/CAS Lua）需在集成/准生产环境实测验证。
2. **三重冷态删除边界**：
   - 如 §7 所述，若极端故障下用户删除会话时 Redis `uc:max`/`conv:maxSeq` 与持久 `sync_point` 均缺失（全为 0），则无法区分“零水位删除”与“从未创建”，旧消息重放可能重建视图；正常链路在消息交付前已写 `uc:max` 与 `conv:maxSeq` 并异步落盘 `sync_point`，删除时主动落盘水位可覆盖常规与异步延迟场景。
3. **热群 `Ingress` 单键 GET**：
   - 热态 500 人普通群连续发送时，`Ingress` 侧每批做 1 次 `conv:view_ready:g:{groupId}` 读取（批内多条同群消息只读 1 次），`GroupFanoutEventListener` 侧零额外调用；若单聊+群聊混合批次则合并为单次 Redis 集群批查。
4. **独立验收状态**：
   - 本报告不构成最终独立验收签收；须由独立审查会话按 `MILLION_DAU_REMEDIATION.md` 核验源码、并发行为、删除/清空边界、性能对照及 P0-01 兼容性后再决定是否放行进入 P0-03。

---

## 12. 第二轮专项整改（D1–D6 修复与 D7 评估）

> 本节记录针对 `P0_02_ACCEPTANCE_REVIEW.md` 缺陷 D1–D6 的代码改造、契约收敛、D7 边界核验与回归结果；原始独立验收报告未作任何修改。

### 12.1 整改前红测基线与修复后转绿对照

执行独立探针命令（`P002GreenfieldIndependentAuditTest`、`P002GroupAndDeleteIndependentAuditTest`、`P002VersionLogLockOrderAuditTest`、`P002MongoVersionLogAuditTest`）：

| 缺陷 | 探针用例 | 整改前（红测基线） | 整改后 |
| --- | --- | --- | --- |
| D1 | `P002GroupAndDeleteIndependentAuditTest.probeD1...` | **FAIL**（`u3` 视图为空，无版本 `R` 跳过补建） | **PASS** |
| D2 | `P002GreenfieldIndependentAuditTest.probeD2...` | **FAIL**（`max_seq=2` 污染用户进度，在途 `seq=2` 被抑制） | **PASS** |
| D3 | `P002GreenfieldIndependentAuditTest.probeD3...` | **FAIL**（首次失效异常后未补偿，`viewReady` 保持 `"R"`） | **PASS** |
| D4 | `P002VersionLogLockOrderAuditTest.probeD4...` | **FAIL**（加锁顺序 `[u9, u1]` 违背升序） | **PASS** |
| D5 | `P002MongoVersionLogAuditTest.probeD5...` | **FAIL**（并发 `$inc + find` 丢失版本 1，`u1Versions=[2]`） | **PASS** |
| D6 | `P002GreenfieldIndependentAuditTest.probeD6...` | **FAIL**（`triggerSeq=0` 绕过删除保护复活已删会话） | **PASS** |

### 12.2 D2：独立 `deleted_seq` 删除边界（方案 S2）

- **持久化模型**：
  - `distro/postgres/schema-business.sql` 与 `distro/mysql/schema-business.sql` 为 `im_user_conversation_sync_point` 新增 `deleted_seq BIGINT NOT NULL DEFAULT 0`；通过 `./gradlew --offline :storage-jdbc:generateJooq --rerun-tasks` 重新生成 jOOQ 表与记录类；
  - `UserConversationSyncPoint`、`UserConversationSyncPointDoc`、`JdbcUserConversationSyncPointRepository`、`UserConversationSyncPointRepositoryImpl` 同步增加 `deletedSeq`、`updateDeletedSeq`（`GREATEST` / `$max` 单调写）、`lockByKeys`（事务内按 `(user_id, conversation_id)` 升序锁行）与 `findMissingViewCandidates`（反连接缺失视图候选）。
- **四水位清晰语义**：
  - `max_seq`：用户已接收/已推进的最高消息进度（异步批量 `GREATEST`/`$max` 写入，不覆盖 `deleted_seq`）；
  - `read_seq`：用户已读进度（单调写，不覆盖 `deleted_seq`）；
  - `min_seq`：用户清空历史可见下界（**排除边界**：`ConversationSyncServiceImpl` 历史查询起点为 `min_seq + 1`，`seq <= min_seq` 不可见，`seq > min_seq` 可见）；
  - `deleted_seq`：用户主动删除会话的消息边界（**排除边界**：`triggerSeq <= deleted_seq` 禁止复活，`triggerSeq > deleted_seq` 允许重建）。
- **删除与创建并发串行化**：
  - `deleteConversation` 仅采信用户自身可证明进度 `max(hot uc:max, hot uc:read, db max_seq, db read_seq, db min_seq, db deleted_seq)`，绝不读取全局 `conv:maxSeq`，绝不改写 `max_seq`；
  - 统一全局表锁序：`im_user_conversation_sync_point`（按 `(owner, conv)` 升序）→ `im_user_conversation` → `im_conversation_delivery_preference` → `im_conversation_version_cursor` → `im_conversation_version_log`；
  - `ensureSingleChatConversations` / `ensureGroupChatConversations` 乐观初筛后，在写事务内先调用 `syncPointRepository.lockByKeys` 获取行锁当前读复核 `triggerSeq > max(deleted_seq, min_seq)`，消除“先查后写”并发复活竞态；
  - 极端冷态（Redis 与 DB 全部进度为 0）：`deleted_seq` 保持 `0`（不借全局 `conv:maxSeq` 臆断，防止吞掉未见消息），由可复现实验 `d2ExtremeColdStateDeleteLeavesZeroBoundaryReproducibleExperiment` 固定边界。

### 12.3 D1：群成员与会话视图事务收敛及版本化 `R:<membershipVersion>`

- **事务内收敛**：
  - `ConversationViewCache` 与 `ConversationSettingsMutationService` 提升为 Spring `@Component`，`GroupMembershipCommandServiceImpl` 构造器注入二者（无同服务 Dubbo 自调用）；
  - `createGroup` 与 `addMembers`（含 `inviteMembers`）在同一本地 `transactionExecutor.execute(...)` 内，仅对 `NORMAL_GROUP` 调用 `createGroupConversationsInCurrentTransaction` 原子补建成员视图与 `INSERT` 版本日志（不覆盖已有成员草稿/置顶/静音）；视图或日志写失败整体回滚群、成员、epoch 与 `membershipVersion`；
  - `SUPER_GROUP` 及建群/加人超阈值自动升格的群禁止创建全员视图；`GroupFacade` 与 `ServerAdminController` 移除独立二段 `ConversationService` RPC 调用（同步消除 D7.2 `SUPER_GROUP` 误建视图）；
  - 显式入群/退群重入通过领域方法 `createGroupConversationsInCurrentTransaction` 完成，禁止复用 `triggerSeq=0`。
- **普通群版本化就绪标记**：
  - `ConversationStateStore.groupViewReadyValue(membershipVersion)` 产出 `R:<membershipVersion>`；
  - `IngressEventListener` 对 `g:` 与 `ng:` 分别独立比对 `R:<membershipVersion>`；
  - `GroupFanoutEventListener` 仅在自首页起全页确认且无抑制缺失侧时 CAS 写入 `R:<membershipVersion>`；分页断点续跑（`startedFromBeginning == false`）禁止标就绪；Redis Lua 脚本阻断 `R:<v1>` 覆写 `R:<v2>`（`v2 > v1`）。

### 12.4 D3：Redis 就绪标记可靠性与无后续消息自愈

- **独立 TTL 与状态机**：
  - `cheeseim.state.conversation.view-ready-ttl-seconds`（环境 `CHEESEIM_STATE_CONVERSATION_VIEW_READY_TTL_SECONDS`，默认 `600s`），独立于 7 天热水位；
  - 冷未命中在调用 `postbook` 前通过 `CLAIM_VIEW_PROBE_SCRIPT` 原子写入非空探针 `P:<uuid>`（TTL ≤ 60s），消除 `D:*` 被淘汰回 `null` 后的 `null -> R` ABA（R06）；
  - `deleteConversation` 事务前预写 `DEL:<uuid>`（TTL ≤ 30s，Redis 异常时 fail-open 不阻塞删除可用性），事务回滚时 `finally` 尽力转为 `D:*`（R04），提交后经既有 `PostCommitCacheInvalidator` 写入 `D:<uuid>` 并承担有界指数退避补偿（R01）；`MARK_VIEW_READY_CAS_SCRIPT` 拒绝任何针对 `DEL:*` 状态的写入（R03/R05）。
- **无后续消息的数据库事实自愈（R08 / R10）**：
  - `ConversationServiceImpl.syncConversations` 入口先执行 `reconcileMissingViewsForUser(ownerUserId)`：通过 `syncPointRepository.findMissingViewCandidates` 反连接找出缺失视图，依据持久化 `max_seq > max(deleted_seq, min_seq)`（以及 `deleted_seq > 0` 时对未刷库热 `uc:max` 的批量探测），经 `ConversationPermissionServiceImpl.filterAccessible` 实时权限校验与 `GroupRepository` `NORMAL_GROUP` 过滤（排除退群成员与 `SUPER_GROUP`）后，在事务内 `lockByKeys` 复核并幂等补建视图与 `INSERT` 版本日志，当次增量同步即可返回。

### 12.5 D4 / D5：JDBC 与 MongoDB 版本日志并发正确性

- **D4（JDBC）**：
  - `JdbcConversationVersionLogRepository.appendBatch(List<VersionLogEntry>)` 移除 `singleDeltaOwners`/`multiDeltaOwners` 拆分，所有分片合并至同一本地事务（顶层 `executeWithUpsertRetry`，嵌套事务不局部重跑），每分片按全局 `owner_user_id` 升序先幂等建游标再显式 `SELECT ... ORDER BY owner_user_id ASC FOR UPDATE` 锁定，再批量更新游标与写入日志；
  - `JdbcPersistenceTransactionExecutor` 在顶层事务边界执行死锁整事务回滚重试（`40P01`/`40001`/`1213`/`1205`），嵌套事务内禁止局部重试。
- **D5（MongoDB）**：
  - `ConversationVersionLogRepositoryImpl.appendBatch(List<VersionLogEntry>)` 移除先 bulk `$inc` 后独立 `find` 的竞态路径，改为按 `ownerUserId` 升序逐 owner 执行单文档原子 `findAndModify($inc, returnNew=true)`（缺失时 `ensureVersionCursor` 经 `$setOnInsert` 捕获 E11000 恢复），随后合并 1 次 `BulkMode.ORDERED` 批量插入日志；
  - 调用放大：热游标批含 `K` 个不同 owner 时为 `K` 次 `findAndModify` + `1` 次 `bulkOps.execute`（共 `K + 1` 次操作）；事务原子性依赖 `cluster` 副本集事务（`all-in-one` 单节点下日志批量插入失败抛错并由客户端 5s 宽限期回退全量收敛）。

### 12.6 D6：首次上线接口收敛

| 契约 | 变更 |
| --- | --- |
| `ConversationService` | 删除 `createSingleChatConversation`、`createGroupChatConversations`；`ensureSingleChatConversations` 与 `ensureGroupChatConversations` 移除 `default` 降级体；消息驱动路径强制 `triggerSeq > 0`，否则立即抛 `IllegalArgumentException` |
| `UserConversationRepository` | 统一收敛为抽象 `boolean createIfAbsent`、`List<ConversationKey> createIfAbsentBatch`、`Set<ConversationKey> findExistingKeys`；删除 `insertIfAbsent` / `insertIfAbsentBatch` 及非原子 `default` 先查后写实现 |
| `ConversationVersionLogRepository` | 统一收敛为抽象 `void appendBatch(List<VersionLogEntry>)` + 便捷重载；删除 `appendBatchEntries` |
| `ConversationServiceImpl` | 构造器由 5 个收敛为 1 个 Spring 主构造器 + 1 个包级测试构造器，所有运行依赖非空注入，移除 `ObjectProvider` 与空跳过分支 |
| `GroupMembershipCommandServiceImpl` / `GroupFacade` / `ServerAdminController` | 收敛为单一非空构造器；移除 `GroupFacade` 与 `ServerAdminController` 对 `ConversationService` 的二段调用与依赖 |

### 12.7 D7 边界复核

- **D7.1（热单聊删除极短 TOCTOU 窗口）**：范围显著**缩小**。虽在 `Ingress` 命中 `R` 与 `deleteConversation` 预写 `DEL:*` 之间仍存在亚毫秒级窗口，但一旦该消息落盘 `sync_point.max_seq > deleted_seq`（或热 `uc:max > deleted_seq`），即使永久无下一条消息，客户端重连同步 `syncConversations` 仍可自动自愈补建视图；
- **D7.2（`ServerAdminController` 对超级群误建视图）**：已**彻底消除**。

### 12.8 第二轮性能调用次数复验（本地仿真计数，非生产 QPS）

来源：`P002Round2GroupAndPerfTest` 实测调用计数（`[P0-02-SIM]`）：

| 场景 | 建会话 Dubbo RPC | `conv:view_ready` 读批 | 冷探针 `P:*` 批 | CAS 批 | 新增 `INSERT` 版本日志 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 热单聊 1 / 50 / 200 / 500 条 | 1（首条后热态 **0**） | 1 / 50 / 200 / 500 | 1 | 1 | 2 |
| 500 条跨 10 会话（10 批 × 50 条） | 1（后续 9 批 **0**） | 10 | 1 | 1 | 20 |
| 500 条跨 500 全新会话（10 批 × 50 条） | 10（按批合并） | 10 | 10 | 10 | 1,000 |
| 500 会话 Redis 集中失效恢复 | 10（只读复核） | 10 | 10 | 10 | **0**（零写库） |
| 500 人普通群连续发送 50 条 | 1（后续 49 条 **0**） | 50（Ingress 单键） | 1 | 1 | 500 |
| 500 人普通群加 1 人后连发 21 条（V1→V2） | 2（首条 2 页确认，后续 20 条 **0**） | 21 | 0（直接由 `R:1` 升 `R:2`） | 1 | **1**（仅新成员） |
| 单用户并发 20 会话首次创建 | 20（各会话并发 1 次） | 20 | 20 | 20 | 40 |

- 缩短 `conv:view_ready` TTL 至 `600s` 的负载影响：单个活跃会话每 10 分钟最多触发 1 次冷未命中只读确认 RPC（0 写事务、0 版本日志）；100 万同时活跃会话按均匀分布折合 `~1,667` 次/秒单批可合并只读查询（批大小 50 时约 `~33` 批/秒 `findExistingKeys`），且可经 `CHEESEIM_STATE_CONVERSATION_VIEW_READY_TTL_SECONDS` 独立调优。

### 12.9 第二轮全模块离线回归结果（JUnit XML 实际统计）

| 模块 | Suites | Tests | Pass | Fail | Error | Skip | 备注 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `common-api` | 5 | 7 | 7 | 0 | 0 | 0 | — |
| `common-core` | 27 | 72 | 72 | 0 | 0 | 0 | — |
| `config` | 1 | 13 | 13 | 0 | 0 | 0 | 含 `cluster.yml` 无 `localhost` 门禁 |
| `infra-state` | 11 | 46 | 46 | 0 | 0 | 0 | 含 `P:*`/`DEL:*`/`R:<v>` 与独立 TTL 验证 |
| `infra-queue` | 10 | 88 | 88 | 0 | 0 | 0 | P0-01 消费位点与重放可靠性全量回归 |
| `storage-jdbc` | 2 | 5 | 5 | 0 | 0 | 0 | — |
| `storage-postgres` | 8 | 34 | 33 | 0 | 0 | 1 | 跳过 1 项需外部 PG 的 `RealPostgresStorageIntegrationTest` |
| `storage-mysql` | 6 | 31 | 31 | 0 | 0 | 0 | 含反连接、锁序与死锁整事务重试 TCK |
| `storage-mongo` | 12 | 54 | 54 | 0 | 0 | 0 | 含 D5 并发区间、E11000、op 计数与 `deletedSeq` |
| `postbook` | 19 | 130 | 130 | 0 | 0 | 0 | 含原有 D2/D3/D6 探针与新增 23 项第二轮回归 |
| `postmaster` | 18 | 141 | 141 | 0 | 0 | 0 | 含原有 D1 探针与新增 10 项群版本/性能回归 |
| `postdesk` | 16 | 64 | 64 | 0 | 0 | 0 | 含 `SUPER_GROUP` 与零 `ConversationService` 依赖验证 |
| `postoffice` / `postman` / `postbox` / `postdepot` / `bootstrap-all` | 46 | 180 | 180 | 0 | 0 | 0 | 补跑其余全部受影响服务与启动模块 |
| **本次实跑合计（17 模块）** | **181** | **865** | **864** | **0** | **0** | **1** | `compileJava`、架构门禁、`verifyCodeConventions`、`git diff --check` 全绿 |

### 12.10 仍存在的真实可靠性风险与待独立复验项

1. **双重故障极小窗口（P1-04 关联）**：若同时发生（a）Redis 残留错误 `R` 跳过建会话、（b）`UserMaxSeqPersistenceWriter` 内存缓冲尚未刷库且进程崩溃丢失 `max_seq`（对应 P1-04 待整改）、（c）Redis `uc:max` 同刻丢失、且（d）此后永久无后续消息，则 `sync_point.max_seq` 停留在 `<= deleted_seq` 导致 `postbook` 无法仅凭自身库发现历史库中的新消息。
2. **Redis 异步主从切换回滚（R07）**：异步主从切换可能回滚 `D:*`/`DEL:*` 为旧 `R`，Redis 侧最坏持续时间受 `viewReadyTtlSeconds`（默认 600s）封顶，单用户侧重连调用 `syncConversations` 即刻由数据库事实自愈。
3. **极端冷态删除**：用户未曾产生任何 `max_seq`/`read_seq`/`min_seq` 且 Redis 热水位为空时删除，`deleted_seq=0`，旧消息重放可按“首次可见消息”重建视图。
4. **MongoDB 单节点非事务模式**：`all-in-one`（`transactionsEnabled=false`）下版本游标递增后批量日志插入失败会留下版本空洞，依赖 `ConversationVersionSyncCoordinator` 5s 宽限期超时后回退全量同步兜底；生产集群必须运行副本集并启用多文档事务。
5. **待独立复验项**：本机无隔离 Docker 运行时（`docker not found`），真实 PostgreSQL 17（MVCC + `FOR UPDATE` + `reWriteBatchedInserts=true`）、真实 MySQL 8.0（InnoDB `REPEATABLE READ` + 间隙锁/死锁 `1213`）、真实 MongoDB ReplicaSet 事务回滚、以及真实 Redis Cluster 跨槽 Lua 与 failover 故障演练须在隔离可销毁的中间件环境中独立复验。


## 13. 第三轮 S01 实施与独立复验（2026-12-21）

**状态：P0-02 专项通过，S01 候选饥饿阻断解除。** 依据 [独立验收报告](P0_02_ACCEPTANCE_REVIEW.md) §11，已有可证明同步点、合法尾项持续可访问、客户端继续同步且存储最终成功时，无权限前缀不再永久遮蔽合法尾项。§12 保留第二轮历史；本结论不代表百万 DAU 生产容量验收。

最终方案以原始 `(user_id, conversation_id)` keyset 替代验收报告 §10 的动态 CASE 优先级与候选反连接提案，同一同步点仓储承载原始页与持久检查点，无客户端协议、Redis Lua 或后台任务改动。每请求最多两页、400 个原始项、200 个补建候选；过滤项也推进，剩余额度限制下一页大小。空页或短页回绕，起点已确认扫完时不写检查点。排序变化无需 rank 升降处理，游标前插入与权限恢复依靠后续回绕覆盖。

权限和普通群类型在补建事务前检查，事务内锁同步点后仅复核删除/清空水位；先提交各页视图与版本日志，整个扫描批成功后至多一次独立检查点 CAS。revision/generation/旧位置阻止过期进度回写；失败保留原检查点，已提交页通过条件插入幂等重放。CAS 不提供业务排他执行，不能消除并发退群竞态或同用户重复扫描。

独立复验重跑七模块共 **488 项，全部通过、无跳过**，其中隔离 PostgreSQL 17 实际执行原 JDBC 集成测试并补证分页、并发首写 CAS、回绕拒绝旧写、事务回滚和游标前插入。业务层使用真实服务与内存仓储/事务仿真；MySQL 为 H2 方言 TCK，Mongo 为查询/CAS mock，未验证真实 InnoDB 或 ReplicaSet 故障。详细命令和证据见验收报告 §11.1–11.3。

扫描成本保留：PG 单用户 10,000 点的首部/深部 200 行原始页均命中主键 Index Scan（0.045/0.048ms），仅代表该数据集的查询。全部已有视图时，一轮仍约需 26 次同步、51 次原始页查询、50 次存在性批查及至多 26 次 CAS；这是算法计数，不是重连风暴吞吐。无同步点或 deleted=0 且 DB max 未越过 min 的热领先缺口、异步刷库与 Redis 同时丢失、极冷删除及非事务 Mongo 部分成功等既有边界保留。

后续路线为 **P0-06 → P0-03 → P0-04 → P0-05 → P0-07**；本轮仅关闭 P0-02 专项并登记顺序，尚未启动下一项。

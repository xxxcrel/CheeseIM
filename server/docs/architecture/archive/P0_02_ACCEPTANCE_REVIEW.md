# CheeseIM Server P0-02 首次上线独立验收与过度设计审查报告

> 过程记录 · 会话恢复与续扫专项复验。现行设计见[架构评估](../ASSESSMENT.md)。

| 项目 | 内容 |
| --- | --- |
| 验收对象 | [MILLION_DAU_REMEDIATION.md](MILLION_DAU_REMEDIATION.md#p0-02) — P0-02 首条有效序号大于 1 时仍创建会话 |
| 实施基线 | [P0_02_IMPLEMENTATION.md](P0_02_IMPLEMENTATION.md)（第一轮代码改造，未提交工作树） |
| 项目阶段口径 | **首次上线（Greenfield）**：无历史线上部署、无历史生产数据迁移、无历史线上客户端；按同一版本服务、SDK 与初始化 Schema 验收 |
| 审查边界 | 仅独立审查源码、补充 4 个独立探针测试（`src/test`）与输出本报告；未修改任何 `src/main` 生产代码，未动 P0-01 / `infra-queue` |
| **最终结论** | **不通过**（存在 3 项 P0 可靠性阻断、3 项 P1 并发/防护缺陷，以及面向不存在历史版本的兼容冗余，需完成第二轮最小修复与架构收敛后再复验；**不建议进入 P0-03**） |

---

## 1. 首次上线验收口径调整

依据首次上线前提，本轮验收范围调整如下：

| 类别 | 处理 | 说明 |
| --- | --- | --- |
| 新旧版本 Dubbo 混部兼容性 | **取消** | 同版本全量首次部署，不需要 `default` 回退方法兜底旧节点 |
| 历史生产数据迁移与存量修复方案 | **取消** | 无存量线上数据，跳过 `P0_02_IMPLEMENTATION.md §10` 存量扫描与批量补建验收 |
| 旧版本回滚与旧接口向后兼容 | **取消** | 允许对内部 Dubbo / Repository 契约与初始化 Schema 做破坏性收敛 |
| 仅面向历史数据的构造场景 | **取消** | 不要求在无删除标记的旧表上猜测“历史删除”与“从未创建” |
| 当前版本重放、并发、缓存/DB 故障与崩溃 | **保留** | 覆盖 `seq > 1` 首发、绑定/HISTORY/建会话/DELIVERY 中断、并发首发、删后 Redis 失效失败、提交后进程崩溃 |
| 正常缺失视图、删除/清空与群成员变化边界 | **保留** | 覆盖单侧缺失、删除防复活、在途新消息建视图、清空边界、普通群加人/退群重入、超级群读扩散 |

---

## 2. 原始基线故障修复核对

第一轮改动对 `seq == 1` 核心缺陷的有效修复项：

1. **移除 `seq == 1` 建会话耦合**：`IngressEventListener.finalizeSeqAssignment` 与 `ConversationSeqService.SeqBatch` 已移除 `newConversation()`；`seq=2`、`seq=101` 等合法空洞首发场景能够触发 `ensureSingleChatConversations` 与 `GroupFanoutEvent(createConversation=true)`。
2. **调整 Stage 4a 顺序**：`IngressEventListener.handleRuns` 将单聊建会话置于 HISTORY ACK 之后、Stage 4b 热水位推进与 Stage 5 DELIVERY/completeBatch 之前，建会话失败时不会提前暴露热水位或提交位点。
3. **原子条件插入与单次 `INSERT` 日志基础机制**：`JdbcUserConversationRepository`（PG `ON CONFLICT DO NOTHING RETURNING` / MySQL·H2 唯一冲突降级）与 `UserConversationRepositoryImpl`（Mongo `getUpsertedId()` / `BulkWriteResult.getUpserts()`）已具备区分本次真实新插行的基础能力；单会话/多会话 `ensureSingleChatConversations` 支持同批合并为单次 Dubbo RPC，热态命中 `conv:view_ready` 时零 RPC、零 DB 查询。

**但独立代码审查与实测探针暴露出 3 项 P0 可靠性阻断与 3 项 P1 并发/安全缺陷，致使当前实现不能放行。**

---

## 3. 阻断与缺陷清单（按严重程度排序）

### D1 [P0 阻断] — 普通群邀请/加人后建会话 RPC 失败时，无版本 `conv:view_ready="R"` 导致新成员长期缺失会话视图

- **文件路径及行号**：
  - [IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L480-L482)
  - [IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L1120-L1165)
  - [GroupFanoutEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java#L128-L210)
  - [GroupFacade.java](../../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/facade/GroupFacade.java#L206-L213)
  - [ServerAdminController.java](../../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java#L291-L297)
  - [GroupMembershipCommandServiceImpl.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/group/GroupMembershipCommandServiceImpl.java#L426-L468)
- **触发条件**：
  1. 普通群 `g:crew`（`membershipVersion=1`，成员 `u1, u2`）发过消息后，Redis `conv:view_ready:g:crew` 写入无版本常量 `"R"`（默认 TTL 7 天）。
  2. `GroupFacade.inviteMembers` 或 `ServerAdminController.addGroupMembers` 先调用 `groupMembershipCommandService` 提交成员变更（`u3` 入群，`membershipVersion=2`），随后跨进程发起第二次非事务 RPC `conversationService.createGroupChatConversations` 失败、超时或 `postdesk` 进程中断。
  3. 之后 `u2` 发送 `membershipVersion=2` 的新群消息。
- **实际后果**：`IngressEventListener` 命中无版本 `"R"`，构造 `GroupFanoutEvent(membershipVersion=2, createConversation=false)`；`GroupFanoutEventListener` 跳过 `ensureGroupChatConversations`，直接向 `u3` 投递 `DELIVERY`。新成员 `u3` 持续收到群消息，但服务端会话列表长达 7 天缺少 `g:crew`。
- **复现证据**：独立探针 [P002GroupAndDeleteIndependentAuditTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/P002GroupAndDeleteIndependentAuditTest.java#L68-L324) 执行 `probeD1NormalGroupNewMemberMustNotBeStarvedWhenInviteCreateRpcFailsAndViewReadyIsR`：
  - `secondFanout.getMembershipVersion() == 2L` 通过；
  - `u3Delivered == true`（`u3` 收到 `DELIVERY`）通过；
  - 断言 `views.get("u3\0g:crew") != null` **失败**（实际为 `null`）。
- **最小修复方案**：
  1. `NORMAL_GROUP` 的 `conv:view_ready` 令牌携带成员版本（如 `"R:" + membershipVersion`），`IngressEventListener` 与 `GroupFanoutEventListener` 已有 `membershipVersion`，零额外 RPC；版本变化（`1 -> 2`）自动使旧就绪态失效，触发新版本成员页补建；
  2. 同步将普通群建群/加人后的初始会话创建或 `conv:view_ready` 失效收敛至 `postbook` `GroupMembershipCommandServiceImpl` 内部（见 §5.2），消除 `postdesk` 双 RPC 割裂。

### D2 [P0 阻断] — `deleteConversation` 读取全局 `conv:maxSeq` 污染用户 `sync_point.max_seq` 并抑制在途新群消息补建视图

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L360-L377)
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L449-L469)
  - [IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L445-L451)
  - [GroupFanoutEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java#L247-L255)
- **触发条件**：
  1. 普通群 `g:crew` 中 `u2` 实收水位为 `seq=1`（`sync_point.max_seq=1`，`uc:max=1`）。
  2. `u1` 发送 `seq=2`；`IngressEventListener` Stage 4b 先推进全局 `conv:maxSeq(g:crew)=2` 并向 `GROUP_FANOUT` 发布异步任务（尚未被 fanout worker 消费）。
  3. 此时 `u2` 删除 `g:crew`（`u2` 从未见过 `seq=2`）。`resolveDeleteWatermark` 读取全局 `conv:maxSeq=2`，并将其写入 `u2` 的 `im_user_conversation_sync_point.max_seq = 2`。
  4. 随后 `GroupFanoutEventListener` 消费 `seq=2`，先调用 `ensureGroupChatConversations("crew", "g:crew", [u1, u2], 2L)`，再向 `u2` 投递 `DELIVERY(seq=2)`。
- **实际后果**：
  1. `u2` 尚未收到的全局 `conv:maxSeq=2` 被错误写入 `u2` 的个人 `sync_point.max_seq`，直接污染 `ConversationSeqResolver`、`ConversationSyncServiceImpl` 与未读语义；
  2. `ensureGroupChatConversations` 以 `floorSeq = max(maxSeq, minSeq) = 2 >= triggerSeq(2)` 误判在途新消息为“删除前旧重放”，**抑制重建 `u2` 视图**并立即将 `seq=2` 投递给 `u2`，导致用户收到新消息但服务端无会话视图。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L40-L72) 执行 `probeD2DeleteConversationMustNotReadGlobalConvMaxSeqOrSuppressInFlightGroupMessage`，三项断言同时失败：
  - `syncPoints.getMaxSeq("u2", "g:crew")` 期望 `1`，实际 `2`；
  - `ensureGroupChatConversations(..., 2L)` 期望 `true`，实际 `false`；
  - `convRepo.findOne("u2", "g:crew")` 期望非空，实际 `null`。
- **最小修复方案**：在初始化 Schema 为 `im_user_conversation_sync_point` 增加独立列 `deleted_seq BIGINT NOT NULL DEFAULT 0`（方案 S2，见 §4.6）。`deleteConversation` 仅基于该用户自身已观测进度 `max(syncPoint.maxSeq, syncPoint.readSeq, syncPoint.minSeq, hotUserMaxSeq)` 单调写入 `deleted_seq`，**绝不读取全局 `conv:maxSeq`，绝不修改 `sync_point.max_seq`**；消息驱动补建按 `triggerSeq > max(sp.deletedSeq, sp.minSeq)` 判定。

### D3 [P0 阻断] — 删除会话后 Redis 失效失败（或提交后崩溃）导致陈旧 `"R"` 残留最长 7 天，删后新消息无法恢复视图

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L378-L380)
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L472-L480)
  - [RedisConversationStateStore.java](../../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java#L30)
  - [RedisConversationStateStore.java](../../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java#L588-L638)
- **触发条件**：直接命中 [MILLION_DAU_REMEDIATION.md](MILLION_DAU_REMEDIATION.md#p0-02) 第 4 条验收项（“注入进程中断、删除后 Redis 失效失败”）。`deleteConversation` 数据库事务提交成功后，`invalidateViewReadyAfterCommit` 调用 `conversationStateStore.invalidateConversationViewReady` 遇到 Redis 超时/异常，或 `postbook` 进程在事务提交后、Redis 调用前崩溃。
- **实际后果**：
  1. `invalidateViewReadyAfterCommit` 绕过了同服务已有的 [PostCommitCacheInvalidator](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/cache/PostCommitCacheInvalidator.java#L41)，仅 `catch + log.warn` 静默丢弃失效请求，无任何重试补偿；
  2. `conv:view_ready` 复用 `RedisConversationStateStore.DEFAULT_TTL_SECONDS = 604_800L`（7 天），导致陈旧 `"R"` 最长驻留 7 天，期间所有发往该会话的新消息在 `Ingress` 命中 `"R"` 跳过 `postbook`，被删除侧收到新消息却最长 7 天无法在会话列表恢复会话。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L75-L108) 执行 `probeD3DeleteConversationRedisInvalidationFailureMustSchedulePostCommitRetry`：
  - 日志输出 `WARN postbook -- 提交后失效会话视图就绪标记失败: conversationId=s:u1:u2`；
  - 调用 `invalidator.drainAllNow()` 后 `viewReady` 仍为 `"R"`，断言 `assertNotEquals("R", viewReady.get())` **失败**。
- **最小修复方案**：
  1. 复用现有 `PostCommitCacheInvalidator` 承担 `conv:view_ready` 提交后失效与指数退避重试（不新增线程或队列）；
  2. `deleteConversation` 在数据库事务前先尝试写入失效令牌（规避提交后进程崩溃窗口；若 DB 回滚仅多一次幂等只读确认），提交后再经 `PostCommitCacheInvalidator` 二次写入唯一 `D:<uuid>`（击败并发就绪回写）；
  3. 为 `conv:view_ready` 使用独立的较短 TTL（建议 5–15 分钟，而非 7 天），作为极端“Redis 故障 + 进程崩溃同时发生”下的硬收敛上界。

### D4 [P1 阻断] — `JdbcConversationVersionLogRepository.appendBatchEntries` 破坏升序行锁顺序，并发跨会话建会话存在 AB-BA 死锁且外层事务 0 重试

- **文件路径及行号**：
  - [JdbcConversationVersionLogRepository.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcConversationVersionLogRepository.java#L128-L165)
  - [JdbcSqlSupport.java](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcSqlSupport.java#L132-L141)
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L172-L196)
- **触发条件**：跨会话批量建会话调用 `appendBatchEntries`。方法虽对 `sortedOwners` 排序，但在分片内按 `byOwner.get(owner).size() == 1` 拆分为 `singleDeltaOwners` 与 `multiDeltaOwners`，先对 `singleDeltaOwners` 批量执行 `UPDATE ... WHERE owner_user_id IN (...)`，再对 `multiDeltaOwners` 逐个 `UPDATE`。并发批次 1 `{u1: 2条, u9: 1条}` 锁序为 `u9 -> u1`，批次 2 `{u1: 1条, u9: 2条}` 锁序为 `u1 -> u9`。此外 PostgreSQL 的 `UPDATE ... WHERE IN` 在未使用 `ORDER BY ... FOR UPDATE` 预锁时本身不保证按主键升序加锁。
- **实际后果**：并发跨会话建会话触发 `im_conversation_version_cursor` AB-BA 死锁（SQLState `40P01` / `40001`）；由于调用位于 `ConversationSettingsMutationService` 外层 `transactionExecutor.execute(...)` 活跃事务内，`JdbcSqlSupport.executeWithDeadlockRetry` 检查 `TransactionSynchronizationManager.isActualTransactionActive() == true` 后直接放弃重试，整批建会话事务中止。
- **复现证据**：独立探针 [P002VersionLogLockOrderAuditTest.java](../../../infra/storage-postgres/src/test/java/com/cheeseocean/im/storage/postgres/P002VersionLogLockOrderAuditTest.java#L86-L101) 在 H2 PostgreSQL 模式挂载 jOOQ `ExecuteListener` 实测：
  - 传入 `{u1: 2条, u9: 1条}`，实际游标加锁顺序为 `[u9, u1]`，期望 `[u1, u9]`，断言 **失败**。
- **最小修复方案**：分片内先执行 `SELECT owner_user_id, version_id, version FROM im_conversation_version_cursor WHERE owner_user_id IN (chunk) ORDER BY owner_user_id ASC FOR UPDATE` 按严格升序一次性锁齐并读取游标，再按分片顺序执行批更新与批插入（同时省去原先 `UPDATE` 后再次 `SELECT` 的一次 SQL 往返）。

### D5 [P1] — MongoDB `ConversationVersionLogRepositoryImpl.appendBatchEntries` 非原子 `$inc` + 分离 `find` 在同 owner 并发批写时丢日志并产生永久版本空洞

- **文件路径及行号**：
  - [ConversationVersionLogRepositoryImpl.java](../../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/ConversationVersionLogRepositoryImpl.java#L118-L174)
- **触发条件**：两个并发 `ensureSingleChatConversations` / `ensureGroupChatConversations` 批次共享同一 `ownerId`（如 `u1` 同时出现在 `s:u1:u2` 与 `s:u1:u3` 两个并发批次中）。双方均先执行 `incBulk`（游标 `0 -> 1 -> 2`），随后各自执行 `mongoTemplate.find(_id IN validOwners)` 均读到 `version=2`。
- **实际后果**：双方均以 `startVersion = 2 - 1 + 1 = 2` 生成相同 `_id = u1:vid:2`；随后 `$setOnInsert` 静默丢弃第二条会话的 `INSERT` 日志，且 `version = 1` 永久缺失形成版本空洞，导致 `u1` 的会话增量同步被空洞打断并反复回退全量。
- **复现证据**：独立探针 [P002MongoVersionLogAuditTest.java](../../../infra/storage-mongo/src/test/java/com/cheeseocean/im/storage/mongo/business/impl/P002MongoVersionLogAuditTest.java#L41-L183) 执行 `probeD5ConcurrentAppendBatchEntriesForSameOwnerMustNotDropLogOrCreateVersionHole`：
  - `u1` 实际落库版本集合为 `[2]`（期望 `[1, 2]`），版本 `1` 永久丢失，断言 **失败**。
- **最小修复方案**：MongoDB 游标分配必须原子返回本次增量后的新值（对每个 owner 使用 `findAndModify($inc: delta, returnNew=true)` 并在客户端分批并行或有序执行，严禁先 bulk `$inc` 再分离 `find`），再对返回的精确区间 `[endVersion - delta + 1, endVersion]` 批量写入日志。

### D6 [P1] — `triggerSeq <= 0L` 魔法值采用 fail-open 语义，误传 0 静默绕过删除/清空防复活保护

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L216-L217)
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L256)
  - [ConversationSettingsMutationService.java](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L445-L447)
- **触发条件**：`isAllowedByWatermark` 写作 `return triggerSeq <= 0L || triggerSeq > floorSeq;`；`createGroupChatConversations` 直接转发 `ensureGroupChatConversations(..., 0L)`。任何调用方构造 `EnsureSingleConversationRequest` 漏设 `triggerSeq`（Java 默认 `0L`）或误传非正值时，均绕过水位校验。
- **实际后果**：违反根 `AGENTS.md §3 #1`（禁止新增魔法值），且 fail-open 语义会在调用方缺省字段时静默复活用户已删除会话。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L111-L133) 执行 `probeD6ZeroTriggerSeqMustFailClosedInsteadOfResurrectingDeletedConversation`：
  - `EnsureSingleConversationRequest(triggerSeq=0L)` 未抛 `IllegalArgumentException`，且已删除的 `u2` 会话被复活，断言 **失败**。
- **最小修复方案**：删除 `triggerSeq = 0L` 魔法哨兵；消息驱动接口 `ensureSingleChatConversations` / `ensureGroupChatConversations` 严格校验 `triggerSeq > 0L`（非法直接抛 `IllegalArgumentException`），显式成员动作（建群/加人）走独立内部枚举或独立方法入口（不与消息水位混用 `0L`）。

### D7 [P2 非阻断观测] — 热会话毫秒级删除竞态窗口与 `ServerAdminController` 超级群建会话既有问题

1. **热会话 1ms 删除 TOCTOU 窗口**（[IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L405-L498)）：热会话命中 `"R"` 跳过 `postbook` 后、在 Stage 5 交付前毫秒内用户恰好删除会话，则该条在途消息交付时服务端未重建视图；下一条新消息会命中 `D:<uuid>` 并立即重建，且客户端收到实时推送时本地 `syncEngine.ts:1007` 会补建本地会话记录。属于无锁 cache-aside 的固有权衡，无需引入分布式锁，但必须在 `postmaster/ARCH.md` 明示边界。
2. **`ServerAdminController.createGroup` 既有行为**（[ServerAdminController.java](../../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java#L257-L263)）：管理接口创建 `SUPER_GROUP` 时未区分群类型即调用 `createGroupChatConversations`，若第二轮将建群初始视图创建收敛至 `postbook` 内部，可顺带仅对 `NORMAL_GROUP` 执行。

---

## 4. 过度设计与首次上线收敛专项审查

逐项回答 6 个首次上线过度设计审查问题：

| 审查项 | 现状与来源 | 审查结论 | 依据与收敛动作 |
| --- | --- | --- | --- |
| 1. `ConversationService` 新增 `default` 方法是否仍有必要 | [ConversationService.java](../../../common/common-api/src/main/java/com/cheeseocean/im/common/api/conversation/ConversationService.java#L88-L124) 给 `ensureSingleChatConversations` 和 `ensureGroupChatConversations` 写了降级调用旧方法的 `default` 实现 | **删除 `default` 实现，改为抽象方法** | 全仓唯一实现是 `ConversationServiceImpl`；无跨版本混部需求；`default` 体还会导致 Mockito 未打桩测试静默走降级分支掩盖缺失断言 |
| 2. 是否存在仅为兼容旧版本保留的重复接口 | `ConversationService` 并存 4 个创建方法：`createSingleChatConversation`、`ensureSingleChatConversations`、`createGroupChatConversations`、`ensureGroupChatConversations` | **删除 `createSingleChatConversation`；收敛群创建接口** | ① `createSingleChatConversation` 在全仓 `src/main` **0 处调用**，纯属旧接口残留，连同 `ConversationSettingsMutationService:77-94` 独立写循环一并删除；② `createGroupChatConversations` 仅在 `GroupFacade`（2 处）与 `ServerAdminController`（2 处）作为 `groupMembershipCommandService` 后的非事务第二 RPC 调用，首次上线应将其下沉至 `postbook` `GroupMembershipCommandServiceImpl`（`NORMAL_GROUP` 同事务建视图 + 提交后失效 `conv:view_ready`），若管理面仍需保留显式补建，方法名与参数应清晰区分于消息驱动 `ensureGroupChatConversations` |
| 3. `triggerSeq=0` 是否仅为兼容旧调用路径引入 | `ConversationSettingsMutationService:217` 调用 `ensureGroupChatConversations(..., 0L)` 且 `isAllowedByWatermark` 对 `<= 0L` 返回 `true` | **删除** | 纯属为合并旧 `createGroupChatConversations` 引入的 fail-open 魔法值（D6）。拆分显式成员入群与消息驱动触发后彻底消失，消息驱动侧强校验 `triggerSeq > 0L` |
| 4. Repository 是否存在可直接统一的重复方法 | ① `UserConversationRepository` 并存 `void createIfAbsent` + `default boolean insertIfAbsent`、`default void createIfAbsentBatch` + `default List<ConversationKey> insertIfAbsentBatch`；② `ConversationVersionLogRepository` 并存 `default void appendBatch(owners, convId, op)` + `default void appendBatchEntries(List<VersionLogEntry>)` | **直接统一为无冗余抽象契约** | 全仓仅 `Jdbc*` 与 `Mongo` 两套实现，无外部消费者：① `UserConversationRepository` 统一为抽象方法 `boolean createIfAbsent(UserConversation)` 与 `List<ConversationKey> createIfAbsentBatch(List<UserConversation>)`，**删除**接口上非原子的“先 `findOne` 再 `createIfAbsent`” `default` 实现；② `ConversationVersionLogRepository` 统一为 `void appendBatch(List<VersionLogEntry>)`（或保留无歧义重载 `appendBatch(List<String>, String, Operation)` 委托至前者），消除 `appendBatchEntries` 双重命名；③ `findExistingOwnerUserIds` 可**保留**（利用 `idx_im_user_conv_conv_owner` 单会话 500 人覆盖索引，较通用 `findExistingKeys` tuple `IN` 更优） |
| 5. 是否存在仅为历史数据迁移/兼容保留的特殊分支 | ① `ConversationServiceImpl` 保留 5 个重载构造器（其中 3 个将 `syncPointRepository` / `conversationStateStore` 置 `null`，导致 `ConversationSettingsMutationService` 充斥 `if (syncPointRepository != null)` 静默降级）；② `P0_02_IMPLEMENTATION.md §10` 存量修复方案 | **删除冗余构造器与静默降级分支；精简 §10** | `ConversationServiceImpl` 收敛为 1 个 Spring 生产构造器（直接构造器注入非空 `UserConversationSyncPointRepository` 与 `ConversationStateStore`，移除 `ObjectProvider` 与 `null` 静默跳过删除保护的分支）+ 至多 1 个包级测试构造器；删除仅面向存量数据的 §10 SQL 迁移章节 |
| 6. 能否直接修改初始化 Schema 以明确持久化业务状态替代兼容猜测 | 当前未改 Schema，借 `im_user_conversation_sync_point.max_seq` + 全局 `conv:maxSeq` 模拟删除水位，直接引发 D2 | **建议直接演进初始化 Schema（推荐方案 S2）** | `storage-jdbc` 构建已直接从 `distro/postgres/schema-business.sql` 自动运行 `generateJooq`，修改初始化 Schema 成本极低且无需迁移脚本（详解见 §4.6） |

### 4.6 初始化 Schema 演进方案对比（S1 vs S2）

首次上线可直接修改 [distro/postgres/schema-business.sql](../../../../distro/postgres/schema-business.sql)、[distro/mysql/schema-business.sql](../../../../distro/mysql/schema-business.sql) 与 Mongo 文档模型，消除用 `sync_point.max_seq` 充当删除水位的语义混用：

| 维度 | 方案 S1：`im_user_conversation` 软删除（`deleted BOOLEAN` + `deleted_seq BIGINT`） | 方案 S2（**推荐**）：`im_user_conversation_sync_point` 新增 `deleted_seq BIGINT NOT NULL DEFAULT 0`，保持 `im_user_conversation` 物理删除 |
| --- | --- | --- |
| 表结构变化 | `im_user_conversation` 增加 2 列并改造 4 个二级索引为部分索引（PG `WHERE NOT deleted`）或前缀含 `deleted`（MySQL/Mongo） | `im_user_conversation_sync_point` 仅增加 1 列 `deleted_seq BIGINT NOT NULL DEFAULT 0`（PG/MySQL）及 `UserConversationSyncPointDoc.deletedSeq`（Mongo），**0 索引变更** |
| 业务语义清晰度 | 视图表兼承载已删除墓碑行，所有读查询与置顶/免打扰查询必须强制加 `AND deleted = FALSE` | 物理删除维持“存在即有效视图”，`sync_point` 专注持久化 4 个正交用户水位：`read_seq` / `max_seq` / `min_seq` / `deleted_seq` |
| 解决 D2 彻底程度 | 彻底解决；且可单表原子 `ON CONFLICT DO UPDATE ... WHERE deleted=TRUE AND deleted_seq < triggerSeq` | 彻底解决；`deleteConversation` 写 `deleted_seq = GREATEST(deleted_seq, userObservedMax)`，完全不触碰 `max_seq`，不读全局 `conv:maxSeq` |
| 删除后重置个性配置 | 复活时必须显式重置 `pinned / receive_opt / attached_info / unread_count / created_at`，漏字段会复活旧草稿/旧置顶 | 物理删除天然清空个性化配置，新消息补建直接插入干净默认视图 |
| 对既有查询与缓存影响 | 需改造 `UserConversationRepository` 全部 8 个查询方法、`setConversations` 存在校验与 `ConversationViewCache` | **0 个读查询改动**，`UserConversation` 领域对象、`ConversationViewCache`、`postdesk` DTO 及全部 SDK 零变更 |
| 删后 `seq=0` 空会话边界 | 可借 `deleted=TRUE, deleted_seq=0` 区分“空会话被删”，但收到 `seq=1 > 0` 仍应重建，最终行为一致 | `deleted_seq=0` 时收到新消息 `seq >= 1 > 0` 重建，行为一致 |

**推荐选型：方案 S2**。只需最小初始化 DDL 变更即可根治 D2 且不扩大 `im_user_conversation` 全表查询面：

```sql
-- distro/postgres/schema-business.sql & distro/mysql/schema-business.sql
CREATE TABLE IF NOT EXISTS im_user_conversation_sync_point (
    user_id         VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(128) NOT NULL,
    read_seq        BIGINT       NOT NULL DEFAULT 0,
    max_seq         BIGINT       NOT NULL DEFAULT 0,
    min_seq         BIGINT       NOT NULL DEFAULT 0,
    deleted_seq     BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, conversation_id)
);
```

对应 `UserConversationSyncPoint` 领域对象与 Mongo `UserConversationSyncPointDoc` 增加 `private long deletedSeq = 0L;`；`UserConversationSyncPointRepository` 增加单调更新方法 `updateDeletedSeq(String userId, String conversationId, long deletedSeq)`（SQL `GREATEST(deleted_seq, EXCLUDED.deleted_seq)` / Mongo `$max`）。

---

## 5. 全仓调用方与 SDK 影响评估矩阵

对拟执行的破坏性接口与 Schema 收敛，全仓静态扫描结果如下：

| 范围 | 受影响文件 | 影响说明 |
| --- | --- | --- |
| `sdks/go` | **无（0 文件）** | 仅通过 HTTP `/api/im/conversations/*` 与 Protobuf 交互，`DELETE /api/im/conversations/{id}` 契约不变 |
| `sdks/ts` | **无（0 文件）** | 仅通过 `httpClient.ts` 调用 `/api/im/conversations/*`，`syncEngine.ts:996` 契约不变 |
| `apps/CheeseBox` / `CheeseDesk` / `CheeseWeb` / `CheeseOps` / `shared/cheese-ui` | **无（0 文件）** | 全部经 SDK / HTTP 网关交互，零改动 |
| `server/common/common-api` | `ConversationService.java`、`UserConversationSyncPoint.java`、`EnsureSingleConversationRequest.java` | 删除 `createSingleChatConversation` 与 `default` 体；`UserConversationSyncPoint` 增加 `deletedSeq` |
| `server/common/common-core` | `UserConversationRepository.java`、`ConversationVersionLogRepository.java`、`UserConversationSyncPointRepository.java`、`ConversationStateStore.java` | 统一重复 Repository 方法（移除非原子 `default`）；增加 `updateDeletedSeq`；支持带版本号的群就绪标记值 |
| `server/infra/storage-jdbc` & `storage-postgres` & `storage-mysql` | `distro/{postgres,mysql}/schema-business.sql`、`JdbcUserConversationRepository.java`、`JdbcUserConversationSyncPointRepository.java`、`JdbcConversationVersionLogRepository.java`、`AbstractBusinessP3ContractTest.java` | `generateJooq` 自动同步 `deleted_seq`；修复 D4 严格 `ORDER BY owner_user_id ASC FOR UPDATE`；统一方法签名 |
| `server/infra/storage-mongo` | `UserConversationSyncPointDoc.java`、`UserConversationRepositoryImpl.java`、`UserConversationSyncPointRepositoryImpl.java`、`ConversationVersionLogRepositoryImpl.java` 及对应 2 个单测 | 增加 `deletedSeq`；修复 D5 原子游标增量；统一方法签名 |
| `server/infra/infra-state` | `RedisConversationStateStore.java`、`RedisConversationStateStoreTest.java` | 支持 `conv:view_ready` 独立短 TTL 与版本化令牌值（如 `"R:" + membershipVersion`） |
| `server/services/postbook` | `ConversationServiceImpl.java`、`ConversationSettingsMutationService.java`、`GroupMembershipCommandServiceImpl.java` 及 4 个会话单测 | 收敛构造器、修复 D2/D3/D6、移除 `createSingleChatConversation`、群成员变更纳入 `conv:view_ready` 失效（或同事务补建 `NORMAL_GROUP` 视图） |
| `server/services/postdesk` | `GroupFacade.java`、`ServerAdminController.java`、`ServerAdminControllerTest.java` | 若群初始视图下沉至 `postbook`，移除 `postdesk` 双 RPC 编排；否则仅同步调用签名与群类型判断 |
| `server/services/postmaster` | `IngressEventListener.java`、`GroupFanoutEventListener.java`、`IngressEventListenerTest.java`、`IngressP002ConversationCreationTest.java` | 普通群就绪判定改为匹配 `"R:" + membershipVersion`（修复 D1），消除 `createSingleChatConversation` 旧桩 |

---

## 6. 性能与百万 DAU 影响复核

1. **热路径零退化核实**：
   - 单聊热态命中 `conv:view_ready == "R"` 时，每批仅 1 次 Redis 批查（单会话 1 次 GET，多会话跨槽并发批查），**0 次 Dubbo RPC、0 次 DB 查询、0 次 DB 写入**；
   - 普通群热态命中 `conv:view_ready == "R:" + membershipVersion` 后，`Ingress` 每批 1 次 Redis GET，`GroupFanoutEventListener` **0 次 `ConversationService` RPC、0 次就绪键读写**；超级群全程零扩散、零建会话调用。
2. **短 TTL 对热路径的额外开销核算**：
   - 将 `conv:view_ready` TTL 从 7 天收敛至 10 分钟（600s）后，每个持续活跃会话每 10 分钟触发 1 次 `ensure*Conversations` 只读复核（命中 `findExistingKeys` 零写事务快速返回），在 100 万并发活跃会话下平摊约 ~1,667 次/秒只读主键查（且跨会话自动合批），换取极端崩溃下 10 分钟硬收敛，相比 7 天视图丢失风险完全可控。
3. **D4 死锁修复对吞吐的影响**：
   - `JdbcConversationVersionLogRepository.appendBatchEntries` 改为 `SELECT ... WHERE owner_user_id IN (chunk) ORDER BY owner_user_id ASC FOR UPDATE` 后，既消除并发 AB-BA 死锁与事务回滚放大，又直接获得当前 `version_id/version` 省去原 `UPDATE` 后的二次 `SELECT`。

---

## 7. 独立探针执行结果汇总

本轮在零生产代码改动下新增 4 个独立探针测试类，复现全部 6 项可测缺陷（D1–D6）：

```bash
cd server
./gradlew --offline \
  :postbook:test --tests '*P002GreenfieldIndependentAuditTest' \
  :postmaster:test --tests '*P002GroupAndDeleteIndependentAuditTest' \
  :storage-postgres:test --tests '*P002VersionLogLockOrderAuditTest' \
  :storage-mongo:test --tests '*P002MongoVersionLogAuditTest' \
  --continue --rerun-tasks
```

| 探针测试 | 目标缺陷 | 实测结果 | 关键失败证据 |
| --- | --- | --- | --- |
| `P002GroupAndDeleteIndependentAuditTest.probeD1NormalGroupNewMemberMustNotBeStarvedWhenInviteCreateRpcFailsAndViewReadyIsR` | **D1 [P0]** | **失败（复现）** | `membershipVersion=2` 且 `u3` 收到 `DELIVERY`，但 `views.get("u3\0g:crew") == null` |
| `P002GreenfieldIndependentAuditTest.probeD2DeleteConversationMustNotReadGlobalConvMaxSeqOrSuppressInFlightGroupMessage` | **D2 [P0]** | **失败（复现）** | 三重失败：`sync_point.max_seq` 期望 `1` 实际 `2`；`ensureGroupChatConversations(..., 2L)` 返回 `false`；`u2` 视图为 `null` |
| `P002GreenfieldIndependentAuditTest.probeD3DeleteConversationRedisInvalidationFailureMustSchedulePostCommitRetry` | **D3 [P0]** | **失败（复现）** | `invalidateViewReadyAfterCommit` 仅打 WARN 丢弃，调用 `drainAllNow()` 后 `viewReady` 仍为 `"R"` |
| `P002VersionLogLockOrderAuditTest.probeD4AppendBatchEntriesMustAcquireCursorLocksInAscendingOwnerOrder` | **D4 [P1]** | **失败（复现）** | `{u1:2条, u9:1条}` 实际游标加锁顺序 `[u9, u1]`（期望 `[u1, u9]`），与 `{u1:1条, u9:2条}` 构成 AB-BA 死锁 |
| `P002MongoVersionLogAuditTest.probeD5ConcurrentAppendBatchEntriesForSameOwnerMustNotDropLogOrCreateVersionHole` | **D5 [P1]** | **失败（复现）** | `u1` 并发两批交错后落库版本集仅 `[2]`（期望 `[1, 2]`），版本 `1` 永久丢失 |
| `P002GreenfieldIndependentAuditTest.probeD6ZeroTriggerSeqMustFailClosedInsteadOfResurrectingDeletedConversation` | **D6 [P1]** | **失败（复现）** | `triggerSeq=0L` 未抛 `IllegalArgumentException`，已删除会话被静默复活 |

注：`git diff --check` 通过；所有既有 620/621 回归测试基线保持未改动，上述 4 个探针文件保留在 `src/test` 中作为第二轮整改的“先红后绿”验收基线。

---

## 8. 第二轮最小整改建议（按优先级排序）与放行条件

1. **[P0] 落地 Schema 方案 S2（修复 D2）**：在 PostgreSQL/MySQL `im_user_conversation_sync_point` 与 Mongo `UserConversationSyncPointDoc` 新增 `deleted_seq BIGINT NOT NULL DEFAULT 0` 与 `updateDeletedSeq`；`deleteConversation` 仅基于该用户自身已观测水位写 `deleted_seq`，移除对全局 `conv:maxSeq` 的读取与对 `sync_point.max_seq` 的覆写。
2. **[P0] 群视图就绪令牌版本化并收敛加人建会话边界（修复 D1）**：普通群 `conv:view_ready` 改为 `"R:" + membershipVersion`；将 `NORMAL_GROUP` 建群/加人的视图补建与 `conv:view_ready` 失效收敛至 `postbook` `GroupMembershipCommandServiceImpl`（消除 `postdesk` 非事务双 RPC 与 `SUPER_GROUP` 误建）。
3. **[P0] `conv:view_ready` 失效接入 `PostCommitCacheInvalidator` + 缩短 TTL（修复 D3）**：删除前预写失效令牌、提交后经 `PostCommitCacheInvalidator` 有界重试写入 `D:<uuid>`，并将 `conv:view_ready` TTL 独立设为 5–15 分钟。
4. **[P1] 修复批量版本日志并发缺陷（修复 D4、D5）**：JDBC 分片内先 `SELECT ... ORDER BY owner_user_id ASC FOR UPDATE` 严格升序加锁；MongoDB 改为逐 owner 原子 `findAndModify($inc, returnNew=true)` 分配精确版本区间后再批插日志。
5. **[P1] 按首次上线标准收敛冗余接口与魔法值（修复 D6 与过度设计）**：
   - 删除 `ConversationService.createSingleChatConversation` 及两个 `default` 降级体；
   - 删除 `triggerSeq = 0L` 魔法值，消息驱动接口对 `triggerSeq <= 0L` fail-closed；
   - 统一 `UserConversationRepository`（`boolean createIfAbsent` / `List<ConversationKey> createIfAbsentBatch`，移除非原子 `default`）与 `ConversationVersionLogRepository`（统一 `appendBatch(List<VersionLogEntry>)`）；
   - 收敛 `ConversationServiceImpl` 构造器并强制注入非空 `syncPointRepository` / `conversationStateStore`；
   - 清理 `P0_02_IMPLEMENTATION.md §10` 存量修复方案并同步相关 `ARCH.md`。

**放行条件**：上述 5 项完成后，6 项独立探针全部由红转绿，十模块离线回归与 `git diff --check` 全绿，且不引入 P0-01 回归，即可复验放行并进入 P0-03。


---

## 9. 第二轮独立复验（2026-12-20，HEAD `40fd51e5`）

### 9.1 证据范围与回归快照

本轮以实施文档第 12 节和原验收 D1–D7 为核对基准。先保存上一轮全量执行留下的 JUnit XML，再新启动独立、可销毁的 PostgreSQL 17 完成 SQL 反例与真实存储集成测试。17 模块全量测试本轮未重跑，以下为现存 XML 的重新解析结果；不是新一轮全量执行声明。按 `server/*/*/build/test-results/test/TEST-*.xml` 且模块目录名严格过滤，避免纳入其他模块。

| 模块 | Suites | Tests | Pass | Fail | Error | Skip |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `common-api` | 5 | 7 | 7 | 0 | 0 | 0 |
| `common-core` | 27 | 72 | 72 | 0 | 0 | 0 |
| `config` | 1 | 13 | 13 | 0 | 0 | 0 |
| `infra-state` | 11 | 46 | 46 | 0 | 0 | 0 |
| `infra-queue` | 10 | 88 | 88 | 0 | 0 | 0 |
| `storage-jdbc` | 2 | 5 | 5 | 0 | 0 | 0 |
| `storage-postgres` | 8 | 34 | 33 | 0 | 0 | 1 |
| `storage-mysql` | 6 | 31 | 31 | 0 | 0 | 0 |
| `storage-mongo` | 12 | 54 | 54 | 0 | 0 | 0 |
| `postbook` | 19 | 130 | 130 | 0 | 0 | 0 |
| `postmaster` | 18 | 141 | 141 | 0 | 0 | 0 |
| `postdesk` | 16 | 64 | 64 | 0 | 0 | 0 |
| `postoffice` | 26 | 97 | 97 | 0 | 0 | 0 |
| `postman` | 5 | 28 | 28 | 0 | 0 | 0 |
| `postbox` | 10 | 38 | 38 | 0 | 0 | 0 |
| `postdepot` | 4 | 14 | 14 | 0 | 0 | 0 |
| `bootstrap-all` | 1 | 3 | 3 | 0 | 0 | 0 |
| **合计** | **181** | **865** | **864** | **0** | **0** | **1** |

初始唯一跳过项为 `RealPostgresStorageIntegrationTest`；本轮已单独实跑通过，不把两轮产物混成一份全量 XML。定向 Gradle 测试会替换 storage-postgres 的测试结果目录，故上述数字取启动定向任务前快照。

P002 类逐一统计（均为零失败、零错误、零跳过）：

| 模块 / 类 | 通过数 |
| --- | ---: |
| `storage-postgres` / `P002VersionLogLockOrderAuditTest` | 2 |
| `storage-mongo` / `P002MongoVersionLogAuditTest` | 2 |
| `postbook` / `P002GreenfieldIndependentAuditTest` | 3 |
| `postbook` / `P002Round2RemediationTest` | 22 |
| `postmaster` / `IngressP002ConversationCreationTest` | 26 |
| `postmaster` / `P002GroupAndDeleteIndependentAuditTest` | 1 |
| `postmaster` / `P002Round2GroupAndPerfTest` | 9 |

以上 7 类共 65 项。实施文档第 12 节把第二轮 postbook/postmaster 新增项写为 23/10，实际两个命名测试类分别为 22/9；新增项总数可能另计其他类，不能直接据文字推定。

### 9.2 新实测：真实 PostgreSQL 隔离环境

使用 `/opt/homebrew/opt/postgresql@17/bin/` 原生程序，在 `/tmp` 随机临时目录执行 `initdb --no-locale -E UTF8 -U postgres --auth-local=trust --auth-host=scram-sha-256 --pwfile=<临时文件> -D <临时目录>/data`。独立随机空闲端口只绑定 `127.0.0.1`，Unix socket 位于该目录；导入仓库 `distro/postgres/schema-business.sql`。TCP 密码随机生成，仅传给子进程环境。所有 SQL 均经该实例 socket；未连接用户已有服务。结束时仅对本实例 `pg_ctl -m fast -w stop`，随后删除临时目录。

实测版本：`PostgreSQL 17.12 (Homebrew) on aarch64-apple-darwin27.2.0, compiled by Apple clang version 21.0.0 (clang-2100.4.1.1), 64-bit`。实例关闭结果：`True`。

同一实例另建独立数据库 `p002_integration`，通过 `CHEESEIM_REAL_POSTGRES_URL`、`CHEESEIM_REAL_POSTGRES_USERNAME`、`CHEESEIM_REAL_POSTGRES_PASSWORD` 注入后执行：

```bash
cd server
./gradlew --offline --no-configuration-cache :storage-postgres:test \
  --tests '*RealPostgresStorageIntegrationTest'
```

结果：**BUILD SUCCESSFUL，1 test / 1 pass / 0 fail / 0 error / 0 skip**。该测试覆盖真实 PG 的批写重写、空 BYTEA、幂等与冲突回滚、游标 `REQUIRES_NEW` 隔离及 16 线程并发。它不能替代全部 P0-02 业务场景的真实中间件联调。

### 9.3 S01：自愈候选被无权限群占满，合法会话永久饥饿

**判定：新增可靠性缺陷成立，P1，阻断“重连即可自愈”的无条件放行结论。**

`JdbcUserConversationSyncPointRepository.findMissingViewCandidates` 第 404 行起先执行反连接、按是否超过删除/清空水位及 `conversation_id` 排序，再 `LIMIT 200`。`ConversationSettingsMutationService.reconcileMissingViewsForUser` 第 515 行取候选，第 553 行才校验实时访问权限，随后排除非普通群。每次调用没有游标，也不推进被过滤的候选。

真实 PG 建立两组反例：所有候选均无私有视图且 `max_seq=10 > deleted_seq=0`、`max_seq > min_seq=0`，199 或 200 个 `g:` 同步点位于合法 `s:` 单聊之前。`g:` 为当前无访问权限的群候选；单聊使用 `ConversationIdUtil.single("audit", "peer")` 生成的合法 canonical ID `s:audit:peer`。随后以该 ID 在新建隔离 PG 再跑两组各 10 次，结果不变，临时实例已关闭清理。

| 排名前置的不可访问群数 | 连续 10 次 SQL 中合法单聊到达次数 | 每次候选数 |
| --- | ---: | ---: |
| 199 | 10 / 10 | 200 |
| 200 | 0 / 10 | 200 |

**业务层追加实测**：临时复用 `P002Round2RemediationTest.TestEnv`，调用真实 `ConversationServiceImpl.syncConversations` 及真实 `ConversationPermissionServiceImpl`。候选仓储为原有内存模拟仓储，临时在 `.limit(limit)` 前补上与 JDBC 一致的“活跃超过水位优先、conversationId 升序”排序；保持传入 limit，未预设返回前 200 行。为每个 `g:excludedNNNN` 经真实群服务建立仅 `peer` 为成员的普通群，确认 `audit` 无权限；单聊由工具生成并确认 `audit` 有权限。每个场景调用同步 10 次。

- 199 群对照：首次即补建合法单聊，第 10 次仍存在，测试通过。
- 200 群反例：首次未补建，连续第 2–10 次均未补建；以“第 10 次必须已恢复合法单聊”为正确行为断言，测试失败：`expected: not <null>`。

执行 `./gradlew --offline --no-configuration-cache :postbook:test --tests '*P002Round2RemediationTest.s01*'`，实际结果 **2 tests / 1 pass / 1 failure / 0 error / 0 skip**。失败是预期应满足的恢复保证被反例推翻，不是以错误行为为成功断言。运行结束已恢复测试文件，未保留临时方法或排序补丁；当前 postbook XML 是这次定向红测结果，不与第 9.1 节运行前的全量快照混计。

**实测与推断边界**：真实 PG 验证排序截断；业务层则用模拟存储和真实服务、真实权限逻辑直接观察到饥饿，不再仅依赖源码推断。未把内存模拟事务和缓存等同真实 PG/Redis/Dubbo 端到端链路，也未模拟真实“退群事件”历史；当前成员关系已证明候选无权限。无限持续的结论仍由“无游标、被过滤同步点不改变、排序与数据不变”推得，实测覆盖 10 次。

临时业务探针复现方法：在上述测试类加入下面代码，并在 fixture 的 `findMissingViewCandidates` 中于 `.limit(limit)` 前增加后附排序；只运行 `s01*`，取证后恢复改动。

```java
@Test
    void s01Control199MustRecoverLegalCanonicalSingle() { s01Probe(199); }

    @Test
    void s01Counterexample200MustRecoverLegalCanonicalSingle() { s01Probe(200); }

    private void s01Probe(int groupCount) {
        TestEnv env = new TestEnv();
        String id = com.cheeseocean.im.common.core.util.ConversationIdUtil.single("audit", "peer");
        assertEquals("s:audit:peer", id);
        assertTrue(env.permissionService.canAccess("audit", id));
        for (int i = 1; i <= groupCount; i++) {
            String gid = "excluded" + String.format("%04d", i);
            env.createNormalGroup(gid, "peer", List.of("peer"));
            assertFalse(env.permissionService.canAccess("audit", "g:" + gid));
            env.syncPoints.updateMaxSeq("audit", "g:" + gid, 10L);
        }
        env.syncPoints.updateMaxSeq("audit", id, 10L);
        for (int round = 1; round <= 10; round++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
            System.out.println("S01 groups=" + groupCount + " round=" + round
                    + " recovered=" + (env.convRepo.findOne("audit", id) != null));
        }
        assertNotNull(env.convRepo.findOne("audit", id), "合法单聊必须在重复同步后恢复");
    }
```

模拟仓储排序片段（位于 `copySp` 后、`limit(limit)` 前）：

```java
.sorted(Comparator.comparingInt((UserConversationSyncPoint sp) ->
        sp.getMaxSeq() > sp.getDeletedSeq() && sp.getMaxSeq() > sp.getMinSeq() ? 0 : 1)
        .thenComparing(UserConversationSyncPoint::getConversationId))
```

可在空白隔离数据库导入上述 schema 后复跑（`199` 为对照，`200` 为反例；重复 SELECT 10 次）：

```sql
TRUNCATE im_user_conversation_sync_point;
INSERT INTO im_user_conversation_sync_point
  (user_id, conversation_id, max_seq, min_seq, deleted_seq)
SELECT 'audit', 'g:' || lpad(i::text, 4, '0'), 10, 0, 0
FROM generate_series(1, 200) i;
INSERT INTO im_user_conversation_sync_point(user_id, conversation_id, max_seq)
VALUES ('audit', 's:audit:peer', 10);

SELECT sp.conversation_id FROM im_user_conversation_sync_point sp LEFT JOIN im_user_conversation uc ON uc.owner_user_id=sp.user_id AND uc.conversation_id=sp.conversation_id WHERE sp.user_id='audit' AND uc.owner_user_id IS NULL AND ((sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq) OR sp.deleted_seq>0) ORDER BY CASE WHEN sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq THEN 0 ELSE 1 END,sp.conversation_id LIMIT 200;
```

最小修复建议：候选查询增加与排序一致的 keyset 游标，并确保跨同步请求能够续扫；权限/群类型过滤后继续扫描下一页，直到补建额度或独立扫描预算耗尽。预算耗尽必须保留续扫位置，否则固定扫描前若干页仍可饥饿。避免删除退群同步点或改写业务水位来绕过截断；增加 199/200/201 个不可访问群及连续多轮同步的业务回归。未在本轮修改生产代码。

### 9.4 D1–D7 复验判定与放行

| 缺陷 | 本轮判定 | 依据与边界 |
| --- | --- | --- |
| D1 | 原缺陷已修复 | D1 独立探针通过；群成员服务对 NORMAL_GROUP 在本地事务内补建，Ingress 按 membershipVersion 比对就绪令牌；真实群业务联调未执行 |
| D2 | 原缺陷已修复 | D2 探针通过；删除独立更新 deleted_seq，创建在行锁内复核水位；双故障丢进度仍是残余风险 |
| D3 | 失效补偿已修复，自愈保证需收窄 | D3 探针与第二轮状态机测试通过；预写 DEL、提交后失效及补偿存在；S01 说明无后续消息时重连未必自愈 |
| D4 | 原锁序缺陷已修复 | JDBC 明确 owner 升序 FOR UPDATE，2 项锁序探针通过；本轮真实 PG 并发集成测试通过，未做所有跨批死锁故障注入 |
| D5 | 原区间分配竞态已修复 | Mongo 按 owner 原子 findAndModify($inc, returnNew=true)，2 项探针通过；真实 ReplicaSet 事务回滚未验证 |
| D6 | 原缺陷已修复 | D6 探针通过；消息路径 triggerSeq <= 0 明确拒绝，显式入群走独立领域方法 |
| D7.1 | 窗口缩小，未完全闭环 | 持久化水位足够时仍受 S01 候选饥饿影响；水位缓冲崩溃且热状态同时丢失时，单靠 postbook 无法发现历史事实 |
| D7.2 | 原误建路径已消除 | 群类型条件与 postdesk 零 ConversationService 依赖回归通过；超级群不创建普通群全员视图 |

未验证：真实 MySQL 8 InnoDB 隔离/间隙锁/死锁重试、MongoDB ReplicaSet 事务故障、Redis Cluster 跨槽 Lua 与 failover 回滚、完整 TCP/WS 多客户端链路及百万 DAU 压测。现存单测和仿真计数不等价于这些验证。实施文档第 12.10 的“真实 PostgreSQL 待复验”在本节覆盖的集成测试范围内已补齐，其他范围保留。

残余风险包括：异步用户水位尚未持久化且 Redis 同时丢失、极冷删除边界为零、Mongo 非事务模式版本空洞、Redis 切换回滚与 600s TTL 恢复边界。TTL 到期后若永久没有新消息，本身不会主动创建视图，客户端同步还受 S01 限制。热路径 RPC/Redis 计数属于本地仿真，均匀过期推算不能替代集中失效实测。

**唯一放行结论：不放行 P0-03。先修复 S01，补充并通过跨页自愈业务回归，再复验。** D1–D6 原探针转绿与真实 PG 集成通过不能覆盖本次新增的业务红测。验证期间未改生产代码、未 commit/push，原有文档和启动脚本改动保留。

<a id="s01-design"></a>

## 10. S01 最小修复与架构收敛方案评估

### 10.1 决策及保证边界

**唯一首选：B——保留现有候选语义，增加与实际排序完全一致的 keyset、有界续扫和持久化的每用户扫描检查点；A 仅作为实测后可选优化，C 留作另项责任闭环。** 本节是设计评估，未实施修复，S01 仍阻断放行。Greenfield 不需要旧版本兼容层，但删除、清空、权限和重入语义不能因此删除。

- 当前 JDBC 候选为缺失视图且 `active OR deleted_seq>0`；`active=max_seq>deleted_seq AND max_seq>min_seq`；实际顺序是 `(CASE WHEN active THEN 0 ELSE 1 END, conversation_id)`。单独按 ID 翻页会漏掉第二优先级，OFFSET 会受补建删除集合影响。
- 每页最多 200 条，另设扫描条数/时间预算和成功补建额度。被权限、群类型、无热增量过滤的项也推进扫描位置；额度耗尽时只能推进至**最后已处理项**，不能直接跳到已拉取页尾。失败的补建事务不得提交其后检查点。页为空或尾页处理完成后进入下一轮，从头重扫。
- 检查点需持久化于业务存储：`owner、sweepGeneration、priority、conversationId、revision`，不是客户端同步版本，也不是本机 Map 或短 TTL Redis key。单个有界扫描批次锁住该用户检查点行，处理与更新检查点同事务；跨请求释放锁，多实例竞争同一行，重复请求串行续扫。崩溃提交前回滚并重放，提交后其他实例读到位置；使用 CAS 代替行锁时须检查 revision，失败整批重试。热读可在锁前预取，事务内仍复核删除/清空水位；锁序固定“扫描检查点→现有同步点→视图→版本游标/日志”，不得出现反向加锁路径。
- 优先级随水位变化，可能从已扫后的 rank 1 移到已扫前的 rank 0；必须周期性完成一轮并回绕，不能保存一次游标后永不回头。权限暂时失败、退群后重入、游标之前新增的候选也依赖下一轮。排序比较必须复用同一存储的排序规则，游标值保留原字符串，不在 Java 用另一套比较规则计算边界。
- **可保证的范围**：候选集合最终稳定且有限、业务存储可用、用户持续发起同步、每次获得正扫描预算时，合法且可证明水位超过边界的缺失视图最终到达处理阶段；进程重启和切换实例不会反复从前 200 条开始。不能承诺一次同步完成或固定恢复时延。持续无限新增/优先级抖动、永久权限仓储故障、用户不再同步均不具备这一保证。需要无请求也恢复或持续变动下的强公平性时，应采用持久修复责任/调度任务，不能把有限多查几页当成保证。

### 10.2 三方案与业务边界

| 方案 | 可解决部分 | 不能独立解决的部分 / 代价 |
| --- | --- | --- |
| A 数据库预过滤 | JDBC 在 LIMIT 前按当前群成员、正常状态、NORMAL_GROUP 排除退群、解散及超级群，直接解除这些前缀阻塞 | `s:` 规范参与者、`n:` 归属、`g:/ng:` 解析与领域权限规则仍由服务定义；本路径实际不补 `n:`。仅下推群条件仍可能被非法单聊/不支持前缀和大量无热增量的删除项占满。不能用 `max_seq>floor` 消除后者，否则丢掉 Redis 领先候选。额外相关子查询可能更慢，PG/MySQL/Mongo 成本不同 |
| B 完整续扫 | 对所有过滤原因推进，权限不能全下推也不会永久挡住后方稳定候选；保留领域唯一授权逻辑 | 持久检查点及跨引擎事务实现是必要成本；现有 CASE 排序无匹配索引，多页可能反复扫描整用户数据。预算只约束当次应用工作，不自动约束 SQL 底层扫描 |
| C 复用写责任 | 群 create/addMembers 已在 postbook 本地事务内维护普通群视图；Ingress 未就绪单聊调用与 GroupFanout 页处理也可重放 | 已有 `R` 命中跳过创建时，没有针对缺失视图的新持久修复义务；`UserMaxSeqPersistenceWriter` 是进程内 `ShardedAsyncBatchWriter`，只推进 max_seq，不是持久 outbox。重复调用写仓储或重放已完成消息不能凭空恢复责任；把确认前责任接入历史/投递路径会扩大为跨服务改造 |

源码依据：`JdbcUserConversationSyncPointRepository.findMissingViewCandidates`、Mongo 同名实现、`ConversationSettingsMutationService.reconcileMissingViewsForUser`、`ConversationPermissionServiceImpl.filterAccessible`、`IngressEventListener` Stage 3/4a/4b 与 `UserMaxSeqPersistenceWriter.persistBatch`。权限判定不以会话视图为授权凭证，群查询异常 fail-closed；预过滤只能减少候选，不能取代服务权限复核。

| 场景 | 首选方案处理与剩余边界 |
| --- | --- |
| 删除/清空与旧消息 | 不删同步点、不改写 max_seq 作为扫描进度；事务内锁同步点，必须 `triggerSeq>max(deleted_seq,min_seq)`；旧消息不能复活。极冷删除边界为 0 仍是既有边界 |
| 仅 Redis 热水位领先 | `deleted_seq>0` 的缺失项即使 DB max 未超过 floor 也要进入第二优先级并批查个人热 max。`deleted_seq=0` 且 DB max 未超过 min，或根本没有同步点时，当前候选查询不会枚举它，B 本身不修复；等待可靠刷库或另建持久责任。不能用全局预留 seq 推导用户已见消息 |
| 退群/重入 | 当前无权限项跳过并推进，不删除历史同步点；重入通过现有显式成员事务补建 NORMAL_GROUP，不能以 triggerSeq=0 绕过删除边界。并发退群与补建的授权竞态不是 keyset 修复：当前事务只复核水位，需在成员事务边界验证/串行化权限才可宣称无竞态 |
| 无后续消息 | 已存在可证明候选且继续请求同步时可跨请求恢复；TTL 到期本身不会发起补建。若异步刷库前进程死亡且 Redis 同时丢失，用户同步无事实可发现；C 的持久责任闭环才可能覆盖 |
| 超级群 | 服务继续排除 SUPER_GROUP，不补普通群全员私有视图；可用 A 降低扫描成本但不是 S01 完整修复 |

### 10.3 状态机逐项收敛判断

实际 `RedisConversationStateStore` Lua：CLAIM 仅对缺失键写探针；MARK 先检查“当前值等于目标”并续 TTL，再拒绝 DEL，再拒绝群版本回退，最后比较 expected 并 SET。它不是数据库授权或持久修复队列，不能把 Lua 的 CAS 成功解读为视图持续存在。

| 状态 | 本次保留/简化依据 |
| --- | --- |
| `R` | 保留单聊热态，避免逐消息 RPC；只能代表一次创建确认，不是永久真相。短 TTL 与同步自愈仍需保留；无版本群 R 不应作为有效群版本证明 |
| `R:version` | 保留普通群 membershipVersion，防加人后老 R 遮蔽新成员；Lua 防低版本覆盖及全页确认前不写就绪不可删除。与单聊 R 可共用类型化封装，不能合并语义 |
| `P:uuid` | 保留冷探针身份，避免旧请求在删除失效键淘汰后以 null→R 通过 ABA；不是排他租约，CLAIM 可能返回现存令牌，不保证只发生一次 RPC |
| `DEL:uuid` | 保留删除事务前屏障，阻止执行中的旧确认回写。删除 fail-open、30s 过期、事务跨过 TTL 和 Redis 故障仍有窗口；不能称作跨 DB/Redis 原子提交 |
| `D:uuid` | 保留提交后唯一失效代次，阻断持有旧 expected 的确认；简单 DEL 键会退回缺失态并扩大 ABA。补偿需保留，不能以 TTL 或扫描替代删除并发保护 |
| 缺失 | 保留“未知”，先占非空探针再请求确认；Redis 丢失不等于视图不存在，存在性条件插入及版本日志幂等承担最终正确性 |

本次不删任一状态、不改 Lua。可在后续将散落字符串解析封装为单一令牌模型，集中转换与 TTL 上限测试；不增加第二套缓存/锁/修复队列。若要根本移除这些状态，需要持久删除代次与确认责任的另一套设计及故障证明，属于 P2，不是 S01 最小修复。

### 10.4 存储差异、最小实施范围与回归

JDBC 主键 `(user_id,conversation_id)` 能按用户定位，但动态 CASE 不是现有主键排序；keyset 只消除 OFFSET 语义问题，不能宣称其必然索引定位或每页 O(200)。MySQL 共享 JDBC 逻辑需保持 CASE 与字符串 collation 的一致范围谓词，可展开为 `priority>p OR(priority=p AND id>last)`，实际计划、InnoDB 锁与事务重试需单独验证，PG 实测不可外推。

Mongo 当前先读该用户**全部**同步点，构造所有相关 `_id` 的 `$in` 查视图，再 JVM 排序截断，LIMIT 不限制读量、网络量、内存和 BSON `$in` 大小。替代为服务器 `$match userId`/候选 `$expr`→计算 priority→与游标一致的 `$match`→有界页（必要时 `$lookup` 反连接）；也可先按相同排序取**原始同步点页**再按页 `_id` 批查视图并在服务过滤，检查点必须按最后处理的原始项推进，全有视图页也要前进。后者避免全用户 `$in`，但动态优先级仍可能服务端排序，不能称作索引解决。Mongo 多文档视图/版本/检查点原子提交要求 ReplicaSet 事务；非事务模式不能给出同等故障保证。

预估最小实现关注点：`common-core` 同步点 Repository 的页/游标及检查点契约；JDBC 与 Mongo 同步点实现；`ConversationSettingsMutationService` 有界协调；PG/MySQL DDL 检查点表和 jOOQ 生成物；Mongo 检查点文档/索引及两引擎装配；对应 repository TCK、Mongo 和 postbook 定向回归。检查点可在同一 port/adapter 内实现，避免新增远程服务。`ConversationServiceImpl` 入口可保持不变，客户端协议、postdesk、网关、postmaster、Redis Lua 无需因 S01 修改。正式实施若新增文件需登记 INDEX，模块边界变化按仓库规则同步 ASSESSMENT；本次只追加已有报告。

复杂度：应用每批至多处理预算 M 条候选，跨轮覆盖 N 条候选；现有查询可能每页读 N 行并排序，覆盖成本近似多次 N 扫描，不能写成总 O(N)。每次增量同步都做反连接，即使 0 个缺失也有扫描成本；可另行引入共享每用户冷却和单批互斥，但不能因版本未变就跳过（缺失视图未必生成版本日志），不能因短缓存丢失重置唯一持久检查点。

必要定向回归：199/200/201 无权限前缀；超过一次预算的稳定合法尾项；rank 0→1、1→0 与游标前插入的下一轮覆盖；页内补建额度耗尽不漏项；全有视图、仅一项缺失、删除项无热增量、热领先 deleted=0/正值；删除/清空并发与旧消息；退群重入及超级群；检查点事务提交前后崩溃、两个实例竞争、权限仓储失败后恢复；Mongo 全有视图原始页前进与真实 ReplicaSet 回滚。只需围绕这些变更执行 postbook、存储定向测试和必要生成/编译检查，不重跑全仓。P2 为候选排序/索引优化、按写入事实唤醒修复、持久创建责任及真正无请求自愈、Mongo 非事务模式能力收窄、成员权限事务串行化与多机故障/重连风暴压测。

### 10.5 隔离 PostgreSQL 17 实测

实验使用 Homebrew PostgreSQL 17 原生程序，Python `TemporaryDirectory(dir='/tmp')` 内 `initdb --no-locale -E UTF8 -U postgres --auth-local=trust --auth-host=reject`，`pg_ctl -o "-k <临时目录> -h ''" -w start`，只监听该目录 Unix socket；`psql -X -v ON_ERROR_STOP=1 -h <临时目录> -U postgres -d postgres` 导入仓库业务 DDL。finally 仅停止本实例并清理目录；未连接已有服务。每个数据集 TRUNCATE 四张实验表后批量装载、ANALYZE；不新增索引、不禁用规划器路径。下面为最终校准枚举（NORMAL_GROUP=2、SUPER_GROUP=3、NORMAL=0）和 200 前缀数据后的完整一轮数据，探索运行不混入统计。

共 6 个规模（每用户总同步点 N=50/200/500/1000/5000/10000）×7 类×3 查询=126 组，每组重复 3 次。单次查询用 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`；B 持续翻页直到命中目标或读完，时间为一轮各页 Execution Time 之和，再取三轮中位数。每页另执行同 SQL 取实际游标/目标，此额外 SELECT、客户端往返、规划时间均未计入时间；因此不是完整请求延迟。扫描/缓冲/返回为末轮累计的确定性计数。缓冲为根计划 shared hit+read 的页访问次数，不是独立物理页数；扫描为所有 Seq/Index/IndexOnly/BitmapHeap Scan 的 `(Actual Rows+Rows Removed by Filter)*Actual Loops` 之和，含关联表，不能当同步点唯一行数或磁盘 I/O。

数据构造：用户 audit，目标始终为合法 `s:audit:peer`；其余为 `g:000001…`，对应真实 group/member 表。通常 max=10、min=deleted=0。all 全有视图；one 仅目标无视图；denied200 前 min(200,N−1) 群无成员/无视图，其余群有成员且已有视图；deleted 所有群 max=deleted=10、无视图，目标 max=10/deleted=0；left 所有群无成员、无视图；super 所有群为类型3、有成员、无视图；hot 所有项 max=deleted=10、无视图且有成员，**仅标注目标热 max=11、其余热 max=10，不连接 Redis**。50/200 的 denied200 只有49/199群，不足201项，不能复现200阻塞，表中命中是预期对照。

C 为当前 SQL；A 为当前 SQL 在 LIMIT 前加群成员/状态/类型 EXISTS；B 为原候选排序加元组范围谓词，未合并 A。所有测试按候选命中统计，不执行权限服务、补建、检查点事务或真实网络流量。尤其 B 翻到目标的总成本是静态集合的覆盖成本；生产可能因已补建额度先停，须以后续请求续扫，不保证一次覆盖。

时间/命中总览：每格 `C / A / B` 毫秒，✓为 SQL 候选含目标，×为未含目标；all 的目标已有视图，×符合预期。hot 的✓仅说明可进入热水位探测，不等于已补建。

| N | 场景 | C / A / B 时间与命中 | B页数 |
| ---: | --- | --- | ---: |
| 50 | 全有视图 | 0.061× / 0.446× / 0.059× | 1 |
| 50 | 仅缺目标 | 0.058✓ / 0.434✓ / 0.060✓ | 1 |
| 50 | 前200无权限 | 0.068✓ / 0.328✓ / 0.067✓ | 1 |
| 50 | 大量已删除 | 0.075✓ / 0.395✓ / 0.077✓ | 1 |
| 50 | 已退群 | 0.064✓ / 0.319✓ / 0.066✓ | 1 |
| 50 | 超级群 | 0.072✓ / 0.178✓ / 0.067✓ | 1 |
| 50 | 仅热水位领先 | 0.066✓ / 0.385✓ / 0.072✓ | 1 |
| 200 | 全有视图 | 0.103× / 4.131× / 0.106× | 1 |
| 200 | 仅缺目标 | 0.103✓ / 4.262✓ / 0.101✓ | 1 |
| 200 | 前200无权限 | 0.181✓ / 3.892✓ / 0.168✓ | 1 |
| 200 | 大量已删除 | 0.222✓ / 4.303✓ / 0.231✓ | 1 |
| 200 | 已退群 | 0.173✓ / 3.865✓ / 0.175✓ | 1 |
| 200 | 超级群 | 0.169✓ / 1.831✓ / 0.177✓ | 1 |
| 200 | 仅热水位领先 | 0.178✓ / 4.177✓ / 0.168✓ | 1 |
| 500 | 全有视图 | 0.212× / 1.310× / 0.191× | 1 |
| 500 | 仅缺目标 | 0.195✓ / 1.325✓ / 0.191✓ | 1 |
| 500 | 前200无权限 | 0.250× / 10.535✓ / 0.434✓ | 2 |
| 500 | 大量已删除 | 0.392✓ / 1.279✓ / 0.391✓ | 1 |
| 500 | 已退群 | 0.407× / 0.686✓ / 0.829✓ | 3 |
| 500 | 超级群 | 0.406× / 0.476✓ / 0.817✓ | 3 |
| 500 | 仅热水位领先 | 0.405× / 1.357× / 0.828✓ | 3 |
| 1000 | 全有视图 | 0.351× / 2.557× / 0.344× | 1 |
| 1000 | 仅缺目标 | 0.360✓ / 2.703✓ / 0.390✓ | 1 |
| 1000 | 前200无权限 | 0.349× / 2.453✓ / 0.707✓ | 2 |
| 1000 | 大量已删除 | 0.704✓ / 2.632✓ / 0.777✓ | 1 |
| 1000 | 已退群 | 0.718× / 1.333✓ / 2.522✓ | 5 |
| 1000 | 超级群 | 0.709× / 0.852✓ / 2.571✓ | 5 |
| 1000 | 仅热水位领先 | 0.707× / 2.585× / 2.518✓ | 5 |
| 5000 | 全有视图 | 1.612× / 13.669× / 1.651× | 1 |
| 5000 | 仅缺目标 | 1.559✓ / 13.802✓ / 1.580✓ | 1 |
| 5000 | 前200无权限 | 1.581× / 13.610✓ / 3.330✓ | 2 |
| 5000 | 大量已删除 | 3.187✓ / 13.144✓ / 3.245✓ | 1 |
| 5000 | 已退群 | 3.254× / 6.924✓ / 51.716✓ | 25 |
| 5000 | 超级群 | 3.176× / 4.421✓ / 51.696✓ | 25 |
| 5000 | 仅热水位领先 | 3.248× / 13.198× / 50.934✓ | 25 |
| 10000 | 全有视图 | 3.167× / 28.148× / 3.221× | 1 |
| 10000 | 仅缺目标 | 3.169✓ / 28.658✓ / 3.310✓ | 1 |
| 10000 | 前200无权限 | 3.156× / 28.017✓ / 6.624✓ | 2 |
| 10000 | 大量已删除 | 6.230✓ / 26.307✓ / 6.391✓ | 1 |
| 10000 | 已退群 | 6.313× / 13.946✓ / 199.711✓ | 50 |
| 10000 | 超级群 | 6.217× / 8.701✓ / 200.093✓ | 50 |
| 10000 | 仅热水位领先 | 6.307× / 26.230× / 197.187✓ | 50 |

10,000项关键计划明细（B为到达目标的所有页总计，C/A为首页）：

| 场景 | 查询 | 页 | 返回累计 | 扫描累计 | 缓冲累计 | 排序 | 实际索引 |
| --- | --- | ---: | ---: | ---: | ---: | --- | --- |
| 全有视图 | C | 1 | 0 | 20000 | 274 | quicksort | 无，顺序扫描 |
| 全有视图 | A | 1 | 0 | 39998 | 90134 | quicksort | idx_im_group_member_user_group,idx_im_user_conv_conv_owner,im_group_pkey |
| 全有视图 | B | 1 | 0 | 20000 | 274 | quicksort | 无，顺序扫描 |
| 仅缺目标 | C | 1 | 1 | 19999 | 274 | quicksort | 无，顺序扫描 |
| 仅缺目标 | A | 1 | 1 | 39998 | 90133 | quicksort | idx_im_group_member_user_group,idx_im_user_conv_conv_owner,im_group_pkey |
| 仅缺目标 | B | 1 | 1 | 19999 | 274 | quicksort | 无，顺序扫描 |
| 前200无权限 | C | 1 | 200 | 19799 | 271 | quicksort | 无，顺序扫描 |
| 前200无权限 | A | 1 | 1 | 39798 | 89333 | quicksort | idx_im_group_member_user_group,idx_im_user_conv_conv_owner,im_group_pkey |
| 前200无权限 | B | 2 | 201 | 39598 | 542 | quicksort | 无，顺序扫描 |
| 大量已删除 | C | 1 | 200 | 10000 | 140 | top-N heapsort | 无，顺序扫描 |
| 大量已删除 | A | 1 | 200 | 29998 | 60134 | top-N heapsort | idx_im_group_member_user_group,im_group_pkey |
| 大量已删除 | B | 1 | 200 | 10000 | 140 | top-N heapsort | 无，顺序扫描 |
| 已退群 | C | 1 | 200 | 10000 | 140 | top-N heapsort | 无，顺序扫描 |
| 已退群 | A | 1 | 1 | 19999 | 30137 | quicksort | im_group_pkey |
| 已退群 | B | 50 | 10000 | 500000 | 7000 | quicksort,top-N heapsort | 无，顺序扫描 |
| 超级群 | C | 1 | 200 | 10000 | 140 | top-N heapsort | 无，顺序扫描 |
| 超级群 | A | 1 | 1 | 19999 | 30137 | quicksort | idx_im_group_member_user_group,im_group_pkey |
| 超级群 | B | 50 | 10000 | 500000 | 7000 | quicksort,top-N heapsort | 无，顺序扫描 |
| 仅热水位领先 | C | 1 | 200 | 10000 | 140 | top-N heapsort | 无，顺序扫描 |
| 仅热水位领先 | A | 1 | 200 | 29998 | 60134 | top-N heapsort | idx_im_group_member_user_group,im_group_pkey |
| 仅热水位领先 | B | 50 | 10000 | 500000 | 7000 | quicksort,top-N heapsort | 无，顺序扫描 |

既有 CASE 无排序索引，B 后续页依旧可扫描全表；50页合计扫描500,000（含各页重复扫描），不是扫描10,000后只做范围定位。A相关 EXISTS 在单用户全表样本上可能被规划到反连接之前执行，因此正常全有视图也会付关联代价。实验只有一个用户、数据驻内存、无并发/后台负载/网络/写入，也未计完整权限与Redis调用，不据此给百万DAU吞吐、延迟SLO或索引规模目标。

复跑关键 SQL（`:p/:last` 为上一页最后**已处理**的 priority/ID，首页去掉范围谓词；SQL 常量2/0来自枚举）：

```sql
SELECT sp.conversation_id,
       CASE WHEN sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq THEN 0 ELSE 1 END AS priority
FROM im_user_conversation_sync_point sp
LEFT JOIN im_user_conversation uc
  ON uc.owner_user_id=sp.user_id AND uc.conversation_id=sp.conversation_id
WHERE sp.user_id='audit' AND uc.owner_user_id IS NULL
  AND ((sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq) OR sp.deleted_seq>0)
  -- B 后续页添加：
  AND (CASE WHEN sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq THEN 0 ELSE 1 END,
       sp.conversation_id) > (:p, :last)
ORDER BY CASE WHEN sp.max_seq>sp.deleted_seq AND sp.max_seq>sp.min_seq THEN 0 ELSE 1 END,
         sp.conversation_id
LIMIT 200;
-- A 在范围谓词位置替换为以下过滤；原查询 C 两者都不加：
-- AND (sp.conversation_id NOT LIKE 'g:%' OR EXISTS (
--   SELECT 1 FROM im_group g JOIN im_group_member gm
--     ON gm.group_id=g.group_id AND gm.user_id=sp.user_id
--   WHERE g.group_id=substring(sp.conversation_id from 3)
--     AND g.status=0 AND g.group_type=2))
```

上述 A 只针对本实验全部为 `g:/s:` 的合法 ID 数据，是可行预过滤的隔离样本；生产还要处理 ng、非法 ID 及实时领域权限，不可直接复制为完整授权 SQL。复跑装载骨架（N 替换为六种规模，按前述七类修改 max/deleted、成员和视图；每组 ANALYZE 后三次执行 EXPLAIN，B 按最后返回元组循环）：

```sql
TRUNCATE im_user_conversation_sync_point,im_user_conversation,im_group,im_group_member;
INSERT INTO im_user_conversation_sync_point(user_id,conversation_id,max_seq,deleted_seq)
SELECT 'audit','g:'||lpad(i::text,6,'0'),10,0 FROM generate_series(1,N-1) i;
INSERT INTO im_user_conversation_sync_point(user_id,conversation_id,max_seq)
VALUES('audit','s:audit:peer',10);
INSERT INTO im_group(group_id,group_type)
SELECT lpad(i::text,6,'0'),2 FROM generate_series(1,N-1) i;
INSERT INTO im_group_member(group_id,user_id)
SELECT lpad(i::text,6,'0'),'audit' FROM generate_series(1,N-1) i;
-- all/one：从同步点插入视图；one 排除 s:audit:peer。
-- denied200：删除 group_id <= '000200' 的成员，其余群从同步点插入已有视图。
-- deleted：群 deleted_seq=10；hot：所有 deleted_seq=10（仅目标外部标注热11）。
-- left：清空成员；super：group_type=3。
ANALYZE;
EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT ...;
```

复跑隔离生命周期须用 Python `with tempfile.TemporaryDirectory(dir='/tmp') as root`，子进程参数列表调用 initdb/pg_ctl/psql；设置 started 仅在启动成功后，`try: ... finally: if started: pg_ctl -D root+'/data' -m fast -w stop`，随后由 TemporaryDirectory 清理，不能用系统服务管理器停止其他实例。

结论：实测确认 B 能越过前200不可访问项，但当前索引下全轮扫描成本明显；A 能快速排除整批退群/超级群，却对全有视图和仅缺一项引入额外关联代价，也不能解决删除热候选阻塞。首选 B 是针对 S01 的正确性修复，不是已经验证的容量优化；持久检查点、跨实例业务回归与明确剩余事实缺失边界均完成后，才可重新评估放行。本轮未跑全量测试，未更改生产代码、协议或整改计划，未 commit/push。

## 11. S01 第三轮独立复验（2026-12-21，当前未提交工作区）

### 11.1 判定与证据范围

**S01 通过专项复验，可解除第 9 节的候选饥饿阻断。** 在已有可证明同步点、合法尾项保持可访问、客户端继续同步且存储最终成功的条件下，无权限前缀不再永久遮蔽尾项。本结论不等于百万 DAU 生产容量验收，也不覆盖无持久同步点且热状态同时丢失的事实缺口。第 9 节“不放行”的依据已由本节跨页回归更新；后续专项按整改计划继续。

本轮审查实际 diff，未修改生产代码、协议或现有断言；仅在原 `RealPostgresStorageIntegrationTest` 补充真实 JDBC 适配器断言，并追加本节。保留其他未提交改动，未 commit/push。

| 证据层 | 结果与适用边界 |
| --- | --- |
| 业务层真实服务 + 内存仓储/事务仿真 | `P002Round2RemediationTest` 验证 199/200/201/801 无权限前缀及 601 项稳定尾部；每请求最多 400 原始项、最多一次检查点写；450 项分三次各补最多 200；已有视图跨页、游标前新增回绕、hot-only deleted 候选、删清水位、热读取失败、视图事务失败、检查点提交失败重放、跨实例过期 CAS 均通过。不能据此声称真实分布式端到端事务已演练 |
| JDBC 共享 TCK | PostgreSQL/MySQL 的 H2 模式验证 199/200/201/601 原始分页、全有视图页前进、首写并发唯一赢家、回绕后旧快照失效及事务回滚；MySQL 方言可执行性不等于真实 InnoDB 并发或执行计划 |
| 隔离 PostgreSQL 17 + 实际 JDBC 适配器 | 原唯一条件跳过测试实际执行通过；新增 602 条四页原始读取（200/200/200/2）、尾端空页、双线程首写 CAS 恰一成功、generation/revision 回绕为 1/2、回绕前旧写拒绝、检查点回滚、回绕后发现游标前插入。原 16 线程及 REQUIRES_NEW 验证继续通过 |
| Mongo | 原始页查询 limit/range/sort/simple collation、全有视图页返回原始点与单文档 CAS 结构由 mock 验证；模块其他测试通过。未运行真实 ReplicaSet、多文档回滚或查询计划 |

### 11.2 与第 10 节方案的实际差异

1. 实际采用 **原始 `(user_id, conversation_id)` keyset**，删除动态优先级与 LIMIT 前反连接；JDBC 查询在用户等值、会话 ID exclusive 范围内直接排序截页，Mongo 在服务端同样截原始页。已有视图、无权限、超级群、不支持类型及无热增量项均消耗扫描预算并推进。因此 §10 的 CASE rank 升降测试已不适用，保留游标前新增和回绕覆盖。
2. 每请求最多两页；下一页大小取剩余补建额度，额度耗尽后停在已实际处理页尾，不跨过未处理项。页内补建只对新增键追加版本。检查点 revision 永不归零，CAS 同时验证旧 revision、generation、位置，回绕增加 generation 并清空位置；CAS 失败不覆盖更新请求。
3. **先提交每页视图与版本日志事务，再单独 CAS 检查点。** 第二页失败时第一页可已提交，但检查点保留原位置；提交后崩溃或 CAS 故障依靠条件插入重放，不要求视图与检查点同一事务。JDBC 检查点内部有自己的本地事务，外部调用时也能参与已有事务；不能把 TCK 的同事务回滚能力解释为当前业务把两者原子提交。本轮 JDBC/PG/MySQL/common-core ARCH 已统一校正为上述独立提交边界，避免把仓储可参与事务的能力与业务实际提交方式混同。
4. 从起点开始且在预算内确认尾端时不写检查点，不增加仅为回绕的 generation。满预算尚未确认尾端时仍写位置。大用户全部已有视图仍持续扫描，不能声称零成本。
5. 权限在补建前按当前成员事实检查，普通群状态/类型继续复核；事务内重新锁同步点并复核 deleted/min 水位。**权限没有在该事务内串行化复核**，并发退群的既有视图竞态保留，不能把视图当授权凭证。成员仓储异常由权限层 fail-closed，可能作为过滤项推进后在下一轮重试；热读取、群资料读取、视图事务或 CAS 抛错则保留旧检查点。后续数据读取仍须使用实时权限检查。

### 11.3 执行命令与成本

从 `server` 一次执行：

```bash
./gradlew --offline --no-configuration-cache --continue --rerun-tasks :common-core:test :postbook:test :storage-jdbc:test :storage-postgres:test :storage-mysql:test :storage-mongo:test :postmaster:test
```

JUnit XML 汇总：**488 tests，0 failures，0 errors，0 skipped**；模块分别为 common-core 72、postbook 140、storage-jdbc 5、storage-postgres 37、storage-mysql 34、storage-mongo 59、postmaster 141。Gradle `BUILD SUCCESSFUL`，64 项任务实际重跑，耗时 36s。日志 `/tmp/s01-independent-audit.log`，解析结果 `/tmp/s01-independent-summary.json`；`git diff --check` 通过。

真实库由 Python `tempfile.TemporaryDirectory(dir='/tmp')` 创建，使用 `/opt/homebrew/opt/postgresql@17/bin`，随机空闲 loopback 端口、独立 data/socket/log、UTF8/no-locale、local trust/host scram-sha-256、临时密码文件；只将本实例连接通过 `CHEESEIM_REAL_POSTGRES_*` 注入测试，finally 已停止本实例并清理临时目录，未连接已有服务或打印密码。

复用 `/tmp/cheeseim-s01-jdbc-explain.json` 的隔离 PG 原始查询资料：单用户 10,000 点，首部及深部 200 行均为主键 Index Scan，执行时间分别 0.045/0.048ms、命中 5/6 blocks，无排序。该资料只证明该数据集下原始页可索引 seek，不是 JDBC/权限/事务端到端延迟。全部已有视图的 10,000 点用户，按当前预算推算一次完整轮转约需 26 次同步（含末尾空页回绕）、51 次原始页查询、50 次页内存在性批查及至多 26 次检查点 CAS；这是算法计数，未测重连风暴吞吐。每请求有界不消除总体 O(N) 周期成本及检查点热点。

### 11.4 保留风险

- PG 主路径专项通过；MySQL 仍缺真实引擎索引/排序规则、锁等待和故障重试实测。Mongo 要保证 compound index 与 simple collation 一致，真实 ReplicaSet 与非事务模式部分成功边界未补齐。
- 当前补建条件保留旧语义：仅 deleted>0 才查询热领先回退；deleted=0 且 DB max 未越过 min，或根本没有同步点，不能仅因原始页扫描就宣称恢复。异步刷库与 Redis 同时丢失、无持续同步请求、极冷删除边界为零均不在保证内。
- 持久 CAS 防进度覆盖，不是业务排他锁；同用户并发可重复扫描与尝试，视图/日志幂等承担收敛。生产重连风暴、跨引擎容量与成员权限强串行化仍需另项验证。

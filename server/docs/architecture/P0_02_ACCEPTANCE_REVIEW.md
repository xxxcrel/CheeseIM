# CheeseIM Server P0-02 首次上线独立验收与过度设计审查报告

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
  - [IngressEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L480-L482)
  - [IngressEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L1120-L1165)
  - [GroupFanoutEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java#L128-L210)
  - [GroupFacade.java](../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/facade/GroupFacade.java#L206-L213)
  - [ServerAdminController.java](../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java#L291-L297)
  - [GroupMembershipCommandServiceImpl.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/group/GroupMembershipCommandServiceImpl.java#L426-L468)
- **触发条件**：
  1. 普通群 `g:crew`（`membershipVersion=1`，成员 `u1, u2`）发过消息后，Redis `conv:view_ready:g:crew` 写入无版本常量 `"R"`（默认 TTL 7 天）。
  2. `GroupFacade.inviteMembers` 或 `ServerAdminController.addGroupMembers` 先调用 `groupMembershipCommandService` 提交成员变更（`u3` 入群，`membershipVersion=2`），随后跨进程发起第二次非事务 RPC `conversationService.createGroupChatConversations` 失败、超时或 `postdesk` 进程中断。
  3. 之后 `u2` 发送 `membershipVersion=2` 的新群消息。
- **实际后果**：`IngressEventListener` 命中无版本 `"R"`，构造 `GroupFanoutEvent(membershipVersion=2, createConversation=false)`；`GroupFanoutEventListener` 跳过 `ensureGroupChatConversations`，直接向 `u3` 投递 `DELIVERY`。新成员 `u3` 持续收到群消息，但服务端会话列表长达 7 天缺少 `g:crew`。
- **复现证据**：独立探针 [P002GroupAndDeleteIndependentAuditTest.java](../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/P002GroupAndDeleteIndependentAuditTest.java#L68-L324) 执行 `probeD1NormalGroupNewMemberMustNotBeStarvedWhenInviteCreateRpcFailsAndViewReadyIsR`：
  - `secondFanout.getMembershipVersion() == 2L` 通过；
  - `u3Delivered == true`（`u3` 收到 `DELIVERY`）通过；
  - 断言 `views.get("u3\0g:crew") != null` **失败**（实际为 `null`）。
- **最小修复方案**：
  1. `NORMAL_GROUP` 的 `conv:view_ready` 令牌携带成员版本（如 `"R:" + membershipVersion`），`IngressEventListener` 与 `GroupFanoutEventListener` 已有 `membershipVersion`，零额外 RPC；版本变化（`1 -> 2`）自动使旧就绪态失效，触发新版本成员页补建；
  2. 同步将普通群建群/加人后的初始会话创建或 `conv:view_ready` 失效收敛至 `postbook` `GroupMembershipCommandServiceImpl` 内部（见 §5.2），消除 `postdesk` 双 RPC 割裂。

### D2 [P0 阻断] — `deleteConversation` 读取全局 `conv:maxSeq` 污染用户 `sync_point.max_seq` 并抑制在途新群消息补建视图

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L360-L377)
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L449-L469)
  - [IngressEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L445-L451)
  - [GroupFanoutEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java#L247-L255)
- **触发条件**：
  1. 普通群 `g:crew` 中 `u2` 实收水位为 `seq=1`（`sync_point.max_seq=1`，`uc:max=1`）。
  2. `u1` 发送 `seq=2`；`IngressEventListener` Stage 4b 先推进全局 `conv:maxSeq(g:crew)=2` 并向 `GROUP_FANOUT` 发布异步任务（尚未被 fanout worker 消费）。
  3. 此时 `u2` 删除 `g:crew`（`u2` 从未见过 `seq=2`）。`resolveDeleteWatermark` 读取全局 `conv:maxSeq=2`，并将其写入 `u2` 的 `im_user_conversation_sync_point.max_seq = 2`。
  4. 随后 `GroupFanoutEventListener` 消费 `seq=2`，先调用 `ensureGroupChatConversations("crew", "g:crew", [u1, u2], 2L)`，再向 `u2` 投递 `DELIVERY(seq=2)`。
- **实际后果**：
  1. `u2` 尚未收到的全局 `conv:maxSeq=2` 被错误写入 `u2` 的个人 `sync_point.max_seq`，直接污染 `ConversationSeqResolver`、`ConversationSyncServiceImpl` 与未读语义；
  2. `ensureGroupChatConversations` 以 `floorSeq = max(maxSeq, minSeq) = 2 >= triggerSeq(2)` 误判在途新消息为“删除前旧重放”，**抑制重建 `u2` 视图**并立即将 `seq=2` 投递给 `u2`，导致用户收到新消息但服务端无会话视图。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L40-L72) 执行 `probeD2DeleteConversationMustNotReadGlobalConvMaxSeqOrSuppressInFlightGroupMessage`，三项断言同时失败：
  - `syncPoints.getMaxSeq("u2", "g:crew")` 期望 `1`，实际 `2`；
  - `ensureGroupChatConversations(..., 2L)` 期望 `true`，实际 `false`；
  - `convRepo.findOne("u2", "g:crew")` 期望非空，实际 `null`。
- **最小修复方案**：在初始化 Schema 为 `im_user_conversation_sync_point` 增加独立列 `deleted_seq BIGINT NOT NULL DEFAULT 0`（方案 S2，见 §4.6）。`deleteConversation` 仅基于该用户自身已观测进度 `max(syncPoint.maxSeq, syncPoint.readSeq, syncPoint.minSeq, hotUserMaxSeq)` 单调写入 `deleted_seq`，**绝不读取全局 `conv:maxSeq`，绝不修改 `sync_point.max_seq`**；消息驱动补建按 `triggerSeq > max(sp.deletedSeq, sp.minSeq)` 判定。

### D3 [P0 阻断] — 删除会话后 Redis 失效失败（或提交后崩溃）导致陈旧 `"R"` 残留最长 7 天，删后新消息无法恢复视图

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L378-L380)
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L472-L480)
  - [RedisConversationStateStore.java](../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java#L30)
  - [RedisConversationStateStore.java](../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java#L588-L638)
- **触发条件**：直接命中 [MILLION_DAU_REMEDIATION.md](MILLION_DAU_REMEDIATION.md#p0-02) 第 4 条验收项（“注入进程中断、删除后 Redis 失效失败”）。`deleteConversation` 数据库事务提交成功后，`invalidateViewReadyAfterCommit` 调用 `conversationStateStore.invalidateConversationViewReady` 遇到 Redis 超时/异常，或 `postbook` 进程在事务提交后、Redis 调用前崩溃。
- **实际后果**：
  1. `invalidateViewReadyAfterCommit` 绕过了同服务已有的 [PostCommitCacheInvalidator](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/cache/PostCommitCacheInvalidator.java#L41)，仅 `catch + log.warn` 静默丢弃失效请求，无任何重试补偿；
  2. `conv:view_ready` 复用 `RedisConversationStateStore.DEFAULT_TTL_SECONDS = 604_800L`（7 天），导致陈旧 `"R"` 最长驻留 7 天，期间所有发往该会话的新消息在 `Ingress` 命中 `"R"` 跳过 `postbook`，被删除侧收到新消息却最长 7 天无法在会话列表恢复会话。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L75-L108) 执行 `probeD3DeleteConversationRedisInvalidationFailureMustSchedulePostCommitRetry`：
  - 日志输出 `WARN postbook -- 提交后失效会话视图就绪标记失败: conversationId=s:u1:u2`；
  - 调用 `invalidator.drainAllNow()` 后 `viewReady` 仍为 `"R"`，断言 `assertNotEquals("R", viewReady.get())` **失败**。
- **最小修复方案**：
  1. 复用现有 `PostCommitCacheInvalidator` 承担 `conv:view_ready` 提交后失效与指数退避重试（不新增线程或队列）；
  2. `deleteConversation` 在数据库事务前先尝试写入失效令牌（规避提交后进程崩溃窗口；若 DB 回滚仅多一次幂等只读确认），提交后再经 `PostCommitCacheInvalidator` 二次写入唯一 `D:<uuid>`（击败并发就绪回写）；
  3. 为 `conv:view_ready` 使用独立的较短 TTL（建议 5–15 分钟，而非 7 天），作为极端“Redis 故障 + 进程崩溃同时发生”下的硬收敛上界。

### D4 [P1 阻断] — `JdbcConversationVersionLogRepository.appendBatchEntries` 破坏升序行锁顺序，并发跨会话建会话存在 AB-BA 死锁且外层事务 0 重试

- **文件路径及行号**：
  - [JdbcConversationVersionLogRepository.java](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcConversationVersionLogRepository.java#L128-L165)
  - [JdbcSqlSupport.java](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcSqlSupport.java#L132-L141)
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L172-L196)
- **触发条件**：跨会话批量建会话调用 `appendBatchEntries`。方法虽对 `sortedOwners` 排序，但在分片内按 `byOwner.get(owner).size() == 1` 拆分为 `singleDeltaOwners` 与 `multiDeltaOwners`，先对 `singleDeltaOwners` 批量执行 `UPDATE ... WHERE owner_user_id IN (...)`，再对 `multiDeltaOwners` 逐个 `UPDATE`。并发批次 1 `{u1: 2条, u9: 1条}` 锁序为 `u9 -> u1`，批次 2 `{u1: 1条, u9: 2条}` 锁序为 `u1 -> u9`。此外 PostgreSQL 的 `UPDATE ... WHERE IN` 在未使用 `ORDER BY ... FOR UPDATE` 预锁时本身不保证按主键升序加锁。
- **实际后果**：并发跨会话建会话触发 `im_conversation_version_cursor` AB-BA 死锁（SQLState `40P01` / `40001`）；由于调用位于 `ConversationSettingsMutationService` 外层 `transactionExecutor.execute(...)` 活跃事务内，`JdbcSqlSupport.executeWithDeadlockRetry` 检查 `TransactionSynchronizationManager.isActualTransactionActive() == true` 后直接放弃重试，整批建会话事务中止。
- **复现证据**：独立探针 [P002VersionLogLockOrderAuditTest.java](../../infra/storage-postgres/src/test/java/com/cheeseocean/im/storage/postgres/P002VersionLogLockOrderAuditTest.java#L86-L101) 在 H2 PostgreSQL 模式挂载 jOOQ `ExecuteListener` 实测：
  - 传入 `{u1: 2条, u9: 1条}`，实际游标加锁顺序为 `[u9, u1]`，期望 `[u1, u9]`，断言 **失败**。
- **最小修复方案**：分片内先执行 `SELECT owner_user_id, version_id, version FROM im_conversation_version_cursor WHERE owner_user_id IN (chunk) ORDER BY owner_user_id ASC FOR UPDATE` 按严格升序一次性锁齐并读取游标，再按分片顺序执行批更新与批插入（同时省去原先 `UPDATE` 后再次 `SELECT` 的一次 SQL 往返）。

### D5 [P1] — MongoDB `ConversationVersionLogRepositoryImpl.appendBatchEntries` 非原子 `$inc` + 分离 `find` 在同 owner 并发批写时丢日志并产生永久版本空洞

- **文件路径及行号**：
  - [ConversationVersionLogRepositoryImpl.java](../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/ConversationVersionLogRepositoryImpl.java#L118-L174)
- **触发条件**：两个并发 `ensureSingleChatConversations` / `ensureGroupChatConversations` 批次共享同一 `ownerId`（如 `u1` 同时出现在 `s:u1:u2` 与 `s:u1:u3` 两个并发批次中）。双方均先执行 `incBulk`（游标 `0 -> 1 -> 2`），随后各自执行 `mongoTemplate.find(_id IN validOwners)` 均读到 `version=2`。
- **实际后果**：双方均以 `startVersion = 2 - 1 + 1 = 2` 生成相同 `_id = u1:vid:2`；随后 `$setOnInsert` 静默丢弃第二条会话的 `INSERT` 日志，且 `version = 1` 永久缺失形成版本空洞，导致 `u1` 的会话增量同步被空洞打断并反复回退全量。
- **复现证据**：独立探针 [P002MongoVersionLogAuditTest.java](../../infra/storage-mongo/src/test/java/com/cheeseocean/im/storage/mongo/business/impl/P002MongoVersionLogAuditTest.java#L41-L183) 执行 `probeD5ConcurrentAppendBatchEntriesForSameOwnerMustNotDropLogOrCreateVersionHole`：
  - `u1` 实际落库版本集合为 `[2]`（期望 `[1, 2]`），版本 `1` 永久丢失，断言 **失败**。
- **最小修复方案**：MongoDB 游标分配必须原子返回本次增量后的新值（对每个 owner 使用 `findAndModify($inc: delta, returnNew=true)` 并在客户端分批并行或有序执行，严禁先 bulk `$inc` 再分离 `find`），再对返回的精确区间 `[endVersion - delta + 1, endVersion]` 批量写入日志。

### D6 [P1] — `triggerSeq <= 0L` 魔法值采用 fail-open 语义，误传 0 静默绕过删除/清空防复活保护

- **文件路径及行号**：
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L216-L217)
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L256)
  - [ConversationSettingsMutationService.java](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L445-L447)
- **触发条件**：`isAllowedByWatermark` 写作 `return triggerSeq <= 0L || triggerSeq > floorSeq;`；`createGroupChatConversations` 直接转发 `ensureGroupChatConversations(..., 0L)`。任何调用方构造 `EnsureSingleConversationRequest` 漏设 `triggerSeq`（Java 默认 `0L`）或误传非正值时，均绕过水位校验。
- **实际后果**：违反根 `AGENTS.md §3 #1`（禁止新增魔法值），且 fail-open 语义会在调用方缺省字段时静默复活用户已删除会话。
- **复现证据**：独立探针 [P002GreenfieldIndependentAuditTest.java](../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P002GreenfieldIndependentAuditTest.java#L111-L133) 执行 `probeD6ZeroTriggerSeqMustFailClosedInsteadOfResurrectingDeletedConversation`：
  - `EnsureSingleConversationRequest(triggerSeq=0L)` 未抛 `IllegalArgumentException`，且已删除的 `u2` 会话被复活，断言 **失败**。
- **最小修复方案**：删除 `triggerSeq = 0L` 魔法哨兵；消息驱动接口 `ensureSingleChatConversations` / `ensureGroupChatConversations` 严格校验 `triggerSeq > 0L`（非法直接抛 `IllegalArgumentException`），显式成员动作（建群/加人）走独立内部枚举或独立方法入口（不与消息水位混用 `0L`）。

### D7 [P2 非阻断观测] — 热会话毫秒级删除竞态窗口与 `ServerAdminController` 超级群建会话既有问题

1. **热会话 1ms 删除 TOCTOU 窗口**（[IngressEventListener.java](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L405-L498)）：热会话命中 `"R"` 跳过 `postbook` 后、在 Stage 5 交付前毫秒内用户恰好删除会话，则该条在途消息交付时服务端未重建视图；下一条新消息会命中 `D:<uuid>` 并立即重建，且客户端收到实时推送时本地 `syncEngine.ts:1007` 会补建本地会话记录。属于无锁 cache-aside 的固有权衡，无需引入分布式锁，但必须在 `postmaster/ARCH.md` 明示边界。
2. **`ServerAdminController.createGroup` 既有行为**（[ServerAdminController.java](../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java#L257-L263)）：管理接口创建 `SUPER_GROUP` 时未区分群类型即调用 `createGroupChatConversations`，若第二轮将建群初始视图创建收敛至 `postbook` 内部，可顺带仅对 `NORMAL_GROUP` 执行。

---

## 4. 过度设计与首次上线收敛专项审查

逐项回答 6 个首次上线过度设计审查问题：

| 审查项 | 现状与来源 | 审查结论 | 依据与收敛动作 |
| --- | --- | --- | --- |
| 1. `ConversationService` 新增 `default` 方法是否仍有必要 | [ConversationService.java](../../common/common-api/src/main/java/com/cheeseocean/im/common/api/conversation/ConversationService.java#L88-L124) 给 `ensureSingleChatConversations` 和 `ensureGroupChatConversations` 写了降级调用旧方法的 `default` 实现 | **删除 `default` 实现，改为抽象方法** | 全仓唯一实现是 `ConversationServiceImpl`；无跨版本混部需求；`default` 体还会导致 Mockito 未打桩测试静默走降级分支掩盖缺失断言 |
| 2. 是否存在仅为兼容旧版本保留的重复接口 | `ConversationService` 并存 4 个创建方法：`createSingleChatConversation`、`ensureSingleChatConversations`、`createGroupChatConversations`、`ensureGroupChatConversations` | **删除 `createSingleChatConversation`；收敛群创建接口** | ① `createSingleChatConversation` 在全仓 `src/main` **0 处调用**，纯属旧接口残留，连同 `ConversationSettingsMutationService:77-94` 独立写循环一并删除；② `createGroupChatConversations` 仅在 `GroupFacade`（2 处）与 `ServerAdminController`（2 处）作为 `groupMembershipCommandService` 后的非事务第二 RPC 调用，首次上线应将其下沉至 `postbook` `GroupMembershipCommandServiceImpl`（`NORMAL_GROUP` 同事务建视图 + 提交后失效 `conv:view_ready`），若管理面仍需保留显式补建，方法名与参数应清晰区分于消息驱动 `ensureGroupChatConversations` |
| 3. `triggerSeq=0` 是否仅为兼容旧调用路径引入 | `ConversationSettingsMutationService:217` 调用 `ensureGroupChatConversations(..., 0L)` 且 `isAllowedByWatermark` 对 `<= 0L` 返回 `true` | **删除** | 纯属为合并旧 `createGroupChatConversations` 引入的 fail-open 魔法值（D6）。拆分显式成员入群与消息驱动触发后彻底消失，消息驱动侧强校验 `triggerSeq > 0L` |
| 4. Repository 是否存在可直接统一的重复方法 | ① `UserConversationRepository` 并存 `void createIfAbsent` + `default boolean insertIfAbsent`、`default void createIfAbsentBatch` + `default List<ConversationKey> insertIfAbsentBatch`；② `ConversationVersionLogRepository` 并存 `default void appendBatch(owners, convId, op)` + `default void appendBatchEntries(List<VersionLogEntry>)` | **直接统一为无冗余抽象契约** | 全仓仅 `Jdbc*` 与 `Mongo` 两套实现，无外部消费者：① `UserConversationRepository` 统一为抽象方法 `boolean createIfAbsent(UserConversation)` 与 `List<ConversationKey> createIfAbsentBatch(List<UserConversation>)`，**删除**接口上非原子的“先 `findOne` 再 `createIfAbsent`” `default` 实现；② `ConversationVersionLogRepository` 统一为 `void appendBatch(List<VersionLogEntry>)`（或保留无歧义重载 `appendBatch(List<String>, String, Operation)` 委托至前者），消除 `appendBatchEntries` 双重命名；③ `findExistingOwnerUserIds` 可**保留**（利用 `idx_im_user_conv_conv_owner` 单会话 500 人覆盖索引，较通用 `findExistingKeys` tuple `IN` 更优） |
| 5. 是否存在仅为历史数据迁移/兼容保留的特殊分支 | ① `ConversationServiceImpl` 保留 5 个重载构造器（其中 3 个将 `syncPointRepository` / `conversationStateStore` 置 `null`，导致 `ConversationSettingsMutationService` 充斥 `if (syncPointRepository != null)` 静默降级）；② `P0_02_IMPLEMENTATION.md §10` 存量修复方案 | **删除冗余构造器与静默降级分支；精简 §10** | `ConversationServiceImpl` 收敛为 1 个 Spring 生产构造器（直接构造器注入非空 `UserConversationSyncPointRepository` 与 `ConversationStateStore`，移除 `ObjectProvider` 与 `null` 静默跳过删除保护的分支）+ 至多 1 个包级测试构造器；删除仅面向存量数据的 §10 SQL 迁移章节 |
| 6. 能否直接修改初始化 Schema 以明确持久化业务状态替代兼容猜测 | 当前未改 Schema，借 `im_user_conversation_sync_point.max_seq` + 全局 `conv:maxSeq` 模拟删除水位，直接引发 D2 | **建议直接演进初始化 Schema（推荐方案 S2）** | `storage-jdbc` 构建已直接从 `distro/postgres/schema-business.sql` 自动运行 `generateJooq`，修改初始化 Schema 成本极低且无需迁移脚本（详解见 §4.6） |

### 4.6 初始化 Schema 演进方案对比（S1 vs S2）

首次上线可直接修改 [distro/postgres/schema-business.sql](../../../distro/postgres/schema-business.sql)、[distro/mysql/schema-business.sql](../../../distro/mysql/schema-business.sql) 与 Mongo 文档模型，消除用 `sync_point.max_seq` 充当删除水位的语义混用：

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

# storage-mongo/ARCH.md — MongoDB 存储扩展适配器

> 状态：权威。存储扩展模型见 [STORAGE.md](../../docs/architecture/STORAGE.md)。

## 1. 职责

`storage-mongo` 是 CheeseIM 的 MongoDB 可插拔存储扩展适配器，按域分离自动装配，只拥有：

- **业务域（`com.cheeseocean.im.storage.mongo.business`）**：
  - `BusinessMongoAutoConfiguration`：`@ConditionalOnStorageEngine(domain = BUSINESS, engine = MONGO)`，受 `cheeseim.storage.enabled-domains` 门控；扫描 `business.impl` 注册业务仓储实现、提供统一 `PersistenceTransactionExecutor`（`cluster` 默认开启事务，`all-in-one`/`standalone` 默认关闭，不向容器无条件暴露 `MongoTransactionManager`）与 `mongoBusinessStorageHealthProbe`；
  - `document/{conversation,group,queue,user}/*Doc`：Mongo 集合文档模型与索引声明；
  - `impl/*`：用户、安全状态、好友、黑名单、群、群成员 epoch（按指定用户和群列表批量读取全部成员生命周期区间）、会话（`createIfAbsent`/`createIfAbsentBatch` 基于 `UpdateResult.getUpsertedId()` 与 `BulkWriteResult.getUpserts()` 精确返回新插主键）、同步点（含 `deletedSeq` 单调 `$max`、`findByKeys`、`lockByKeys` 升序 `findAndModify` 与有界原始 `findViewRepairPage`）、送达水位、版本日志（`appendBatch(List<VersionLogEntry>)` 按 `ownerUserId` 升序逐 owner 原子 `findAndModify($inc, returnNew=true)` 申请互不重叠版本区间，再单次 `ORDERED` bulk insert 写日志；严格原子性依赖集群副本集多文档事务，`all-in-one` 单节点模式无事务回滚能力，日志插入失败抛错并由客户端增量同步 5s 宽限期回退全量收敛）、控制事件 outbox（含 `claimBatch`/`markDeliveredBatch`）、大群 fanout job、DLT 审计与只读/下界序列仓储实现；全部分片集合写路径均携带完整 shard key；
  - `transaction/MongoPersistenceTransactionExecutor`：Mongo 多文档事务执行器。
- **历史域（`com.cheeseocean.im.storage.mongo.history`）**：
  - `HistoryMongoAutoConfiguration`：`@ConditionalOnStorageEngine(domain = HISTORY, engine = MONGO)`，装配 `MongoTransactionManager`（`ReadConcern.SNAPSHOT`、`WriteConcern.MAJORITY`）与 `MongoMessageHistoryRepository`；Mongo 历史域启用时必须开启副本集多文档事务并提供 `MongoDatabaseFactory`，否则启动装配失败；all-in-one/standalone 需显式启用事务并使用副本集，cluster 默认启用；同进程已存在 `mongoBusinessStorageHealthProbe` 时不再重复注册同连接健康探针；
  - `document/{MessageBlockDoc,AttachmentMetadataDoc,MessageIdMappingDoc,MessageMutationDoc}`：分块消息历史、附件元数据、ID 映射（含 `payloadFingerprint` 与去重身份，已移除盲目 90 天 TTL 自动淘汰）与撤回变更文档；
  - `MongoMessageHistoryRepository`：`commitBatch` 在副本集多文档事务内变更 `conversation_sequence` 取得写冲突保护，重查身份映射；缺映射的 replay-only 输入按原始下标抛身份冲突，不参与分号；新群消息缺少正成员版本时以系统异常回滚并可重试；已存在映射沿首次快照恢复原成员版本及撤回/过期状态；新消息经 `ConversationSeqAllocator` 分号，并原子写入历史块（`blockNo = seq / blockSize`）、映射与附件（遇 WriteConflict 错误码 112 整笔重试）；同时提供历史范围扫描、`findCommittedMaxSeq(Batch)`、`findMaxPersistedSeq(Batch)` 与冷未读重算。

## 2. 边界与依赖方向

```text
postbook / postdepot / postmaster / postman / postbox / ops-cli
    │
    ├──> common-core: Business/History Repository + PersistenceTransactionExecutor + @ConditionalOnStorageEngine
    ├──> storage-postgres ──> storage-jdbc（PostgreSQL 主实现）
    ├──> storage-mysql    ──> storage-jdbc（MySQL 扩展）
    └──> storage-mongo                    （MongoDB 扩展，按 enabled-domains 激活）
```

- 仅依赖 `common-api` 与 `common-core`，不得依赖 `storage-jdbc` / `storage-postgres` / `storage-mysql` 或任何业务服务模块；
- 全部源码归属 `com.cheeseocean.im.storage.mongo.*`（由 `verifyPackageOwnershipBoundary` 强制校验）；
- 业务服务模块与 `common-core` 禁止 import 本模块任何类或 Spring Data Mongo / BSON 类型。

## 3. 验证命令

```bash
cd server && ./gradlew :storage-mongo:test :verifyBusinessStorageArchitectureBoundary :verifyHistoryArchitectureBoundary :verifyModuleDependencyGraphBoundary :verifyPackageOwnershipBoundary
```

## 4. 缺失会话视图的持久续扫

- `findViewRepairPage` 按 `userId` 等值、`conversationId` exclusive 范围、升序和存储端 limit 查询原始同步点，使用 simple collation，与既有 `idx_user_conv(userId, conversationId)` 的默认二进制排序一致；每页最多 1000 条，无 OFFSET、动态优先级或全用户 `$in`。部署时须保证既有索引为 simple collation。候选水位、页内视图批查、实时权限与普通群类型由 postbook 在有界原始页上、补建事务前检查；事务内锁同步点后仅复核删除/清空水位，不重新校验权限或群类型。已有视图及被过滤项仍推进游标，删除项不以 DB max 高于 floor 作为读取条件。
- `user_conversation_view_repair` 集合每用户一个文档，`_id=userId`，仅保存 `userId/generation/afterConversationId/revision`，复用 `_id` 唯一索引，无额外扫描索引。缺失读取返回零代次；初始化唯一键竞争或旧 revision 更新失败返回 false。每次 CAS 同时校验 revision、generation 与旧游标，成功 revision 加一，回绕 generation 加一且游标清空，不删除或重置版本。相同游标且不回绕时不写。
- 业务成功处理原始批后才 CAS；处理失败不推进，崩溃可重复处理，依赖原有条件插入、删除边界复核和版本日志幂等。CAS 跨实例拒绝失效写，但不提供业务排他执行。
- 副本集开启事务时，视图与版本日志在同一业务事务内原子提交；仓储操作可参与调用者的 Mongo 会话事务；当前同步自愈在所有页处理成功后独立执行检查点 CAS，不与视图共享提交。处理提交后、CAS 前崩溃会重放，CAS 本身不依赖多文档事务。非事务模式保留单文档 CAS 与幂等重放，但不能承诺视图/版本/检查点跨文档原子回滚，也不能消除既有版本日志部分成功边界。本轮仅 mock MongoTemplate 验证适配器查询与更新结构，未验证真实 ReplicaSet 回滚、查询计划或并发故障。

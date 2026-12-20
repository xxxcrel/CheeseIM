# storage-mongo/ARCH.md — MongoDB 存储扩展适配器

> 状态：权威。存储扩展模型见 [STORAGE.md](../../docs/architecture/STORAGE.md)。

## 1. 职责

`storage-mongo` 是 CheeseIM 的 MongoDB 可插拔存储扩展适配器，按域分离自动装配，只拥有：

- **业务域（`com.cheeseocean.im.storage.mongo.business`）**：
  - `BusinessMongoAutoConfiguration`：`@ConditionalOnStorageEngine(domain = BUSINESS, engine = MONGO)`，受 `cheeseim.storage.enabled-domains` 门控；扫描 `business.impl` 注册全部 18 个业务仓储实现、提供统一 `PersistenceTransactionExecutor`（`cluster` 默认开启事务，`all-in-one`/`standalone` 默认关闭，不向容器无条件暴露 `MongoTransactionManager`）与 `mongoBusinessStorageHealthProbe`；
  - `document/{conversation,group,queue,user}/*Doc`：Mongo 集合文档模型与索引声明；
  - `impl/*`：用户、安全状态、好友、黑名单、群、群成员 epoch、会话（`createIfAbsent`/`createIfAbsentBatch` 基于 `UpdateResult.getUpsertedId()` 与 `BulkWriteResult.getUpserts()` 精确返回新插主键）、同步点（含 `deletedSeq` 单调 `$max`、`findByKeys`、`lockByKeys` 升序 `findAndModify` 与 `findMissingViewCandidates`）、送达水位、版本日志（`appendBatch(List<VersionLogEntry>)` 按 `ownerUserId` 升序逐 owner 原子 `findAndModify($inc, returnNew=true)` 申请互不重叠版本区间，再单次 `ORDERED` bulk insert 写日志；严格原子性依赖集群副本集多文档事务，`all-in-one` 单节点模式无事务回滚能力，日志插入失败抛错并由客户端增量同步 5s 宽限期回退全量收敛）、控制事件 outbox（含 `claimBatch`/`markDeliveredBatch`）、大群 fanout job、DLT 审计仓储实现；全部分片集合写路径均携带完整 shard key；
  - `transaction/MongoPersistenceTransactionExecutor`：Mongo 多文档事务执行器。
- **历史域（`com.cheeseocean.im.storage.mongo.history`）**：
  - `HistoryMongoAutoConfiguration`：`@ConditionalOnStorageEngine(domain = HISTORY, engine = MONGO)`，注册 `MongoMessageHistoryRepository`；同进程已存在 `mongoBusinessStorageHealthProbe` 时不再重复注册同连接健康探针；
  - `document/{MessageBlockDoc,AttachmentMetadataDoc,MessageIdMappingDoc,MessageMutationDoc}`：分块消息历史、附件元数据、ID 映射与撤回变更文档；
  - `MongoMessageHistoryRepository`：面向 `(conversationId, seq)` 分块布局（`blockNo = seq / blockSize`）的历史读写、批量幂等落盘与冷未读重算。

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

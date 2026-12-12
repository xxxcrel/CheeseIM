# storage-history/ARCH.md — 消息历史 Mongo adapter

> 状态：权威。修改本模块前先读根 `AGENTS.md`、`server/AGENTS.md` 与本文件。

## 1. 职责

storage-history 是 `MessageHistoryRepository` 的 Mongo 实现模块，只拥有：

- `message_block`、`message_id_mapping`、`attachment_metadata`、`message_mutation` Document；
- 历史批量 upsert、block range、mapping、attachment、mutation cursor 查询；
- Mongo Document/BSON 到 `common-core.history.model` 的转换；
- `HistoryMongoAutoConfiguration` 条件装配。

仅 `postmaster` 运行时依赖本模块（负责历史块读写与查询）。其它服务不应仅为“可能用历史”引入它。

## 2. 依赖方向

```text
postmaster
    │
    ├──> common-core: MessageHistoryRepository + history.model
    └──> storage-history: Mongo adapter（运行时实现）
                     └──> common-core/common-api
```

- common-core 不得反向依赖 storage-history；
- feature 源码不得 import `storage.history.mongo.document` 或 `org.bson`；
- port/model 不得 import Spring Data；
- `verifyHistoryArchitectureBoundary` 是构建门禁。

## 3. 装配

模块是 library，禁用 bootJar。Spring Boot 通过
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 加载
`HistoryMongoAutoConfiguration`；只有存在 `MongoTemplate`、历史引擎解析为 `mongo`（`cheeseim.storage.history.type` / `cheeseim.storage.type` 默认 `mongo`）且调用方没有自定义
`MessageHistoryRepository` 时才创建默认 adapter，并注册 `mongoHistoryStorageHealthProbe` 接入统一 `storage` 就绪探针（`cluster` 模式下同时校验 `spring.mongodb.uri` 非空）。

不要让 `postmaster` 扫描 storage 包，也不要把 adapter 放回 common-core 全量 component scan。

## 4. 数据不变量

- `message_block` 以 conversationId 为 shard key，upsert/点查必须显式携带 conversationId；
- `message_id_mapping` 以 serverMsgId 为 shard key，upsert 查询必须携带 serverMsgId；复合索引 `idx_message_mapping_conv_sender_client` 覆盖 `(conversationId, senderId, clientMsgId)`；
- mapping `_id` 默认 `{conversationId}:{senderId}:{clientMsgId}`（当 `senderId`/`clientMsgId` 含 `:` 时使用长度前缀 `v2:`），全部不可变字段仅通过 `$setOnInsert` 写入；查询先按 `_id` 点查，缺失时按发送者作用域回查复合索引兼容存量文档；
- 历史写支持单事件 `persist` 与跨会话合并批次 `persistBatch`，均严格遵循 `message_block` → `attachment_metadata` → `message_id_mapping` 顺序的 unordered bulk upsert；mapping 并发 `E11000` 仅在存储的 `(serverMsgId, seq)` 与当前批次完全一致时幂等收敛；
- `findMessagesBySeqRange` 在适配器内部按块执行有界扫描（单次上限 16 块，多探测 1 块判定后续块），对外仅返回纯 `MessageSlot` 切片 `MessageRangeSlice`；`findRecentMessages` 在适配器内部按块窗口反扫并统计非空槽位数，对外返回降序 `MessageSlot` 列表；`countUnreadMessages` 按块分页统计排除自身发送、`needUnreadCount=false` 与 `REVOKED` overlay 后的精确未读收件数；
- mutation 以确定性 `{serverMsgId}:REVOKED` ID 和 `$setOnInsert` 幂等写入；
- BSON Binary 必须在 adapter 边界转为 `byte[]`，不得泄漏到业务服务；
- collection/index 改动同步 `distro/mongo/ensure-im-indexes.js`、`distro/mongo/enable-im-sharding.js` 与灾备检查。

## 5. 验证

```bash
./gradlew verifyHistoryArchitectureBoundary
./gradlew :storage-history:compileJava :postmaster:compileJava
```

正式合并前需执行 adapter contract test，并在真实 mongos 环境完成 targeted query smoke。

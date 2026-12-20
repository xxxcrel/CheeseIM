# postbook 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、会话增量同步与版本游标模型

会话列表维护独立的每用户单调版本号体系，支持弱网/重连下的低成本增量同步：

- **游标与日志分离**：`conversation_version_cursor` 持久保存用户当前 `(versionId, version, updatedAt)` 锚点（永不过期）；`conversation_version_log` 保存 30 天内的变更流（`INSERT / UPDATE / DELETE / READ_STATE_UPDATED`），按 `(ownerUserId, idempotencyKey)` 保证重复写入不递增版本号。
- **写放大治理**：
  - 单条写入热路径直接执行原子 `findAndModify($inc)`（省去常态 `findById` 探测 RTT），仅首次冷用户回退初始化游标；
  - 普通群建群及新增成员时，由 `GroupMembershipCommandServiceImpl` 在同一本地事务内直接调用 `ConversationSettingsMutationService.createGroupConversationsInCurrentTransaction` 经 `createIfAbsentBatch` 批量建会话并统一调用 `ConversationVersionLogRepository.appendBatch(List<VersionLogEntry>)` 批量推进成员游标与写入日志，消除跨 RPC 故障窗口及 500 人建群单事务 O(N) 串行往返。
- **增量同步与防放大边界**：
  - `ConversationVersionSyncCoordinator` 校验客户端 `(versionId, version, idHash)`：命中连续窗口则仅下发增量 `insert/update/delete` 与 `readStateChangedConversationIds`，否则回退全量快照；
  - `ConversationSyncServiceImpl.resolveVisibleConversationIds` 直接调用单次 `getAllConversations` 消除重复 `findInGroups` 双查；冷未读回算合并为单次 `countUnreadMessagesBatch`（单次 ≤ 20 会话，禁 Dubbo 重试）；`pullMessagesBySeqRanges` 强制 50 会话 / 1,000 条上限与 `retries=0`。

---

## 二、送达高水位与已读高水位状态机

`CHAT_DELIVERY`（设备级）与 `CHAT_READ`（用户级）均采用“Redis Lua 单调推进 + 分片异步批落库 + 控制事件 outbox 补偿”架构：

```mermaid
flowchart LR
    ACK["CHAT_DELIVERY / CHAT_READ ACK"] --> Lua["Redis Lua 单调 MAX 水位"]
    Lua -->|乱序旧 ACK| Skip["直接短路返回"]
    Lua -->|水位推进或同水位修复| W1["ShardedAsyncBatchWriter\n15ms 聚合 $max 批量落库"]
    Lua --> W2["DeliveryNotificationBatchDispatcher /\nReadStateAsyncEventWriter"]
    W2 --> Outbox["appendBatch 写入 control_event outbox"]
    Outbox --> Push["ControlNotificationDispatcher.dispatchBatch"]
    Push -->|全部在线受理| Mark["ControlEventDeliveredBatchWriter\n批量标记 DELIVERED"]
    Push -->|离线/失败| Comp["保留 PENDING 交由 postman 补偿"]
```

- **群聊已读零历史扫描**：`ReadStateServiceImpl.acknowledge` 仅对单聊部分已读同步调用 `postmaster` 精确回算未读；**群聊部分已读直接跳过历史块扫描**，交由 `maxSeq - readSeq` 估算与按需快照回算，阻断活跃大群成员已读风暴击穿历史库；群已读通知只同步阅读者本人多端，不广播全群。
- **单聊送达热点打散与可靠性**：`DeliveryNotificationBatchDispatcher` 按 `senderUserId|conversationId` 分片打散大 V/系统号发件人单队列热点；写 outbox 异常直接上抛触发 `ShardedAsyncBatchWriter` 退避重试，绝不吞错丢弃离线发件人回执。
- **写后缓冲停机契约**：全部 `ShardedAsyncBatchWriter`（`ReadSeq` / `DeliverySeq` / `ReadStateAsyncEvent` / `DeliveryNotification` / `ControlEventDelivered`）单 writer 停机等待上限统一收敛为 `5s`，确保多 writer 顺序排空总耗时严格落在 K8s 30s 优雅停机窗口内；`ReadStateAsyncEventWriter` 批内单条 DB 写入失败时对失败子集有限重投（最多 3 次），不静默丢失。

---

## 三、访问权限与发送权限分离原则

业务层严格区分“读取/会话访问权限”与“实时消息发送权限”两种缓存策略：

| 权限服务 | 场景 | 缓存策略与不变量 |
| --- | --- | --- |
| `ConversationPermissionServiceImpl` | 会话详情、同步、已读/送达 ACK、历史拉取 | **零正授权缓存，实时 fail-closed**：`s:/n:` 做 O(1) 规范 ID 归属校验；`g:/ng:` 实时查 `group_member`（Mongo/JDBC 均建有 `(userId, groupId)` 复合索引覆盖批量 `findInGroups`），退群/踢人立即生效、DB 故障默认拒绝 |
| `GroupMessageSendPermissionServiceImpl` | 群聊高频发送（`postoffice` / `postmaster`） | **L1 + Single-Flight + L2 聚合缓存**：`GroupPermissionMetadataCache` 缓存群元信息（L1 3s + ±20% 抖动 / 50k 上限 + 进程内 single-flight + L2 30s Redis），发送者决策按 `membershipVersion` 隔离，普通群超 500 人在 `GroupMembershipCommandServiceImpl` 事务内自动升格 `SUPER_GROUP` |

---

## 四、缓存一致性与防击穿设计

- **写后提交失效**：所有领域写操作遵循“先 DB 事务，后缓存失效”，经 `PostCommitCacheInvalidator` 注册在事务 `afterCommit` 阶段执行区域化失效与退避补偿，杜绝脏读。
- **防穿透/击穿/雪崩**：`RedisCacheRegion` 内置进程内 `ConcurrentHashMap<String, CompletableFuture<T>>` single-flight 合并热 key 失效并发回源，并对 ≥ 10s 的 TTL 自动施加 ±10% 随机抖动防止缓存同时到期雪崩。

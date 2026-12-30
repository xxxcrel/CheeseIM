# postbook 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 包职责

会话账簿实现位于 `com.cheeseocean.im.postbook.postbox` 单包，按 conversation（会话门面、视图、设置与可见性）、sync（消息和元数据同步）、read（已读水位）、delivery（送达水位与通知）分组。单包保留内部协作者的 package-private 可见性。群成员变更与会话视图创建继续由同一 `PersistenceTransactionExecutor` 事务编排；水位写入仍由现有异步 writer 承担。配置绑定类 `ReadSeqPersistenceWriterProperties` 保持在 `config` 包。

## 一、会话增量同步与版本游标模型

会话列表维护独立的每用户单调版本号体系，支持弱网/重连下的低成本增量同步：

- **游标与日志分离**：`conversation_version_cursor` 持久保存用户当前 `(versionId, version, updatedAt)` 锚点（永不过期）；`conversation_version_log` 保存 30 天内的变更流（`INSERT / UPDATE / DELETE`），按 `(ownerUserId, idempotencyKey)` 保证重复写入不递增版本号。
- **写放大治理**：
  - PostgreSQL 在事务内锁定用户版本游标，按幂等键排除已写入的记录，只为新日志分配版本。
  - 普通群建群及新增成员时，由 `GroupMembershipCommandServiceImpl` 在同一本地事务内直接调用 `ConversationSettingsMutationService.createGroupConversationsInCurrentTransaction` 经 `createIfAbsentBatch` 批量建会话并统一调用 `ConversationVersionLogRepository.appendBatch(List<VersionLogEntry>)` 批量推进成员游标与写入日志，消除跨 RPC 故障窗口及 500 人建群单事务 O(N) 串行往返。
- **增量同步与防放大边界**：
  - `ConversationVersionSyncCoordinator` 校验客户端 `(versionId, version, idHash)`：命中连续窗口则仅下发增量 `insert/update/delete` 与 `readStateChangedConversationIds`，否则回退全量快照；
  - `pullMessagesBySeqRanges` 单次最多 50 个会话、500 条消息，配合 `MessagePullBudget` 应用字节上限。未读在快照读取时按水位差计算。

### 删除、重现与同步

单聊历史批次中最小正序号为 1 时，`ensureSingleChatConversations` 幂等创建双方视图。普通群在建群或加人事务内创建视图。删除保留 `im_user_conversation` 行，重置个人设置，把当前可见上界记到同步点的 `deleted_seq`。默认值为 -1，删除空会话可以写入 0。

`ConversationViewCache` 每次按当前权限和删除边界筛选列表。存在删除标记且可见上界不超过该标记时隐藏，超过后重新列出。`idHash` 基于筛选后的 ID 计算。版本相同但哈希不同，或增量日志的插入集合未覆盖重现会话时，`ConversationVersionSyncCoordinator` 回退全量同步。

---

## 二、送达高水位与已读高水位状态机

单聊接收端按当前设备身份确认本地连续落盘进度。服务端按用户和会话聚合送达与已读水位，分别写入 `uc:s:<uid>:<cid>` 的 `d` 和 `r`，默认 TTL 为 7 天。

```mermaid
flowchart TD
    D["CHAT_DELIVERY · 规范单聊"] --> B["按可见上界限制 ACK"]
    R["CHAT_READ · 校验身份与群成员区间"] --> B
    B --> DD["送达 · advanceIfPresent"]
    DD -->|缺少 d| C["从 PostgreSQL 恢复水位下界"]
    C --> DA["advanceFromPersisted"]
    B --> RR["已读 · advanceReadSeqOnly"]
    DD -->|热命中| P["异步合并写入用户会话同步点"]
    DA --> P
    RR --> P
    P -.-> S["read-snapshots · 离线查询"]
```

- `CHAT_DELIVERY` 只接受规范单聊。群和通知依靠序号补拉，群前台阅读仍可提交 `CHAT_READ`。发送方从快照读取 `peerDeliveredSeq` 与 `peerReadSeq`。
- `ReadStateServiceImpl` 校验授权和可见上界后推进水位。重复确认可补写持久层，同水位可补发在线通知，只有实际推进才返回 `changed=true`。只有追平时才请求清零未读快照。
- 未读按 `max(0, maxSeq - max(readSeq, minSeq))` 计算。群聊先按成员区间限定可见上界，群已读只同步阅读者自己的设备。
- `DeliveryNotificationBatchDispatcher` 和 `ReadStateAsyncEventWriter` 合并在线通知。写后缓冲与通知独立，进程异常退出可能损失未刷盘的进度。

---

## 三、访问权限与发送权限分离原则

业务层严格区分“读取/会话访问权限”与“实时消息发送权限”两种缓存策略：

| 权限服务 | 场景 | 缓存策略与不变量 |
| --- | --- | --- |
| `ConversationPermissionServiceImpl` | 会话详情、同步、已读/送达 ACK、历史拉取 | **零正授权缓存，实时 fail-closed**：`s:/n:` 做 O(1) 规范 ID 归属校验；`g:/ng:` 实时查 `group_member`（批量查询使用 `findInGroups`），退群/踢人立即生效、DB 故障默认拒绝 |
| `GroupMessageSendPermissionServiceImpl` | 群聊高频发送（`postoffice` / `postmaster`） | **L1 + Single-Flight + L2 聚合缓存**：`GroupPermissionMetadataCache` 缓存群元信息（L1 3s + ±20% 抖动 / 50k 上限 + 进程内 single-flight + L2 30s Redis），发送者决策按 `membershipVersion` 隔离，普通群超 500 人在 `GroupMembershipCommandServiceImpl` 事务内自动升格 `SUPER_GROUP` |

---

## 四、缓存一致性与防击穿设计

- **写后提交失效**：所有领域写操作遵循“先 DB 事务，后缓存失效”，经 `PostCommitCacheInvalidator` 按最小失效契约 `CacheInvalidationRegion` 注册在事务 `afterCommit` 阶段执行区域化失效与退避补偿，杜绝脏读。
- **防穿透/击穿/雪崩**：`RedisCacheRegion` 内置进程内 `ConcurrentHashMap<String, CompletableFuture<T>>` single-flight 合并热 key 失效并发回源，并对 ≥ 10s 的 TTL 自动施加 ±10% 随机抖动防止缓存同时到期雪崩。

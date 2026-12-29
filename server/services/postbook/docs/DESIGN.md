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
  - `ConversationSyncServiceImpl.resolveVisibleConversationIds` 直接调用单次 `getAllConversations` 消除重复 `findInGroups` 双查；冷未读回算合并为单次 `countUnreadMessagesBatch`（单次 ≤ 20 会话，禁 Dubbo 重试）；`pullMessagesBySeqRanges` 强制 50 会话 / 1,000 条上限与 `retries=0`，并与 `postmaster` 共享 `MessagePullBudget` 统一执行字节预算与续拉裁剪。

### 同步自愈的有界续扫

`syncConversations` 从每用户持久检查点读取扫描位置，按 `(user_id, conversation_id)` 原始同步点索引取最多两页，每页上限 200。每页先批查已有视图，再保留 `max_seq > max(deleted_seq,min_seq)` 或 `deleted_seq > 0` 且热 `uc:s` 中的 `m` 字段超过边界的缺失项，实时权限和普通群类型在补建事务前检查；事务内锁定同步点后仅复核删除/清空水位，再条件创建视图并追加版本日志，不在该事务内重新校验权限或群类型。每请求补建候选最多 200；剩余补建额度约束下一页大小，读取的原始项均处理完成才移动位置。

扫描完成后至多一次 revision CAS 提交位置；补建失败或热水位读取失败直接中断，检查点保持不变。仓储支持参与调用者事务，当前同步自愈先提交各页视图与版本日志事务，再在所有页处理成功后独立执行检查点 CAS，两者不共享提交；期间崩溃会重放已处理项，不跳过未完成项。并发实例过期 CAS 失败不能覆盖新位置；已有视图的重放不改变个人设置、不追加 INSERT。空页或短页结束一轮并回绕；起点扫描已到尾部时没有续扫位置变化，无需写检查点。

排序取消动态水位优先级，改用原始主键范围定位，避免每页计算 CASE 排序或装载全用户数据。每轮还会检查已有视图和无候选水位，大用户无差异同步仍需有界读页和一次进度写；单次预算不代表一次同步完成。有限稳定集合、持续同步及存储可用时，权限过滤前缀不能永久遮蔽合法尾项。游标前新增项、权限恢复和热水位变化由回绕覆盖；并发退群授权竞态及没有任何同步点的缺失事实仍属既有边界。

---

## 二、送达高水位与已读高水位状态机

`CHAT_DELIVERY`（设备级）与 `CHAT_READ`（用户级）均采用“Redis Lua 单调推进 + 分片异步批落库”权威水位模型；控制面通知按单调水位与必达事件分层（`CHAT_DELIVERY` 微批合并尽力在线直推、不写 outbox；`CHAT_READ` 写版本日志与 `control_event` outbox 补偿）：

```mermaid
flowchart LR
    ACK["CHAT_DELIVERY / CHAT_READ ACK"] --> Lua["Redis Lua 单调 MAX 水位"]
    Lua -->|乱序旧 ACK| Skip["直接短路返回"]
    Lua -->|水位推进或同水位修复| W1["ShardedAsyncBatchWriter\n15ms 聚合 $max 批量落库"]
    Lua -->|CHAT_DELIVERY| DN["DeliveryNotificationBatchDispatcher\n50ms 微批合并最高 deliveredSeq"]
    DN --> BestEffort["ControlNotificationDispatcher.dispatchBatch\n尽力在线推送 (不写 outbox)"]
    Lua -->|CHAT_READ| W2["ReadStateAsyncEventWriter"]
    W2 --> Outbox["appendBatch 写入 control_event outbox"]
    Outbox --> Push["ControlNotificationDispatcher.dispatchBatch"]
    Push -->|全部在线受理| Mark["ControlEventDeliveredBatchWriter\n批量标记 DELIVERED"]
    Push -->|离线/失败| Comp["保留 PENDING 交由 postman 补偿"]
```

- **单聊专属 1-RTT 送达与零冗余查库**：设备送达 `CHAT_DELIVERY` 仅适用于规范单聊（`s:<min>:<max>`）；非单聊（`g:`/`n:`/`ng:`）在网关 `ChatDeliveryMessageHandler` 直接以 `INVALID_PARAM` 拒绝，`DeliveryStateServiceImpl` 同样独立校验规范单聊归属并对非单聊返回 `null`（零写库、零 Redis、零通知）。单聊热路径先执行 O(1) 规范参与者校验，结合 5s 有界正向 L1 视图缓存（仅缓存非空已授权 `PRIVATE` 视图）与单槽 `uc:s` 字段 `d:<deviceId>` Lua `advanceWithinHotMax` 将热态送达压缩至 1 次 Redis RTT（冷态无缝回退 `resolveAckWatermark` + `advance`）；群聊消息可靠性依赖 TCP 传输、`seq` 缺口补拉与前台 `CHAT_READ`；`ReadStateServiceImpl` 对普通群（`g:`）跳过 `im:conv:detail`，经 `ConversationVisibilityResolver.resolveGroupReadAccess` 执行单次实时 open-epoch 授权校验（零正授权缓存，离群/踢人 fail-closed），并通过单槽 Lua `advanceReadWithinHotMax` 在 1 次 Redis RTT 内完成热水位推进与近似未读更新（冷缓存或超级群复用 `access` 走 `resolveGroupAckWatermark` 回退，消除重复查库）；单聊已读同样复用 5s 有界正向 L1 `PRIVATE` 视图缓存，追平态 1 次 RTT 完成，部分已读回退精确统计。
- **群聊已读零历史扫描**：`ReadStateServiceImpl.acknowledge` 仅对单聊部分已读同步调用 `postmaster` 精确回算未读；**群聊部分已读直接跳过历史块扫描**，交由 `maxSeq - readSeq` 估算与按需快照回算，阻断活跃大群成员已读风暴击穿历史库；群已读通知只同步阅读者本人多端，不广播全群。
- **单聊送达热点打散与控制面减负**：`DeliveryNotificationBatchDispatcher` 按 `senderUserId|conversationId` 分片打散大 V/系统号发件人单队列热点，并在 50ms 微批窗口内按 `(recipientUserId, deviceId, conversationId)` 仅保留最高 `deliveredSeq` 经 `dispatchBatch` 尽力在线直推发件人；权威水位由 `DeliveryStateStore` 与 `im_user_conversation_delivery_state` 承载，不再写入 `im_control_event` outbox，发件人离线或推送异常直接收敛不重试，离线端重连通过 `/read-snapshots` 与 `/read-snapshots/page` 聚合返回的 `peerDeliveredSeq` 收敛最新水位。冷缓存 `advanceUserMaxSeq` 不再按 `minBatchSeq == 1` 推断未读数，冷态仅推进 `maxSeq`，缺失未读由历史精确回算恢复。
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

- **写后提交失效**：所有领域写操作遵循“先 DB 事务，后缓存失效”，经 `PostCommitCacheInvalidator` 按最小失效契约 `CacheInvalidationRegion` 注册在事务 `afterCommit` 阶段执行区域化失效与退避补偿，杜绝脏读。
- **防穿透/击穿/雪崩**：`RedisCacheRegion` 内置进程内 `ConcurrentHashMap<String, CompletableFuture<T>>` single-flight 合并热 key 失效并发回源，并对 ≥ 10s 的 TTL 自动施加 ±10% 随机抖动防止缓存同时到期雪崩。

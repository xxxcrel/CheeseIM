# postbook/ARCH.md — 名录账簿（业务域）事实快照

> 用户 / 好友 / 黑名单 / 群 / 会话 / 同步点。缓存统一经 common-core `CacheStore`。核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)。
> 独立启动类 `PostBook` 加载 `application-postbook.yml`。

## 1. 子包

| 包 | 职责 |
| --- | --- |
| `service/friend/` | 好友关系 + 申请 + 实时通知 |
| `service/conversation/` | 会话门面（`ConversationServiceImpl`）+ 内部职责协作者（`ConversationViewCache` 视图查询与失效、`ConversationVersionSyncCoordinator` 版本同步、`ConversationSettingsMutationService` 创建与配置写路径、`ConversationControlEventPublisher` 控制事件派发、`DeliveryNotificationBatchDispatcher` 单聊送达回执微批合并尽力在线直推）+ `ConversationSyncServiceImpl`/`ReadStateServiceImpl`/`DeliveryStateServiceImpl` |
| `service/group/` | 群成员查询 + 群发送权限聚合（群状态/成员/禁言/扩散类型） |
| `service/user/` | 用户信息 + 全局 receiveOpt |
| `service/permission/` | 发送权限聚合；会话访问权限唯一provider，按canonical归属和当前群成员事实判定 |
| `service/blacklist/` | 黑名单 |

## 2. 数据模型事实

### 2.1 会话三件套

| 实体 | 业务主键 | 用途 |
| --- | --- | --- |
| `UserConversation` | `(ownerUserId, conversationId)` | 用户私有会话视图（置顶/免打扰/未读）|
| `ConversationSequence` | `conversationId` | 全局会话 seq 锚点 |
| `ConversationVersionLog` | `(ownerUserId, versionId, version)` | 用户会话列表变更日志，可选 `idempotencyKey` 唯一约束 `(ownerUserId, idempotencyKey)` |
| `ConversationVersionCursor` | `ownerUserId` | 原子分配会话同步版本并保留 `(versionId, latestVersion, updatedAt)` 锚点，不随日志过期清理 |

`ConversationVersionLog` 默认保留 30 天（`cheeseim.storage.retention.version-log-days`）。版本由独立 cursor 记录原子分配；增量同步以 cursor 锚点（含 epoch/latestVersion）校验窗口，检查连续版本前缀、晚提交宽限期（5s）、客户端超前/负版本与最新态 `idHash`，不满足连续窗口或全部日志过期时回退全量。`UserConversationRepository.findAll` 强制上限 5000 条防止极端账号无界装载。

### 2.2 好友/黑名单

- 好友关系**双向写扩散**：`acceptFriendRequest` 写 `left` 和 `right` 两条（`FriendRelationServiceImpl.java:179`）
- 好友申请状态与双向好友关系通过 `PersistenceTransactionExecutor` 原子提交；通知和缓存失效在提交后执行。
- 黑名单单向：`(ownerUserId, blockUserId)`

### 2.3 群

- `Group.groupType`：`NORMAL_GROUP(2)` 写扩散 / `SUPER_GROUP(3)` 读扩散
- 群成员主键 `(groupId, userId)`，角色 owner/admin/member
- 群成员关系写入统一走 `GroupMembershipCommandService`：在单一持久化事务内更新当前成员、`group_member_epoch` 与 `Group.membershipVersion`，并由内部 Spring 协作者 `ConversationSettingsMutationService.createGroupConversationsInCurrentTransaction` 对 `NORMAL_GROUP` 原子补建初始/新增成员会话视图与 `INSERT` 版本日志（无同服务 Dubbo 自调用，不覆盖已有成员配置）；`SUPER_GROUP` 及超限升格群禁止建全员视图；存量群首次使用前建立版本 1 基线
- 禁言 `muteEndTime`，`isMuted()` 即时计算

## 3. 同步模型

要点：

- **会话元数据同步**：服务端维护 `ownerUserId` 维度的 `ConversationVersionCursor` 锚点与 `ConversationVersionLog`，客户端按 `(versionId, version, idHash)` 增量同步；单次增量超过 200 条、日志窗口截断或客户端版本超前/不合法时回退全量；未提交尾洞在宽限期（5s）内截断安全水位避免漏读，超宽限期回退全量。
- **消息同步**：会话维度 seq/range/maxSeq，客户端按会话拉缺口消息；`pullMessagesBySeqRanges` 消费 `postmaster` 提供的 `MessageHistoryQueryService` `SeqRangePage`（`limitPerConversation` 上限 200），透传真实 `coveredEndSeq` 与 `completed` 标志避免稀疏空洞提前终止。`ConversationVisibilityResolver` 为单查、批查、补拉、已读与送达提供唯一的可见水位解析真源：普通会话热缓存命中时沿用个人热进度；热缓存缺失时通过带成员版本范围的历史最大持久 seq 补齐尾部，再与持久个人位点合并。`SUPER_GROUP` 忽略陈旧个人 `uc:s`（`m` 字段）/`sync_point.max_seq`，按成员 `group_member_epoch` 可见版本区间校验 `conv:pubState`（未命中或超出可见区间时回源 `MessageHistoryQueryService.findMaxPersistedSeq/Batch`），所有读路径均禁止读取 `ConversationSequenceRepository.getMaxSeq` 预留号段上界，并支持无 `UserConversation` 行的活跃超级群成员。
- sync/pull 复用 `ConversationServiceImpl` 的实时归属与当前群成员过滤结果，避免重复查群成员表，历史脏视图不能获得消息权限；`SUPER_GROUP` 活跃成员即使无持久化 `UserConversation` 行也可正常查水位、补拉与已读。设备送达仅限规范单聊。
- **群已读授权**　群必须存在、状态正常且具有开放成员区间。缺少区间仓储时拒绝推进。普通群热路径要求 `m` 和 `r` 同时存在，旧 ACK 保留精确未读，部分推进删除 `u`，追平才写零。单聊部分推进回退到精确计数。
- **精确未读与已读**：`getConversationReadSnapshots` 对普通会话优先读取热未读（含精确值 `0`），热未读缺失且 `maxSeq > readSeq` 时将最多 20 个冷会话合并为单次 `MessageHistoryQueryService.countUnreadMessagesBatch` RPC 按历史精确回算并经 CAS `warmUnreadState` 回填；`/read-snapshots` 与 `/read-snapshots/page` 同时为单聊聚合返回对端跨设备最高送达水位 `peerDeliveredSeq`，构成无 Delivery Outbox 的离线恢复闭环。对 `SUPER_GROUP` 忽略遗留 `uc:s`（`u` 字段）、跳过 `warmUnreadState`，按成员可见版本区间直接走批量精确未读统计。`ReadStateServiceImpl.acknowledge` 对 `SUPER_GROUP` 走 `advanceReadSeqOnly` 仅推进 `uc:s` 的 `r` 字段并清理遗留 `m`/`u` 字段；仅对单聊部分已读按历史精确回算未读，群聊部分已读跳过历史扫描防止活跃大群打穿历史库；在线已读通知成功后经 `ControlEventDeliveredBatchWriter` 异步合批标记 `DELIVERED`；`DeliveryNotificationBatchDispatcher` 按 `senderUserId|conversationId` 分片（50ms 微批窗口）合并同设备同会话最高 `deliveredSeq` 后经 `dispatchBatch` 尽力在线直推发件人（不再写入 `im_control_event` outbox）；`ReadSeqPersistenceWriter` 仅在追平时清零 `UserConversation.unreadCount`。
- **readSeq / deliveredSeq**：Redis 即写 + 存储 write-behind。`ReadSeqPersistenceWriter` 与 `DeliverySeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter`（按 userId 分桶聚合最大水位、有界主/回退队列、指数退避重试、单 writer 停机等待上限 5s 匹配 30s 优雅停机窗口）。DB 是恢复水位，Redis 是即时热状态。设备字段缺失时按用户、设备与会话查库，和热态、授权上界内的 ACK 原子取最大值。默认 15ms 聚批，提交前崩溃可能丢失待写水位。
  已读 ACK 在热水位推进或同水位重试（`requestedReadSeq >= readSeq`）时，以稳定幂等键 `read:{user}:{conv}:{seq}` 补齐 `ConversationVersionLog` 与控制事件 outbox；outbox 已 `DELIVERED` 时跳过在线通知，在线投递失败保持 `PENDING` 由补偿调度器与 `/control-events` 游标恢复。
- **发送权限聚合**：`MessageSendPermissionServiceImpl` 聚合 `FriendRelationService` / `UserInfoService` / `ConversationService` 本地调用，供 `postoffice` 本地发送管线与 `postmaster` S2S 发送一次性校验；黑名单先短路，避免无谓的接收选项查询。
- **群扇出接收授权**　`GroupMembershipQueryServiceImpl.checkFanoutReceivePermissions` 每页直接查询群记录，非 NORMAL 拒绝。可信页正版本匹配则复用页成员，否则批查当前成员取交集。发送请求无快照版本字段。
- **群发送权限聚合**：`GroupMessageSendPermissionServiceImpl` 在缓存缺失时查询群元数据并批查发送成员，返回群状态、成员/禁言结论与 groupType；`postoffice` 单 sender 与 `postmaster` 同群批 sender 共用该契约。
- 群发送权限使用 L1（3s + ±20% 抖动）+ single-flight 合并回源 + 30 秒 Redis L2 快照缓存，并缓存不存在群/非成员拒绝结果；发送者 key 含 `membershipVersion`，同群 key 使用共同 hash tag。成员 mutation 精确失效 L1 与 L2 群元数据，旧版本 sender key 自然隔离。
- `GroupMembershipCommandServiceImpl` 强制普通群（`NORMAL_GROUP`）写扩散成员上限（默认 `500`，`cheeseim.business.group.normal-max-members`），建群或加人超限时在同事务内自动升级为读扩散 `SUPER_GROUP`。
- `ConversationSettingsMutationService` 统一承载显式建群/入群事务内建视图（`createGroupConversationsInCurrentTransaction`）、消息驱动的 `ensureSingleChatConversations`/`ensureGroupChatConversations`（强制校验 `triggerSeq > 0`，先按 `findExistingKeys`/`findExistingOwnerUserIds` 跳过已存在视图，缺失侧按 `triggerSeq > max(deletedSeq, minSeq)` 阻断旧重放，并在写事务内先调用 `syncPointRepository.lockByKeys` 锁定当前读串行化并发删除与创建，经 `createIfAbsent`/`createIfAbsentBatch` 仅对原子新插记录写入一次 `INSERT` 版本日志）、用户删除（`deleteConversation` 仅采信用户自身热/持久进度单调写 `deleted_seq`，绝不读取全局 `conv:maxSeq` 且绝不修改 `max_seq`；事务前预写 `DEL:*` 阻断并发回写、回滚时 `finally` 清理，提交后经 `PostCommitCacheInvalidator` 写入 `D:*` 并有界退避重试）及同步入口自愈（`reconcileMissingViewsForUser`，在 `syncConversations` 依据持久 `max_seq > max(deleted_seq, min_seq)` 或刷库前热 `uc:s` 中的 `m` 字段经实时权限与普通群校验后补建因陈旧 Redis 就绪标记漏建的视图）。
- 同步自愈按原始同步点 `conversationId` 存储顺序续扫，每请求最多 2 页、400 个原始项、200 个补建候选；已有视图、无权限、超级群、无热增量及不支持类型均消耗扫描预算并推进。每用户检查点使用业务存储 revision CAS，每请求至多一次写入；从起点已扫至尾部时不写检查点。实时权限和普通群类型在补建事务前检查，事务内锁同步点后仅复核删除/清空水位；各页视图与版本日志先提交，扫描批处理成功后再独立 CAS 推进检查点，两者不共享提交。失败保留原位置、崩溃允许幂等重放；尾部回绕使游标前新插入项最终可达。
- `ConversationSyncServiceImpl.pullMessagesBySeqRanges` 强制单次上限 50 会话 / 1000 条消息，与 `postmaster` 共享 `MessagePullBudget` 执行字节预算与续拉规则，且关闭 `MessageHistoryQueryService` 自动重试（`retries=0`），防止重连风暴与 8MB Dubbo 帧超限；`ReadStateServiceImpl` 的在线已读控制事件保留期收敛为 7 天。
- 会话当前态按 owner 存在 `conversation`；conversation 维度的非默认投递偏好单独写入 `conversation_delivery_preference`，离线推送禁止回退扫描 owner 当前态集合。
- `ConversationPermissionServiceImpl` 在 `postbook` 导出：`s:` 必须是规范参与者，`n:` 只归收件人，`g:`/`ng:` 要求当前群成员且附带清空下界 `minSeq` 与 `group_member_epoch` 可见版本区间（缺有效开放 epoch 时 fail-closed）；不缓存正授权，群仓储失败拒绝。
- `setConversations` 只更新已有且当前授权的视图，任何副作用前整体预检 owner/type/target/receiveOpt，不创建视图。详情、列表/IDs/置顶/免打扰、hash 和全量/增量 sync 均实时过滤；返回副本按 canonical ID 还原 type/target 字段。消息 sync 仅在已授权后回退全局水位，不在授权前以此推导可见性。

## 4. 事务与缓存规范

- 业务模块禁止使用 `@Transactional` 或依赖 `org.springframework.transaction.*`（由 `verifyBusinessStorageArchitectureBoundary` 门禁强制）；所有多表/多实体原子写统一经 `PersistenceTransactionExecutor.execute(...)` 执行。
- 业务服务只通过 common-core `CacheStore` 创建带固定 key 前缀、值类型和 TTL 的 `CacheRegion`；不得直接注入 Redis 客户端。
- 缓存一律使用 Redis JSON，读取类型显式声明，不使用 Java 序列化或 DefaultTyping；群权限与好友热点短 TTL 本地缓存统一复用 `common-core` `BoundedLocalCache`。
- 提交后缓存失效统一经 `PostCommitCacheInvalidator` 按 `CacheInvalidationRegion` 最小契约隔离执行：单个区域失效异常不阻断其余区域，失败 key 按 `(region, key)` 合并入有界指数退避重试队列并上报 Micrometer 指标，不向上抛出异常也不回滚已提交业务。
- 用户资料/接收选项 TTL 为 5 分钟，好友关系为 10 分钟，会话视图为 12 小时；缓存未命中可接受，不做旧 key 双写。

## 5. 索引与边界

- 权威表结构与索引定义见 `distro/postgres/schema-business.sql`（核心覆盖索引含 `(owner_user_id, conversation_id)`、`(owner_user_id, pinned DESC, updated_at DESC)`、`(user_id, group_id)` 批量权限查与 `(owner_user_id, friend_user_id)`）；存储扩展机制见 [STORAGE.md](../../docs/architecture/STORAGE.md)。
- `postbook` **不持有消息历史**（归口 `postmaster`），**不操作连接**（归口 `postoffice`），不下沉 HTTP DTO（只在 `postdesk`）。
- 通过 Dubbo 被 `postoffice` / `postdesk` / `postbox` / `postmaster` 调用。

## 6. 改动评估 checklist

- [ ] 改 `UserConversation` 字段需同步 sync 协议与客户端缓存
- [ ] 禁止修改 `conversationId` 规范前缀形态（`s:/g:/n:/ng:`）
- [ ] 改 sync point 字段需同步 sdks/go 拉取协议
- [ ] 新增 cache 默认 `REMOTE`，验证写后清除时序
- [ ] 改群成员/禁言/群状态写路径时同步失效 `group:send-permission` L1/L2 缓存与递增 `membershipVersion`

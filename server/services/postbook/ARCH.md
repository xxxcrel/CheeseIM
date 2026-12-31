# postbook/ARCH.md — 名录账簿（业务域）事实快照

> 用户 / 好友 / 黑名单 / 群 / 会话 / 同步点。缓存统一经 common-core `CacheStore`。核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)。
> 独立启动类 `PostBook` 加载 `application-postbook.yml`。

## 1. 子包

| 包 | 职责 |
| --- | --- |
| `service/friend/` | 好友关系 + 申请 + 实时通知 |
| `postbox/` | conversation：`ConversationServiceImpl`、`ConversationSettingsMutationService`、`ConversationViewCache`、`ConversationVersionSyncCoordinator`、`ConversationVisibilityResolver`；sync：`ConversationSyncServiceImpl`；read：`ReadStateServiceImpl`、`ReadStateAsyncEventWriter`、`ReadSeqPersistenceWriter`；delivery：`DeliveryStateServiceImpl`、`DeliverySeqPersistenceWriter`、`DeliveryNotificationBatchDispatcher` |
| `service/group/` | 群成员查询 + 群发送权限聚合（群状态/成员/禁言/扩散类型） |
| `service/user/` | 用户信息 + 全局 receiveOpt |
| `service/permission/` | 发送权限聚合；会话访问权限唯一provider，按canonical归属和当前群成员事实判定 |
| `service/blacklist/` | 黑名单 |

会话收件箱位于 `com.cheeseocean.im.postbook.postbox`，包内协作者保持 package-private 可见性。群成员命令通过 `ConversationSettingsMutationService` 在现有事务中补建视图。已读与送达水位由各自的 writer 异步持久化。`ReadSeqPersistenceWriterProperties` 在 `config` 包中绑定配置。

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
- **消息同步**：会话维度 seq/range/maxSeq，客户端按会话拉缺口消息；`pullMessagesBySeqRanges` 消费 `postmaster` 提供的 `MessageHistoryQueryService` `SeqRangePage`（`limitPerConversation` 上限 200），透传真实 `coveredEndSeq` 与 `completed` 标志避免稀疏空洞提前终止。`ConversationVisibilityResolver` 为单查、批查、补拉、已读与送达提供唯一的可见水位解析真源：所有会话统一读取会话级 `conv:pubState`（群校验成员 `group_member_epoch` 可见版本区间，冷态或超出可见区间时回源 `MessageHistoryQueryService.findMaxPersistedSeq/Batch`），所有读路径均禁止读取 `ConversationSequenceRepository.getMaxSeq` 预留号段上界，并支持无 `UserConversation` 行的活跃超级群成员。
- sync/pull 复用 `ConversationServiceImpl` 的实时归属与当前群成员过滤结果，避免重复查群成员表，历史脏视图不能获得消息权限；`SUPER_GROUP` 活跃成员即使无持久化 `UserConversation` 行也可正常查水位、补拉与已读。设备送达仅限规范单聊。
- **群已读授权**　群必须存在、状态正常且具有开放成员区间。缺少区间仓储时拒绝推进。
- **未读与已读计算**：未读数统一基于会话级 `conv:pubState`（冷态回源历史 `findMaxPersistedSeq`）按 `max(0, maxSeq - max(readSeq, minSeq))` 计算，不维护个人级 `user_max_seq` / 精确未读 `u` 写扩散，也不发起跨服务 `countUnreadMessages*` 扫描；`/read-snapshots` 与 `/read-snapshots/page` 同时为单聊聚合返回对端最高送达水位 `peerDeliveredSeq`。`ReadStateAsyncEventWriter` 按 `(readerUserId, conversationId)` 以 50ms 微批合并最高 `readSeq` 后经 `dispatchBatch` 尽力在线直推，离线多端通过 `/read-snapshots` 主动同步收敛；`DeliveryNotificationBatchDispatcher` 按 `senderUserId|conversationId` 分片（50ms 微批窗口）合并同会话最高 `deliveredSeq` 后经 `dispatchBatch` 尽力在线直推发件人；`ReadSeqPersistenceWriter` 仅在追平时清零 `UserConversation.unreadCount`。
- **readSeq / deliveredSeq**：Redis 即写 + 存储 write-behind。`uc:s:<userId>:<conversationId>` 单 HASH 仅维护 `r`（`readSeq`）与 `d`（会话级单值 `deliveredSeq`），统一 7 天 TTL。`DeliveryStateServiceImpl.acknowledgeBatch` 与 `ReadStateServiceImpl.acknowledgeBatch` 面向网关微批入口提供领域批量推进：按会话去重批量解析可见水位与群开放成员区间授权（`ConversationVisibilityResolver`），经 `DeliveryStateStore.advanceIfPresentBatch` / `ConversationStateStore.advanceReadSeqIfPresentBatch` 批量推进热态并在冷态按用户分组回源批推进，按输入位置 1:1 返回更新结果。`ReadSeqPersistenceWriter` 与 `DeliverySeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter`（按 userId 分桶聚合最大水位、有界主/回退队列、指数退避重试、单 writer 停机等待上限 5s 匹配 30s 优雅停机窗口），异步落库至 `im_user_conversation_sync_point`（含 `delivered_seq` 列）。DB 是恢复水位，Redis 是即时热状态。默认 15ms 聚批，提交前崩溃可能丢失待写水位。
  正水位的重复 ACK 可补写持久化，同水位可补发在线通知，旧 ACK 不触发旧水位广播。单聊发送者从快照读取 `peerReadSeq` 与 `peerDeliveredSeq`。
- **发送权限聚合**：`MessageSendPermissionServiceImpl` 聚合 `FriendRelationService` / `UserInfoService` / `ConversationService` 本地调用，供 `postoffice` 本地发送管线与 `postmaster` S2S 发送一次性校验；黑名单先短路，避免无谓的接收选项查询。`checkBatch` 面向网关单聊权限微批提供领域批量校验：经 `FriendRelationServiceImpl.isBlockedBatch`（`BlacklistRepository.findBlockedPairs`）批量黑名单短路后，再批量查询接收方全局接收选项（`UserInfoServiceImpl.getReceiveOptionsBatch` / `UserRepository.getGlobalReceiveOptionsBatch`）与会话级接收选项（`ConversationViewCache` / `ConversationServiceImpl.getReceiveOptionsBatch` / `UserConversationRepository.findByKeys`），按输入位置 1:1 返回结果。
- **群扇出接收授权**　`GroupMembershipQueryServiceImpl.checkFanoutReceivePermissions` 每页直接查询群记录，非 NORMAL 拒绝。可信页正版本匹配则复用页成员，否则批查当前成员取交集。发送请求无快照版本字段。
- **群发送权限聚合**：`GroupMessageSendPermissionServiceImpl` 在缓存缺失时查询群元数据并批查发送成员，返回群状态、成员/禁言结论与 groupType；`postoffice` 单 sender 与 `postmaster` 同群批 sender 共用该契约。
- 群发送权限使用 L1（3s + ±20% 抖动）+ single-flight 合并回源 + 30 秒 Redis L2 快照缓存，并缓存不存在群/非成员拒绝结果；发送者 key 含 `membershipVersion`，同群 key 使用共同 hash tag。成员 mutation 精确失效 L1 与 L2 群元数据，旧版本 sender key 自然隔离。
- `GroupMembershipCommandServiceImpl` 强制普通群（`NORMAL_GROUP`）写扩散成员上限（默认 `500`，`cheeseim.business.group.normal-max-members`），建群或加人超限时在同事务内自动升级为读扩散 `SUPER_GROUP`。
- `ConversationSettingsMutationService` 统一承载显式建群/入群事务内建视图（`createGroupConversationsInCurrentTransaction`）、单聊首次建行（`ensureSingleChatConversations`，仅在 `seq == 1` 触发，按 `createIfAbsent`/`createIfAbsentBatch` 幂等建行并仅对新插记录写入一次 `INSERT` 版本日志）及逻辑删除（`deleteConversation` 以 `deleted_seq >= 0` 标记逻辑删除，默认值为 -1，空会话可标记为 0，不物理删除 `im_user_conversation` 行，新消息 `seq > deleted_seq` 自动重现）。不再维护 `conv:view_ready` 状态机与视图补建检查点。
- `ConversationSyncServiceImpl.pullMessagesBySeqRanges` 强制单次上限 50 会话 / 500 条消息，与 `postmaster` 共享 `MessagePullBudget` 执行字节预算与续拉规则，且关闭 `MessageHistoryQueryService` 自动重试（`retries=0`），防止重连风暴与 8MB Dubbo 帧超限。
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
- 通过 Dubbo 被 `postoffice` / `postdesk` / `postman` / `postmaster` 调用。

## 6. 改动评估 checklist

- [ ] 改 `UserConversation` 字段需同步 sync 协议与客户端缓存
- [ ] 禁止修改 `conversationId` 规范前缀形态（`s:/g:/n:/ng:`）
- [ ] 改 sync point 字段需同步 sdks/go 拉取协议
- [ ] 新增 cache 默认 `REMOTE`，验证写后清除时序
- [ ] 改群成员/禁言/群状态写路径时同步失效 `group:send-permission` L1/L2 缓存与递增 `membershipVersion`

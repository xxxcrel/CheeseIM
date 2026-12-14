# business/ARCH.md — 业务域事实快照

> 用户 / 好友 / 黑名单 / 群 / 会话 / 同步点。缓存统一经 common-core `CacheStore`。核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)。

## 1. 子包

| 包 | 职责 |
| --- | --- |
| `service/friend/` | 好友关系 + 申请 + 实时通知 |
| `service/conversation/` | 会话门面（`ConversationServiceImpl`）+ 内部职责协作者（`ConversationViewCache` 视图查询与失效、`ConversationVersionSyncCoordinator` 版本同步、`ConversationSettingsMutationService` 创建与配置写路径、`ConversationControlEventPublisher` 已读/送达控制事件派发）+ `ConversationSyncServiceImpl`/`ReadStateServiceImpl`/`DeliveryStateServiceImpl` |
| `service/group/` | 群成员查询 + 群发送权限聚合（群状态/成员/禁言/扩散类型） |
| `service/user/` | 用户信息 + 全局 receiveOpt |
| `service/permission/` | 发送权限聚合；会话访问权限唯一provider，按canonical归属和当前群成员事实判定 |
| `service/blacklist/` | 黑名单 |

## 2. 数据模型事实

### 2.1 会话三件套

| 实体 | _id | 用途 |
| --- | --- | --- |
| `UserConversation` | `{ownerUserId}:{conversationId}` | 用户私有会话视图（置顶/免打扰/未读）|
| `ConversationSequence` | `{conversationId}` | 全局会话 seq 锚点 |
| `ConversationVersionLog` | `{owner}:{versionId}:{version}` | 用户会话列表变更日志，唯一索引 `(ownerUserId, versionId, version)`，可选 `idempotencyKey` 部分唯一索引 `(ownerUserId, idempotencyKey)` |
| `ConversationVersionCursor` | `{ownerUserId}` | Mongo `$inc` 原子分配会话同步版本并保留 `(versionId, latestVersion, updatedAt)` 锚点，不随日志 TTL 清理 |

`ConversationVersionLog.createdAt` 已声明 30 天 TTL（JDBC 清理默认保留 30 天）。版本由独立 cursor 文档原子分配；增量同步以 cursor 锚点（含 epoch/latestVersion）校验窗口，检查连续版本前缀、晚提交宽限期（5s）、客户端超前/负版本与最新态 `idHash`，不满足连续窗口或全部日志过期时回退全量。`UserConversationRepository.findAll` 强制上限 5000 条防止极端账号无界装载。

### 2.2 好友/黑名单

- 好友关系**双向写扩散**：`acceptFriendRequest` 写 `left` 和 `right` 两条（`FriendRelationServiceImpl.java:179`）
- 好友申请状态与双向好友关系在 cluster 模式下通过 `PersistenceTransactionExecutor` 原子提交；通知和缓存失效在提交后执行。all-in-one 单机 Mongo 默认关闭事务，由 `cheeseim.mongo.transactions-enabled` 统一控制（`common.yml`/`application-all.yml` 默认 `false`，`application-cluster.yml` 默认 `true`）。
- 黑名单单向：`{ownerUserId}:{blockUserId}`

### 2.3 群

- `Group.groupType`：`NORMAL_GROUP(2)` 写扩散 / `SUPER_GROUP(3)` 读扩散
- 群成员 `GroupMember._id = {groupId}:{userId}`，角色 owner/admin/member
- 群成员关系写入统一走 `GroupMembershipCommandService`：cluster profile 在一个 Mongo 事务内更新
  当前成员、`group_member_epoch` 与 `Group.membershipVersion`；存量群首次使用前建立版本 1 基线
- 禁言 `muteEndTime`，`isMuted()` 即时计算

## 3. 同步模型

要点：

- **会话元数据同步**：服务端维护 `ownerUserId` 维度的 `ConversationVersionCursor` 锚点与 `ConversationVersionLog`，客户端按 `(versionId, version, idHash)` 增量同步；单次增量超过 200 条、日志窗口截断或客户端版本超前/不合法时回退全量；未提交尾洞在宽限期（5s）内截断安全水位避免漏读，超宽限期回退全量。
- **消息同步**：会话维度 seq/range/maxSeq，客户端按会话拉缺口消息；`pullMessagesBySeqRanges` 消费 `postmaster` 提供的 `MessageHistoryQueryService` `SeqRangePage`（`limitPerConversation` 上限 200），透传真实 `coveredEndSeq` 与 `completed` 标志避免稀疏空洞提前终止。`ConversationSeqResolver` 统一提供 4 层 `maxSeq`/`readSeq` 回退解析（Redis → syncPoint → 全局水位/历史）。
- sync/pull 复用 `ConversationServiceImpl` 的实时归属与当前群成员过滤结果，避免重复查群成员表，历史脏视图不能获得消息权限。
- **精确未读与已读**：`getConversationReadSnapshots` 优先读取热未读（含精确值 `0`）；热未读缺失且 `maxSeq > readSeq` 时将最多 20 个冷会话合并为单次 `MessageHistoryQueryService.countUnreadMessagesBatch` RPC 按历史精确回算，并经 CAS `warmUnreadState` 回填。`ReadStateServiceImpl.acknowledge` 仅对单聊部分已读按历史精确回算未读，群聊部分已读跳过历史扫描防止活跃大群打穿历史库；在线已读通知成功后经 `ControlEventDeliveredBatchWriter` 异步合批标记 `DELIVERED`；`DeliveryNotificationBatchDispatcher` 按 `senderUserId|conversationId` 分片打散热点并合并走 `dispatchBatch`（outbox 写失败上抛由 writer 退避重试，不吞错）；`ReadSeqPersistenceWriter` 仅在追平时清零 `UserConversation.unreadCount`。
- **readSeq / deliveredSeq**：Redis 即写 + 存储 write-behind。`ReadSeqPersistenceWriter` 与 `DeliverySeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter`（按 userId 分桶聚合最大水位、有界主/回退队列、指数退避重试、单 writer 停机等待上限 5s 匹配 30s 优雅停机窗口）。DB 是恢复水位，Redis 是即时热状态。
  已读 ACK 在热水位推进或同水位重试（`requestedReadSeq >= readSeq`）时，以稳定幂等键 `read:{user}:{conv}:{seq}` 补齐 `ConversationVersionLog` 与控制事件 outbox；outbox 已 `DELIVERED` 时跳过在线通知，在线投递失败保持 `PENDING` 由补偿调度器与 `/control-events` 游标恢复。
- **发送权限聚合**：`MessageSendPermissionServiceImpl` 聚合 `FriendRelationService` / `UserInfoService` / `ConversationService` 本地调用，供 `postoffice` 本地发送管线与 `postmaster` S2S 发送一次性校验；黑名单先短路，避免无谓的接收选项查询。
- **群发送权限聚合**：`GroupMessageSendPermissionServiceImpl` 一次群点查 + 一次 sender 批量成员查询，返回群状态、成员/禁言结论与 groupType；`postoffice` 单 sender 与 `postmaster` 同群批 sender 共用该契约。
- 群发送权限使用 L1（3s + ±20% 抖动）+ single-flight 合并回源 + 30 秒 Redis L2 快照缓存，并缓存不存在群/非成员拒绝结果；发送者 key 含 `membershipVersion`，同群 key 使用共同 hash tag。成员 mutation 精确失效 L1 与 L2 群元数据，旧版本 sender key 自然隔离。
- `GroupMembershipCommandServiceImpl` 强制普通群（`NORMAL_GROUP`）写扩散成员上限（默认 `500`，`cheeseim.business.group.normal-max-members`），建群或加人超限时在同事务内自动升级为读扩散 `SUPER_GROUP`。
- `ConversationSettingsMutationService.createGroupChatConversations` 经 `UserConversationRepository.createIfAbsentBatch` 批量建会话并调用 `ConversationVersionLogRepository.appendBatch` 批量推进版本日志，消除 500 人建群 O(N) 串行事务往返。
- `ConversationSyncServiceImpl.pullMessagesBySeqRanges` 强制单次上限 50 会话 / 1000 条消息且关闭 `MessageHistoryQueryService` 自动重试（`retries=0`），防止重连风暴与 8MB Dubbo 帧超限；`ReadStateServiceImpl` 的在线已读控制事件保留期收敛为 7 天。
- 会话当前态按 owner 存在 `conversation`；conversation 维度的非默认投递偏好单独写入 `conversation_delivery_preference`，离线推送禁止回退扫描 owner 当前态集合。
- `ConversationPermissionServiceImpl` 在 `business` 导出：`s:` 必须是规范参与者，`n:` 只归收件人，`g:`/`ng:` 要求当前群成员；不缓存正授权，群仓储失败拒绝。当前契约不定义入群前历史窗口。
- `setConversations` 只更新已有且当前授权的视图，任何副作用前整体预检 owner/type/target/receiveOpt，不创建视图。详情、列表/IDs/置顶/免打扰、hash 和全量/增量 sync 均实时过滤；返回副本按 canonical ID 还原 type/target 字段。消息 sync 仅在已授权后回退全局水位，不在授权前以此推导可见性。

## 4. 事务与缓存规范

- 业务模块禁止使用 `@Transactional` 或依赖 `org.springframework.transaction.*`（由 `verifyBusinessStorageArchitectureBoundary` 门禁强制）；所有多集合原子写统一经 `PersistenceTransactionExecutor.execute(...)` 执行，单机关闭事务时不创建 `MongoTransactionManager` 或 Mongo session。
- 业务服务只通过 common-core `CacheStore` 创建带固定 key 前缀、值类型和 TTL 的 `CacheRegion`；不得直接注入 Redis 客户端。
- 缓存一律使用 Redis JSON，读取类型显式声明，不使用 Java 序列化或 DefaultTyping；群权限与好友热点短 TTL 本地缓存统一复用 `common-core` `BoundedLocalCache`。
- 提交后缓存失效统一经 `PostCommitCacheInvalidator` 按区域隔离执行：单个区域失效异常不阻断其余区域，失败 key 按 `(region, key)` 合并入有界指数退避重试队列并上报 Micrometer 指标，不向上抛出异常也不回滚已提交业务。
- 用户资料/接收选项 TTL 为 5 分钟，好友关系为 10 分钟，会话视图为 12 小时；缓存未命中可接受，不做旧 key 双写。

## 5. 索引

- `UserConversationDoc`：`{ownerUserId:1, conversationId:1} unique`、`{ownerUserId:1, updatedAt:-1}`、`{ownerUserId:1, pinned:-1, updatedAt:-1}`（声明在 `@CompoundIndexes`）
- `UserConversationSyncPointDoc`：`{userId:1, conversationId:1} unique`
- `GroupMemberDoc`：`{groupId:1, userId:1} unique`、`{userId:1, groupId:1}`（支撑 `findInGroups` 覆盖查）
- `FriendshipDoc`：`{ownerUserId:1, friendUserId:1} unique` + 单字段索引

仓库已有 `distro/mongo/enable-im-sharding.js`，包含 `conversation` 与反向投递偏好等集合的分片迁移脚本（单机分片集已完成 `explain` 验证，生产集群部署前需显式执行）。

## 6. 边界

- business **不持有消息历史**（在 postmaster 落 Mongo），**不操作连接**（在 postoffice）
- 通过 Dubbo 被 postoffice/api-server/postbox/postmaster 调用
- 不下沉 HTTP DTO（DTO 只在 api-server）

## 7. 改动评估 checklist

- [ ] 改 `UserConversation` 字段需同步 sync 协议与客户端缓存
- [ ] 改 conversationId 形态会破坏所有 Mongo 文档 _id，禁止
- [ ] 改 sync point 字段需同步 sdks/go 拉取协议
- [ ] 新增 cache 默认 `REMOTE`，验证写后清除时序
- [ ] 改群成员/禁言/群状态写路径时同步失效 `group:send-permission` L1/L2 缓存与递增 `membershipVersion`

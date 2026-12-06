# business/ARCH.md — 业务域事实快照

> 用户 / 好友 / 黑名单 / 群 / 会话 / 同步点。缓存统一经 common-core `CacheStore`。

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

`ConversationVersionLog.createdAt` 已声明 180 天 TTL。版本由独立 cursor 文档原子分配；增量同步以 cursor 锚点（含 epoch/latestVersion）校验窗口，检查连续版本前缀、晚提交宽限期（5s）、客户端超前/负版本与最新态 `idHash`，不满足连续窗口或全部日志过期时回退全量。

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
- **消息同步**：会话维度 seq/range/maxSeq，客户端按会话拉缺口消息；`pullMessagesBySeqRanges` 消费 postbox `SeqRangePage`（`limitPerConversation` 上限 200），透传真实 `coveredEndSeq` 与 `completed` 标志避免稀疏空洞提前终止。`ConversationSeqResolver` 统一提供 4 层 `maxSeq`/`readSeq` 回退解析（Redis → syncPoint → 全局水位/历史）。
- sync/pull 复用 `ConversationServiceImpl` 的实时归属与当前群成员过滤结果，避免重复查群成员表，历史脏视图不能获得消息权限。
- **精确未读与已读（R08）**：`getConversationReadSnapshots` 优先读取热未读（含精确值 `0`）；热未读缺失且 `maxSeq > readSeq` 时调用 `MessageHistoryQueryService.countUnreadMessages` 按历史精确回算，并经 CAS `warmUnreadState` 回填（并发水位前进时放弃回填），不再使用 `maxSeq - readSeq` 近似。`ReadStateServiceImpl.acknowledge` 在部分已读时按历史计算剩余精确未读写入热状态，历史查询短时不可用或并发 `maxSeq` 推进时主动失效热未读键而不阻塞 `readSeq` 单调推进；`ReadSeqPersistenceWriter` 仅在追平时清零 `UserConversation.unreadCount`。
- **readSeq / deliveredSeq**：Redis 即写 + Mongo write-behind。`ReadSeqPersistenceWriter` 与 `DeliverySeqPersistenceWriter` 统一基于 `ShardedAsyncBatchWriter`（按 userId 分桶聚合最大水位、有界主/回退队列、指数退避重试、停机先等待当前批次最多 30 秒再 drain 剩余队列，并上报 queued/inflight depth 与动态 oldest age）。Mongo 是恢复水位，Redis 是即时热状态。
  已读 ACK 在热水位推进或同水位重试（`requestedReadSeq >= readSeq`）时，以稳定幂等键 `read:{user}:{conv}:{seq}` 补齐 `ConversationVersionLog` 与控制事件 outbox；outbox 已 `DELIVERED` 时跳过在线通知，在线投递失败保持 `PENDING` 由补偿调度器与 `/control-events` 游标恢复。
- **发送权限聚合**：`MessageSendPermissionServiceImpl` 聚合 `FriendRelationService` / `UserInfoService` / `ConversationService` 本地调用，让 postbox 发送热路径从三次 Dubbo 收敛为一次；黑名单先短路，避免无谓的接收选项查询。
- **群发送权限聚合**：`GroupMessageSendPermissionServiceImpl` 一次群点查 + 一次 sender 批量成员查询，返回群状态、成员/禁言结论与 groupType；postbox 单 sender、postmaster 同群批 sender 共用该契约。
- 群发送权限使用 2 秒 Redis 快照缓存，并缓存不存在群/非成员拒绝结果；发送者 key 含
  membershipVersion，同群 key 使用共同 hash tag。成员 mutation 精确失效群元数据，旧版本 sender key 自然隔离。
- 会话当前态按 owner 存在 `conversation`；conversation 维度的非默认投递偏好单独写入
  `conversation_delivery_preference`。离线推送禁止回退扫描 owner 当前态集合。
- `ConversationPermissionServiceImpl` 在business导出：s:必须是规范参与者，n:只归收件人，g:/ng:要求当前群成员；
  不缓存正授权，群仓储失败拒绝。当前契约不定义入群前历史窗口。
- `setConversations` 只更新已有且当前授权的视图，任何副作用前整体预检owner/type/target/receiveOpt；
  不能创建视图。详情、列表/IDs/置顶/免打扰、hash和全量/增量sync均实时过滤，包括缓存残留的伪视图/退出群视图。
  旧type/target矛盾字段在返回副本中按canonical ID还原，避免已读/送达通知误发第三方。
  消息sync仍可在已授权后回退全局水位，不能在授权前以此推导可见性。

## 4. 事务与缓存规范

- 业务模块禁止使用 `@Transactional` 或依赖 `org.springframework.transaction.*`（由 `verifyBusinessStorageArchitectureBoundary` 门禁强制）；所有多集合原子写统一经 `PersistenceTransactionExecutor.execute(...)` 执行，单机关闭事务时不创建 `MongoTransactionManager` 或 Mongo session。
- 业务服务只通过 common-core `CacheStore` 创建带固定 key 前缀、值类型和 TTL 的 `CacheRegion`；不得直接注入 Redis 客户端。
- 缓存一律使用 Redis JSON，读取类型显式声明；不使用 Java 序列化、DefaultTyping 或本地 L1。
- 提交后缓存失效统一经 `PostCommitCacheInvalidator` 按区域隔离执行：单个区域失效异常不阻断其余区域，失败 key 按 `(region, key)` 合并入有界指数退避重试队列并上报 Micrometer 指标，不向上抛出异常也不回滚已提交业务。
- 用户资料/接收选项 TTL 为 5 分钟，好友关系为 10 分钟，会话视图为 12 小时；缓存未命中可接受，不做旧 key 双写。

## 5. 索引

- `UserConversationDoc`：`{ownerUserId:1, conversationId:1} unique`、`{ownerUserId:1, updatedAt:-1}`、`{ownerUserId:1, pinned:-1, updatedAt:-1}`（声明在 `@CompoundIndexes`）
- `UserConversationSyncPointDoc`：`{userId:1, conversationId:1} unique`
- `FriendshipDoc`：`{ownerUserId:1, friendUserId:1} unique` + 单字段索引

仓库已有 `distro/mongo/enable-im-sharding.js`，包含 conversation 与反向投递偏好等集合的迁移。
脚本存在不表示生产集群已经执行，真实 mongos 验收仍待完成。

## 6. 已知缺陷

| 缺陷 | 位置 | 修复项 |
| --- | --- | --- |
| ~~`acceptFriendRequest` 非事务~~ | `FriendRelationServiceImpl.java:179` | **已修复 2026-07-13**：cluster 模式使用 `PersistenceTransactionExecutor`，提交后再通知和失效缓存 |
| ~~version 分配非原子、TTL 后游标未失效~~ | `ConversationVersionLogRepositoryImpl` / `syncConversations` | **已修复 2026-09-07 / 2026-12**：独立原子 cursor 锚点 + 连续前缀/晚提交宽限/idHash 校验 + 幂等追加 |
| ~~`ReadSeqPersistenceWriter` 单线程~~ | ~~`ReadSeqPersistenceWriter.java:31`~~ | **已修复 2026-07-09**：按 userId hash 分桶多线程 drain |
| 反向投递偏好已独立存储 | `conversation_delivery_preference` | 不再扫描 owner 会话集合；需执行迁移 |

## 7. 边界

- business **不持有消息历史**（在 postmaster 落 Mongo），**不操作连接**（在 postoffice）
- 通过 Dubbo 被 postoffice/api-server/postbox/postmaster 调用
- 不下沉 HTTP DTO（DTO 只在 api-server）

## 8. 改动评估 checklist

- [ ] 改 `UserConversation` 字段需同步 sync 协议与客户端缓存
- [ ] 改 conversationId 形态会破坏所有 Mongo 文档 _id，禁止
- [ ] 改 sync point 字段需同步 sdks/go 拉取协议
- [ ] 新增 cache 默认 `REMOTE`，验证写后清除时序
- [ ] 改群成员/禁言/群状态写路径时同步失效 `group:send-permission`，在此之前不得放大 2 秒 TTL

# postmaster/ARCH.md — 消息编排核心事实快照

> 历史事务内原子定序与持久化 + 历史只读查询 + S2S `MessageSender` 导出 + delivery/group-fanout 编排 + 策略引擎。
> 核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)，全景架构见 [ASSESSMENT.md](../../docs/architecture/ASSESSMENT.md)。
> 独立进程入口为 `PostMaster`（加载 `application-postmaster.yml`，唯一导入 `modules/postmaster.yml`），Dubbo application 名为 `cheese-im-postmaster`（20881）；稳定队列 group 为 `postmaster-ingress` 与 `postmaster-group-fanout`。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `IngressEventListener` | `listener/IngressEventListener.java` | 消费 ingress topic，批处理 `batchSize=500, groupByKey=false`，协同 `IngressInboxCoordinator`、`ConversationViewReadyCoordinator`、`IngressHotStateUpdater` 与 `IngressPostCommitFanoutCoordinator` 完成批量 claim、群权限聚合、迭代式冲突恢复与事务定序落盘（`runPostCommitPipeline` 后置投递） |
| `IngressInboxCoordinator` | `listener/IngressInboxCoordinator.java` | 收口 ingress inbox 批量 claim、冲突前缀保留/尾项释放、活跃租约等待重入与异常安全释放 |
| `ConversationViewReadyCoordinator` | `listener/ConversationViewReadyCoordinator.java` | 统一单聊批量与普通群 `conv:view_ready` 探针占位（`P:*`）、`DEL:*` 并发删除防护与 CAS 写回 |
| `IngressHotStateUpdater` | `listener/IngressHotStateUpdater.java` | 收口历史提交后的热未读增量、`UserMaxSeqPersistenceWriter` 异步落库触发与群发布进度推进 |
| `MessageHistoryQueryServiceImpl` / `MessagePreviewResolver` | `history/` | 基于同一历史读视图 `findCommittedMaxSeq` 钳制分页上界，提供历史消息查询、附件鉴权、有界 seq-range 补拉与单会话/批量（上限 50 会话）精确未读计数（导出 `@DubboService MessageHistoryQueryService`，与历史写同源） |
| `MessageSenderImpl` | `service/MessageSenderImpl.java` | 基于 `MessageSendPipeline.forDurableRecovery` 导出 `@DubboService MessageSender`，承接 `postdesk` S2S 代发与 `NotificationSender` 系统通知（支持远期持久映射恢复） |
| `DefaultMessagePolicyEngine` | `service/DefaultMessagePolicyEngine.java` | 仅输出实际消费的 `persistHistory`/`notification`/`sendDelivery` |
| `GroupFanoutPlanner` | `service/GroupFanoutPlanner.java` | 群扩散规划器：成员切片 + delivery key 生成（`g:{groupId}:{memberId}`） |
| `SuperGroupSeqNudgeService` | `service/SuperGroupSeqNudgeService.java` | 超级群按群合并待提示最高序号与成员版本、按窗口受控续跑余页的轻量在线 seq 提示服务（单条消息静默后自动受控续跑至尾部成员，提示丢失或节点重启由会话主动水位同步兜底） |
| `UserMaxSeqPersistenceWriter` | `service/UserMaxSeqPersistenceWriter.java` | 用户 maxSeq 异步批量写主存储（按 userId 分桶多线程 drain + 单桶聚合最大水位，workerCount/queueCapacity 可配） |
| `MessageMutationServiceImpl` | `mutation/MessageMutationServiceImpl.java` | 按 serverMsgId 点查原消息，校验发送者/会话/两分钟窗口，幂等 upsert `message_mutation(REVOKED)`；撤回控制事件保留 7 天并经 `appendPartitioned -> appendBatch` 单次批写、`invalidateUnreadBatch` 批删热未读与 `dispatchBatch` 合并在线通知（>16 人大群异步派发）；按 `createdAt + mutationId` 复合游标提供离线增量同步并校验会话成员权限 |

## 2. Ingress 处理流程（`IngressEventListener.handle`）

1. 生产 ingress 按 `ConversationIdUtil.buildIngressPartitionKey` 路由规范持久身份（`s:`/`g:`/`n:`/`ng:`，瞬态消息不可构规范键时回退 `buildQueueKey`），`IngressEventListener` 声明 `groupByKey=false` 整批接收；入口即为每条消息绑定原始业务下标，经过 `null` 过滤与按 `serverMsgId` 单遍去重（保留首次原始位置与来自 `ProtoQueueMessage.payloadFingerprint` 或 `MessageSendFingerprint.compute` 的业务指纹）后仍保留原业务位置；
2. 以稳定 `serverMsgId` 批量 claim ingress inbox：已完成消息跳过、冲突消息定位首次原始位置并释放冲突项及之后的已获租约（尾项释放失败仅兜底释放前序未释放租约并防异常自抑制）、冲突前序存在活跃租约时等待其恢复后再决策；已获租约键以 `LinkedHashSet` 按 O(n) 维护待释放集合；
3. 群消息按 `(groupId, unique senderIds)` 一次防御性权限查询（移除消费侧独立未失效正授权缓存，统一由 `postbook` 权威版本化缓存裁决，禁止不同版本 `Math.max` 混用）；被现行权限拒绝但批查 `findMappingsByClientIdentities` 命中同指纹已提交映射的重放标记 `replayOnly` 继续恢复原快照与原版本（未命中或指纹冲突仍按拒绝/冲突定位最早原始下标）；若权限拒绝早于后续冲突，收敛到更早原始位置并释放其后租约；
4. `DefaultMessagePolicyEngine.decide` 输出每条消息的策略位，逐条计算 canonical conversationId：普通 PRIVATE → `s:`，纯 NOTIFICATION → 接收方 `n:`；notification flag 的 PRIVATE → 接收方 `n:`，GROUP → `ng:`，普通 GROUP → `g:`；
5. 对需持久化消息构造 `HistoryCommitInput(originalIndex, canonicalConversationId, payloadFingerprint, message, candidateMembershipVersion, replayOnly)` 批量调用 `MessageHistoryRepository.commitBatch`：在历史库本地事务内核对映射，`replayOnly` 仅允许恢复已有映射，缺失按原下标确定性拒绝；普通写入按会话升序锁定序列表并由无状态 `ConversationSeqAllocator` 依据已提交上界批量分号，原子提交消息历史、附件元数据与映射（重放恢复原 `serverMsgId`、时间、`seq` 与首次 `membershipVersion`，不得覆盖旧版本）；首次群消息必须有正数候选版本；若抛出 `HistoryIdentityConflictException(originalIndex)`，按原始下标先完成健康前缀再隔离冲突项并释放后缀；
6. 事务提交成功后才维护会话视图（严格先于热水位暴露与投递），再更新会话/用户热状态并发布 delivery 或群 fanout 任务；事务或建会话失败时不暴露未完成消息水位或在线投递；
7. 会话视图维护与 `seq == 1` 解耦：经 `ConversationStateStore` 批查 `conv:view_ready:{conversationId}` 令牌（默认独立 TTL 600s），热单聊命中 `R`、普通群命中当前版本 `R:<membershipVersion>` 时零 Dubbo RPC 跳过；未就绪单聊在冷未命中时先原子占位短 TTL 探针 `P:<uuid>`（防删除令牌淘汰后的 `null -> R` ABA），再合并单次批量 `ConversationService.ensureSingleChatConversations`（强制 `triggerSeq > 0`，按 `max(deletedSeq, minSeq)` 阻断旧重放），确认后仅在未观测 `DEL:*` 时按期望令牌 CAS 写入 `R`；未就绪普通群（`g:` 与 `ng:` 独立计态）在 `GroupFanoutEvent` 携带 `createConversation=true` 交由 fanout worker 自首页起全页确认后 CAS 写入 `R:<membershipVersion>`（Lua 阻断 `DEL:*` 与低版本覆盖高版本，分页断点续跑禁止标就绪）；`SUPER_GROUP`、`NOTIFICATION`（`n:`）与瞬时消息不触发视图创建；热单聊极短 TOCTOU 窗口下若被删侧漏建视图且此后无新消息，由客户端重连 `syncConversations` 依据持久 `sync_point.max_seq > deleted_seq` 自愈；
8. delivery 发布分两路（经 `QueueAdapter.sendBatch`），持久化群 fanout 任务按 `(canonicalConversationId, committedMembershipVersion)` 拆分并携带本执行段规范身份（`g:` 或 `ng:`），保留 `g:{groupId}` fanout key 和 `g:{groupId}:{memberId}` delivery key：
   - 群聊（`ChatType.GROUP`）根据权限聚合返回的 `GroupTypeEnum` 选择
     - `NORMAL_GROUP`：ingress 只发布按 groupId 分区的 `GROUP_FANOUT` 紧凑任务；独立 worker 按消息原 `membershipVersion` 枚举成员并取现行授权交集、创建首会话、切片并调用 `MessageProducer.publishForTargets`（**写扩散**）
     - `SUPER_GROUP`：不走 `DELIVERY` 写扩散，仅持久化（**读扩散**），辅以 `SuperGroupSeqNudgeService` 按群节流与游标轮转在线推送轻量 `SEQ_NUDGE`，客户端按 seq 拉取
     - 群不存在、新发权限拒绝或 Dubbo 异常：防御性权限检查失败，不放行
   - 非群聊（单聊/通知）聚合为 `MessageProducer.publishBatch`，同 key 顺序不变
9. 每个执行段的 DELIVERY/GROUP_FANOUT 全部取得发布 ACK 后完成该段 inbox；瞬时/关闭投递的段按其实际副作用完成，`null` 项在 claim 前过滤。结构校验失败、批内/历史冲突与新发群权限拒绝统一收口到同一确定性失败出口：更早原始位置的确定性错误优先，只有该位置之前的全部记录均已完成副作用与 inbox、确认幂等 `COMPLETED` 或按规则忽略后，才对外抛出 `BatchMessageProcessingException.nonRetryable(originalIndex, ...)`；任意前序发布、存储、权限 RPC 或活跃租约等待失败均释放未完成租约（按当前 `ownerToken` 释放）并按系统异常上抛，不产生可提交索引；清理异常以 suppressed 保留，原失败继续上抛。

Redis 实现按单消息单 key Lua 原子迁移，并使用 pipeline 合并批量网络往返。进程在历史提交后、inbox 完成前崩溃时重放 `commitBatch` 直接命中原映射并恢复快照与原版本，不分配第二个 seq；postoffice delivery dedup 负责承受下游重复投递。

用户热状态推进采用 seq 感知原子更新（传入 `minBatchSeq` 与排除自身和 `needUnreadCount=false` 后的收件 `unreadSeqs`）：Redis Lua 仅统计 `seq > currentMaxSeq` 的新收件消息以抵御整批或部分批重放；冷缓存下仅在 `minBatchSeq == 1` 时初始化未读键，否则保持未读键缺失交由历史精确回算。撤回成功后主动失效非发送方目标的热未读缓存。`UserMaxSeqPersistenceWriter` 基于 `ShardedAsyncBatchWriter` 按用户分片聚合最大水位，再通过 `UserConversationSyncPointRepository.updateMaxSeqBatch` 执行单调批量 upsert（`GREATEST` / `$max`），保证多副本与 fallback 乱序不回退水位。writer 上报 queued/inflight depth 与动态 oldest age；单 writer 停机等待上限 5 秒（匹配 K8s 30 秒优雅停机窗口）再 drain 剩余队列，超时/最终失败进入固定结果指标。

## 3. seq 分配（历史事务内无状态计算）

无状态计算器 `ConversationSeqAllocator`（common-core）在 `MessageHistoryRepository.commitBatch` 本地事务内依据已锁定的序列表上界分配连续区间与批内去重序号；不再使用 `ConversationSeqService` 或 Redis 号段预留。

## 4. 消息历史持久化与查询

- **原子提交与一致读视图**：`IngressEventListener` 调用 `MessageHistoryRepository.commitBatch` 在同一历史库事务内完成锁行、分号、消息槽位、附件元数据与带 `payloadFingerprint` 的映射提交，并经 `runPostCommitPipeline` 按提交结果推进 `conv:pubState` 与 `conv:maxSeq`。`HistoryQueryService.pullMessagesPageBySeqRange` 直接读取同一历史库 `findCommittedMaxSeq` 作为可靠读视图上界钳制 `endSeq`（超前时 `completed=false`），与 `postbook` 共享 `MessagePullBudget` 执行拉取字节预算与续拉裁剪，不再依赖异步 `HISTORY` 队列、`durableSeq`、`pendingHistory` 或 `HISTORY_GAP_REPAIRED`；查询接口统一应用 `max(minSeq, deletedSeq)` 与 `visibleVersionRanges` 过滤（空集合 fail-closed）及撤回覆盖。
- **附件元数据**：`ContentType.hasAttachment()`（IMAGE/VOICE/VIDEO/FILE）的消息，在 `commitBatch` 事务内提取 `attachmentId` 后批量幂等写入附件元数据；`HistoryQueryService` 按 `attachmentId` 点查并校验会话权限。
- **存储扩展边界**：`postmaster` 只依赖 `MessageHistoryRepository` 的纯 `MessageSlot` 分页契约与 model，不绑定物理布局。PostgreSQL 主实现（`storage-jdbc` + `storage-postgres`）采用按行存储与 32 路 HASH 分区 / Citus 共置分布，MySQL / MongoDB 扩展适配器通过 `cheeseim.storage.type` 条件切换（见 [STORAGE.md](../../docs/architecture/STORAGE.md)）。

## 5. 群扩散

- `GroupFanoutPlanner.partition(memberIds)` 把成员按 `cheeseim.delivery.group-fanout.batch-size`（默认 200）切片
- ingress 按默认 50 条 / 512 KiB 估算拆分 job，并在发布前执行 768 KiB 实际 wire hard limit
- `GroupFanoutPlanner.deliveryKey(groupId, memberId)` 产出 `g:{groupId}:{memberId}` 形式 partition key，保证同成员在同一群内消息落同一 Kafka 分区、按序投递
- `IngressEventListener` 对 NORMAL_GROUP 发布 `GroupFanoutEvent`，不再查询成员或执行 O(N) 水位更新
- 普通群/群通知分别发布同质的 `g:`/`ng:` 任务，history、seq allocator、fanout worker 会话创建和成员水位均使用对应 canonical 身份；fanout topic/key/JSON shape 与下游 Protobuf 不变
- `GroupFanoutEventListener` 按事件携带的 `membershipVersion` 从 `group_member_epoch` 做 `(joinedVersion,userId,epochId)` keyset 分页，并对 `(groupId, membershipVersion, cursor, pageSize)` 不可变成员页快照提供进程内短 TTL 缓存；成员列表再与现行权限检查结果取交集，避免旧版本已退群成员或越权对象收到新推流；携带 `createConversation=true` 时冷未命中先占位 `P:<uuid>`，按成员页调用 `ConversationService.ensureGroupChatConversations(groupId, conversationId, members, maxSeq)` 幂等补建缺失视图，仅在自首页起全部成员页完成（分页断点续跑除外）且无抑制缺失侧时 CAS 标记 `conv:view_ready = R:<membershipVersion>`；`MessageProducer.publishForTargets` 跨消息合并成员切片按 1000 条有界批次提交 `DELIVERY` 队列，减少 broker 阻塞次数。
- SUPER_GROUP 不发布 fanout job，仅持久化
- `GroupFanoutPlanner.fanoutKey(groupId)` 保证同群任务有序；worker concurrency 可独立配置
- `MessageProducer.publishForTargets` 通过 protobuf builder 替换 `receiverId`，按成员切片批量发送，避免 Java 侧深拷贝 `Message`；群任务 JSON 及 INGRESS/DELIVERY 内部队列载荷保留 `gatewayRecvAtMs`，INGRESS/DELIVERY 使用类型化 ProtoQueueMessage，ingress 指纹使用原协议映射。
- postman `DeliveryEventListener` 消费 ProtoQueueMessage 载荷；写扩散后的消息已带成员 `receiverId`，直接按 receiverId 投递
- ingress 同步链路不再调用 `loadGroupMembers`；成员枚举故障只阻塞 fanout topic，不阻塞单聊 ingress
- 超过一页的群使用 `group_fanout_job` lease + generation fencing 保存三元页游标，broker ACK 后 checkpoint；
  小群不落 job 状态，重试最多重放默认 200 人的一页

## 6. 控制事件边界

typed `CHAT_READ` 是唯一已读入口，统一由 postbook 的 `ReadStateService` 处理。`CHAT_REVOKE` 由本模块的 `MessageMutationService` 处理，已读与撤回以业务稳定 ID（read 高水位 / mutationId）追加 `conversation_control_event`，repository 再生成确定性分片 ID 并幂等 upsert；中途失败重入只补缺失分片，供 postman 补偿和客户端 cursor 补齐。`CHAT_TYPING` 是纯瞬时在线信号：`TypingStateServiceImpl` 校验会话成员后，通过 Redis `SET NX EX` 按 sender + conversation 做 3-5 秒原子节流/TTL，只尽力通知在线目标，不写持久化 outbox、message history、ingress 或 seq。普通群成员数默认上限 100（可配置），超级群禁用输入中广播。

## 7. 边界

- `MessageRouteDecision` 表达 ingress 消费的路由位（`needHistory`/`needOnlinePush`/`notification`）；`needUnreadCount` 由 `postmaster` 热未读与历史存储层（`storage-jdbc` / 扩展适配器）冷重算执行；`needOfflinePush` 由 `common-core` 发送管线覆写、`postman` 门控 `OFFLINE_PUSH` 并由 `postbox` 执行离线推送。
- 客户端 `CHAT_SEND` 传入的 `options` 在网关置空，网关不透传客户端自定义策略位。

- postmaster 不接客户端，不直接做在线投递（在线投递在 postman + postoffice）
- postmaster 通过 Dubbo 调用 `postbook` 的 `ConversationService`（创建会话、查询）
- 同步链路 `IngressEventListener` 仅对未就绪单聊按会话合并后发起 1 次批量 `ensureSingleChatConversations` Dubbo（热会话零 RPC），禁止逐消息或新增额外同步 RPC

## 8. 改动评估 checklist

- [ ] 改 ingress inbox TTL/租约需同时评估 Kafka retention、`max.poll.interval.ms` 与最长群扩散耗时
- [ ] inbox 必须在全部下游 broker ACK 后完成；不得在历史事务提交或投递发布前提前完成
- [ ] 新增策略决策必须同时具备实际消费分支与行为验证；不要仅复制协议字段
- [ ] 改 history 批量或分块参数需同步评估历史库锁持有时间与查询扫描上限
- [ ] 群扩散改动必须保证成员 receiverId、稳定 delivery key 与下游 ProtoQueueMessage 载荷一致

## 9. 核心一致性测试覆盖

`listener/IngressCanonicalBatchTest.java`、`IngressCrossConversationBatchTest.java`、`IngressDurabilityAndUnreadTest.java`、`IngressP001AcceptanceTest.java`、`IngressP002ConversationCreationTest.java`、`P002GroupAndDeleteIndependentAuditTest.java`、`P002Round2GroupAndPerfTest.java` 与 `history/HistoryQuery*Test.java` 使用真实 Protobuf/JSON 编码、严格 owner/终态的内存 inbox 和精确发布故障注入，覆盖：

- 同生产 queue key 的 PRIVATE + NOTIFICATION、双向 NOTIFICATION、普通 GROUP + notification flag 群通知的归属、序列顺序与状态更新分流；
- 过滤 `null` 与重复消息（含同一 Java 对象实例与独立反序列化副本）后的原始下标定位、冲突前序先完成历史提交/投递/inbox 再精准隔离、后项释放重放、更早确定性错误优先以及前序系统失败不产生可提交索引；
- 批次重放与原版本恢复、后续失败释放、群 fanout 分片失败、claim 异常处理与 seq 复用；
- `commitBatch` 事务原子定序落盘、精确未读累加/冷恢复、撤回失效热未读与 `findCommittedMaxSeq` 读视图钳制。

验证命令：`./gradlew :postmaster:test`。

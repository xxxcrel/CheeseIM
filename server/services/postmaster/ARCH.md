# postmaster/ARCH.md — 消息编排核心事实快照

> 历史事务内原子定序与持久化 + 历史只读查询 + S2S `MessageSender` 导出 + 群扩散 + 在线合帧直推 `postoffice` + `OFFLINE_PUSH` 批量发布 + 策略引擎。
> 核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)，全景架构见 [ASSESSMENT.md](../../docs/architecture/ASSESSMENT.md)。
> 独立进程入口为 `PostMaster`（加载 `application-postmaster.yml`，唯一导入 `modules/postmaster.yml`），Dubbo application 名为 `cheese-im-postmaster`（20881）；稳定队列 group 为 `postmaster-ingress` 与 `postmaster-group-fanout`。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `IngressEventListener` | `listener/IngressEventListener.java` | 消费 ingress topic，批处理 `batchSize=500, groupByKey=false`，协同 `IngressHotStateUpdater` 与 `IngressPostCommitFanoutCoordinator` 完成批内去重、群权限聚合、迭代式冲突恢复与事务定序落盘（`runPostCommitPipeline` 后置投递） |
| `IngressHotStateUpdater` | `listener/IngressHotStateUpdater.java` | 收口历史提交后的会话级 `conv:pubState` 发布进度推进 |
| `OnlineDeliveryDispatcher` | `delivery/OnlineDeliveryDispatcher.java` | `deliverBatchAsync` 按会话散列至 16 个 `ShardWorker` 有界分片队列（`ArrayBlockingQueue(4096)`），低负载零等待唤醒、高负载微批排空合并（`max-batch-size=256`）复用单次管道 `findByUsers` 与节点合帧直推并严格保同会话 FIFO；批次溢出单次聚合触发 `OFFLINE_PUSH` 与 1s 限频汇总告警，停机未排空消息兜底转 `OFFLINE_PUSH`。`deliverGroupBatch` 在每个成员批次内复用路由。 |
| `ControlNotificationDispatcherImpl` | `delivery/ControlNotificationDispatcherImpl.java` | 尽力在线直推控制通知（`CHAT_READ` / `CHAT_DELIVERY` / `CHAT_REVOKE` / `MESSAGE_SEND_REJECTED`） |
| `MessageHistoryQueryServiceImpl` / `MessagePreviewResolver` | `history/` | 基于同一历史读视图 `findCommittedMaxSeq` 钳制分页上界，提供历史消息查询、附件鉴权与有界 seq-range 补拉（导出 `@DubboService MessageHistoryQueryService`，与历史写同源） |
| `MessageSenderImpl` | `service/MessageSenderImpl.java` | 基于 `MessageSendPipeline.forDurableRecovery` 导出 `@DubboService MessageSender`，承接 `postdesk` S2S 代发与 `NotificationSender` 系统通知（支持远期持久映射恢复） |
| `DefaultMessagePolicyEngine` | `service/DefaultMessagePolicyEngine.java` | 仅输出实际消费的 `persistHistory`/`notification`/`sendDelivery` |
| `GroupFanoutPlanner` | `service/GroupFanoutPlanner.java` | 群扩散规划器：成员切片 + 投递键生成 |
| `SuperGroupSeqNudgeService` | `service/SuperGroupSeqNudgeService.java` | 超级群按群合并待提示最高序号与成员版本、按窗口受控续跑余页的轻量在线 seq 提示服务（提示丢失或节点重启由会话主动水位同步兜底） |
| `MessageMutationServiceImpl` | `mutation/MessageMutationServiceImpl.java` | 按 serverMsgId 点查原消息，校验发送者/会话/两分钟窗口，幂等 upsert `im_message_mutation(REVOKED)`；撤回通知尽力在线直推（>16 人大群异步派发）；按 `createdAt + mutationId` 复合游标提供离线增量同步并校验会话成员权限 |

## 2. Ingress 处理流程（`IngressEventListener.handle`）

1. 生产 ingress 按 `ConversationIdUtil.buildIngressPartitionKey` 路由规范持久身份（`s:`/`g:`/`n:`/`ng:`，瞬态消息不可构规范键时回退 `buildQueueKey`），`IngressEventListener` 声明 `groupByKey=false` 整批接收；入口即为每条消息绑定原始业务下标，经过 `null` 过滤与按 `serverMsgId` 及 `(canonicalConversationId, senderId, clientMsgId)` 单遍去重（保留首次原始位置与来自 `ProtoQueueMessage.payloadFingerprint` 或 `MessageSendFingerprint.payload` 的业务指纹，异指纹立即记录最早确定性冲突下标）后仍保留原业务位置；
2. 群消息按 `(groupId, unique senderIds)` 一次防御性权限查询（移除消费侧独立未失效正授权缓存，统一由 `postbook` 权威版本化缓存裁决，禁止不同版本 `Math.max` 混用）；被现行权限拒绝但批查 `findMappingsByClientIdentities` 命中同指纹已提交映射的重放标记 `replayOnly` 继续恢复原快照与原版本（未命中或指纹冲突仍按拒绝/冲突定位最早原始下标）；若权限拒绝早于后续冲突，收敛到更早原始位置并截断后序；
3. `DefaultMessagePolicyEngine.decide` 输出每条消息的策略位，逐条计算 canonical conversationId：普通 PRIVATE → `s:`，纯 NOTIFICATION → 接收方 `n:`；notification flag 的 PRIVATE → 接收方 `n:`，GROUP → `ng:`，普通 GROUP → `g:`；
4. 对需持久化消息构造 `HistoryCommitInput(originalIndex, canonicalConversationId, payloadFingerprint, message, candidateMembershipVersion, replayOnly)` 批量调用 `MessageHistoryRepository.commitBatch`：在历史库本地事务内核对映射，`replayOnly` 仅允许恢复已有映射，缺失按原下标确定性拒绝；普通写入按会话升序锁定序列表并由无状态 `ConversationSeqAllocator` 依据已提交上界批量分号，原子提交消息历史、附件元数据与映射（重放恢复原 `serverMsgId`、时间、`seq` 与首次 `membershipVersion`，不得覆盖旧版本）；首次群消息必须有正数候选版本；若抛出 `HistoryIdentityConflictException(originalIndex)`，按原始下标迭代截断并先完成健康前缀再隔离冲突项；
5. 事务提交成功后才维护会话视图（严格先于热水位暴露与投递），再更新会话级 `conv:pubState` 并直推 `postoffice` 或发布群 fanout / 离线推送任务；事务或建会话失败时不暴露未完成消息水位或在线投递；
6. 会话视图维护：单聊在当前持久消息批次最小正序号为 1 时调用 `ConversationService.ensureSingleChatConversations` 幂等建行；普通群在建群/入群事务内建行；`deleteConversation` 基于 `deleted_seq` 逻辑隐藏，新消息 `seq > deleted_seq` 自动重现；`SUPER_GROUP`、`NOTIFICATION`（`n:`）与瞬时消息不触发视图创建；
7. 投递分两路，持久化群 fanout 任务按 `(canonicalConversationId, committedMembershipVersion)` 拆分并携带本执行段规范身份（`g:` 或 `ng:`），保留 `g:{groupId}` fanout key：
   - 群聊（`ChatType.GROUP`）根据权限聚合返回的 `GroupTypeEnum` 选择
     - `NORMAL_GROUP`：ingress 只发布按 groupId 分区的 `GROUP_FANOUT` 紧凑任务；独立 worker 按消息原 `membershipVersion` 枚举成员并取现行授权交集、切片并直接调用 `OnlineDeliveryDispatcher` 合帧直推 `postoffice`（离线目标转 `OFFLINE_PUSH`）
     - `SUPER_GROUP`：不走写扩散，仅持久化（**读扩散**），辅以 `SuperGroupSeqNudgeService` 按群节流与游标轮转在线推送轻量 `SEQ_NUDGE`，客户端按 seq 拉取
     - 群不存在、新发权限拒绝或 Dubbo 异常：防御性权限检查失败，不放行
   - 非群聊（单聊/通知）由 `OnlineDeliveryDispatcher` 整批直读 Redis 路由后经 `NettyGatewayPushTransport` 合帧直推 `postoffice`，离线目标批量发布 `OFFLINE_PUSH`
8. 结构校验失败、批内/历史冲突与新发群权限拒绝统一收口到同一确定性失败出口：更早原始位置的确定性错误优先，只有该位置之前的全部记录均已完成历史提交、视图维护、热状态推进与下游直推/发布后，才发出必要的拒绝通知并对外抛出 `BatchMessageProcessingException.nonRetryable(originalIndex, ...)`；任意前序发布、存储或权限 RPC 失败均按系统异常直接上抛，不产生可提交索引。

持久消息幂等由历史库本地事务 `MessageHistoryRepository.commitBatch` 唯一裁决：进程在历史提交后、消费位点提交前崩溃时，重放 `commitBatch` 直接命中原映射并恢复快照、原 `seq` 与原 `membershipVersion`，不分配第二个 seq；`postoffice` 投递去重负责承受下游重复投递。

热状态只维护会话级 `conv:pubState`（单 key Lua 单调记录 `<seq>:<membershipVersion>`），不维护个人级 `user_max_seq` 或热未读 `u` 写扩散；未读数统一由读路径按 `max(0, maxSeq - max(readSeq, minSeq))` 计算。

## 3. seq 分配（历史事务内无状态计算）

无状态计算器 `ConversationSeqAllocator`（common-core）在 `MessageHistoryRepository.commitBatch` 本地事务内依据已锁定的序列表上界分配连续区间与批内去重序号；不再使用 `ConversationSeqService` 或 Redis 号段预留。

## 4. 消息历史持久化与查询

- **原子提交与一致读视图**：`IngressEventListener` 调用 `MessageHistoryRepository.commitBatch` 在同一历史库事务内完成锁行、分号、消息槽位、附件元数据与带 `payloadFingerprint` 的映射提交，并经 `runPostCommitPipeline` 按提交结果推进 `conv:pubState`。`HistoryQueryService.pullMessagesPageBySeqRange` 直接读取同一历史库 `findCommittedMaxSeq` 作为可靠读视图上界钳制 `endSeq`（超前时 `completed=false`），与 `postbook` 共享 `MessagePullBudget` 执行拉取字节预算与续拉裁剪；查询接口统一应用 `max(minSeq, deletedSeq)` 与 `visibleVersionRanges` 过滤（空集合 fail-closed）及撤回覆盖。
- **附件元数据**：`ContentType.hasAttachment()`（IMAGE/VOICE/VIDEO/FILE）的消息，在 `commitBatch` 事务内提取 `attachmentId` 后批量幂等写入附件元数据；`HistoryQueryService` 按 `attachmentId` 点查并校验会话权限。
- **存储扩展边界**：`postmaster` 只依赖 `MessageHistoryRepository` 的纯 `MessageSlot` 分页契约与 model，不绑定物理布局。PostgreSQL 主实现（`storage-jdbc` + `storage-postgres`）采用按行存储与 32 路 HASH 分区 / Citus 共置分布（见 [STORAGE.md](../../docs/architecture/STORAGE.md)）。

## 5. 群扩散

- `GroupFanoutEventListener.onBatch` 按 `(groupId, conversationId, membershipVersion)` 合并同批事件。`GroupFanoutPlanner.partition` 按 `cheeseim.delivery.group-fanout.batch-size` 切分已授权成员，默认 500 人。
- ingress 按默认 50 条 / 512 KiB 估算拆分 job，并在发布前执行 768 KiB 实际 wire hard limit
- `deliverGroupBatch` 为每个成员批次读取一次 Redis 路由，批内消息复用结果。成员页与投递批大小默认均为 500，调小批大小时同一页可能触发多次查询。离线目标按 `needOfflinePush` 策略发布 `offlinepush`。
- `IngressEventListener` 对 NORMAL_GROUP 发布 `GroupFanoutEvent`，不再查询成员或执行 O(N) 水位更新
- 普通群与群通知按 `g:` / `ng:` 分开组织任务，保留各自的历史身份和提交时的成员版本。扇出分区键为群 ID 对应的 `g:` 键。
- `GroupFanoutEventListener` 按事件携带的 `membershipVersion` 从 `group_member_epoch` 做 `(joinedVersion,userId,epochId)` keyset 分页，并对 `(groupId, membershipVersion, cursor, pageSize)` 不可变成员页快照提供进程内短 TTL 缓存；每页调用 `checkFanoutReceivePermissions` 直接查群状态与版本，群异常时拒绝，正版本一致时沿用快照，否则与当前成员取交集；授权时点为页检查，之后的变更无法撤回已进入投递链路的消息。普通群成员页完成后直接交由 `OnlineDeliveryDispatcher` 合帧直推 `postoffice`，离线目标批量发布 `OFFLINE_PUSH`。
- SUPER_GROUP 不发布 fanout job，仅持久化
- `GroupFanoutPlanner.fanoutKey(groupId)` 保证同群任务有序；worker concurrency 可独立配置
- 普通群成员上限 500 人，`GroupFanoutEventListener` 在单次消费内按内存游标顺序拉齐全部成员页，不落持久化 job 状态；失败或异常直接抛回 Kafka 容器重试

## 6. 控制事件边界

`CHAT_READ`、`CHAT_DELIVERY`、`CHAT_REVOKE` 与 `MESSAGE_SEND_REJECTED` 尽力在线直推。离线端通过 `read-snapshots` 恢复已读、对端已读与单聊送达水位，通过每会话 `mutations` 同步撤回。发送方按 `clientMsgIds` 调用 `POST /api/im/conversations/{conversationId}/send-status` 核对已受理消息。拒收记录按发送者保存在 Redis，每次写入给整个键续期 7 天。查不到历史和拒收时返回 `PENDING`。`CHAT_TYPING` 是短时在线信号。

## 7. 边界

- `MessageRouteDecision` 表达 ingress 消费的路由位（`needHistory`/`needOnlinePush`/`notification`）；`needOfflinePush` 由 `common-core` 发送管线覆写、`OnlineDeliveryDispatcher` 门控 `OFFLINE_PUSH` 并由 `postman` 执行离线推送。
- 客户端 `CHAT_SEND` 传入的 `options` 在网关置空，网关不透传客户端自定义策略位。

- postmaster 不接客户端，直接经 `NettyGatewayPushTransport` 合帧直推 `postoffice`、离线批量发布 `OFFLINE_PUSH` 给 `postman`
- postmaster 通过 Dubbo 调用 `postbook` 的 `ConversationService`（创建会话、查询）
- 同步链路 `IngressEventListener` 仅对 `seq == 1` 的单聊按会话合并后发起 1 次批量 `ensureSingleChatConversations` Dubbo，禁止逐消息或新增额外同步 RPC

## 8. 改动评估 checklist

- [ ] 历史事务提交后才允许推进会话视图、热水位与下游投递；失败时严禁提前对外暴露未提交水位
- [ ] 新增策略决策必须同时具备实际消费分支与行为验证；不要仅复制协议字段
- [ ] 改 history 批量或分块参数需同步评估历史库锁持有时间与查询扫描上限
- [ ] 群扇出是否按成员快照与当前权限选择收件人，并为每个目标正确构造在线请求和离线事件？

## 9. 核心一致性测试覆盖

`listener/IngressCanonicalBatchTest.java`、`IngressCrossConversationBatchTest.java`、`IngressDurabilityAndUnreadTest.java`、`IngressP001AcceptanceTest.java`、`IngressP002ConversationCreationTest.java`、`P002GroupAndDeleteIndependentAuditTest.java`、`P002Round2GroupAndPerfTest.java` 与 `history/HistoryQuery*Test.java` 使用真实 Protobuf/JSON 编码、内存原子历史提交仓储和精确发布故障注入，覆盖：

- 同生产 queue key 的 PRIVATE + NOTIFICATION、双向 NOTIFICATION、普通 GROUP + notification flag 群通知的归属、序列顺序与状态更新分流；
- 过滤 `null` 与重复消息（含同一 Java 对象实例与独立反序列化副本）后的原始下标定位、冲突前序先完成历史提交/投递再精准隔离、后项重放、更早确定性错误优先以及前序系统失败不产生可提交索引；
- 批次重放与原版本恢复、群 fanout 分片失败与 seq 复用；
- `commitBatch` 事务定序落盘、会话可见水位、撤回覆盖与 `findCommittedMaxSeq` 读视图钳制。

验证命令：`./gradlew :postmaster:test`。

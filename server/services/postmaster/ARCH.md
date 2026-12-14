# postmaster/ARCH.md — 消息编排核心事实快照

> seq 分配 + 历史块持久化与只读查询 + S2S `MessageSender` 导出 + delivery/group-fanout 编排 + 策略引擎。
> 核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)，全景架构见 [ASSESSMENT.md](../../docs/architecture/ASSESSMENT.md)。
> 独立进程由 `application-postmaster.yml` 启动，唯一导入 `module-postmaster.yml`，Dubbo application 名为 `cheese-im-postmaster`（20881）；稳定队列 group 为 `postmaster-ingress`、`postmaster-history` 与 `postmaster-group-fanout`。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `IngressEventListener` | `listener/IngressEventListener.java` | 消费 ingress topic，批处理 `batchSize=500, groupByKey=false`，经统一 `handleRuns` 单管线整批预取已落盘映射并按 canonical 身份与执行语义分组 |
| `IngressMessageFingerprint` | `listener/IngressMessageFingerprint.java` | 对 ingress 载荷做确定性指纹，seq 不参与重放冲突判定 |
| `HistoryEventListener` | `listener/HistoryEventListener.java` | 微批消费 history topic（`batch=true, batchSize=200, batchIntervalMs=5, groupByKey=false`），合并落盘 `message_block` 与 `message_id_mapping` |
| `HistoryQueryService` / `MessagePreviewResolver` | `history/` | 历史消息查询、附件鉴权、有界 seq-range gap repair 与单会话/批量（上限 50 会话）精确未读计数（导出 `@DubboService MessageHistoryQueryService`，与历史写同源） |
| `MessageSenderImpl` | `service/MessageSenderImpl.java` | 基于 `common-core` `MessageSendPipeline` 导出 `@DubboService MessageSender`，承接 `api-server` S2S 代发与 `NotificationSender` 系统通知 |
| `ConversationSeqService` | `service/ConversationSeqService.java` | seq 分配薄包装，委托 `ConversationSeqAllocator`（common-core） |
| `BlockHistoryPersistenceService` | `history/BlockHistoryPersistenceService.java` | 历史块 + 附件元数据 + ID 映射的批量 unordered bulk upsert（`persist` / `persistBatch`） |
| `DefaultMessagePolicyEngine` | `service/DefaultMessagePolicyEngine.java` | 仅输出实际消费的 `persistHistory`/`notification`/`sendDelivery` |
| `GroupFanoutPlanner` | `service/GroupFanoutPlanner.java` | 群扩散规划器：成员切片 + delivery key 生成（`g:{groupId}:{memberId}`） |
| `SuperGroupSeqNudgeService` | `service/SuperGroupSeqNudgeService.java` | 超级群按群节流的轻量级在线 seq 提示服务（配合 `BoundedLocalCache` 控制窗口频次，支持分页游标轮转覆盖超过单轮页上限的超大群成员） |
| `UserMaxSeqPersistenceWriter` | `service/UserMaxSeqPersistenceWriter.java` | 用户 maxSeq 异步写 Mongo（按 userId 分桶多线程 drain + 单桶聚合最大水位，workerCount/queueCapacity 可配） |
| `MessageMutationServiceImpl` | `mutation/MessageMutationServiceImpl.java` | 按 serverMsgId 点查原消息，校验发送者/会话/两分钟窗口，幂等 upsert `message_mutation(REVOKED)`；撤回控制事件保留 7 天并经 `appendPartitioned -> appendBatch` 单次批写、`invalidateUnreadBatch` 批删热未读与 `dispatchBatch` 合并在线通知（>16 人大群异步派发）；按 `createdAt + mutationId` 复合游标提供离线增量同步并校验会话成员权限 |

## 2. Ingress 处理流程（`IngressEventListener.handle`）

1. 生产 ingress 按 `ConversationIdUtil.buildQueueKey` 分区，`IngressEventListener` 声明 `groupByKey=false` 整批接收；PRIVATE/NOTIFICATION 共用排序后的双方 key，GROUP 共用 groupId。该 key 不是领域会话身份，内部按 canonical 身份重新分桶；
2. 以稳定 `serverMsgId` claim ingress inbox：已完成消息跳过、冲突消息拒绝、活跃租约等待恢复；
3. 群消息按 `(groupId, unique senderIds)` 一次防御性权限查询；拒绝非成员/禁言/异常群，并复用返回的 groupType；
4. `DefaultMessagePolicyEngine.decide` 输出每条消息的策略位，逐条计算 canonical conversationId：普通 PRIVATE → `s:`，纯 NOTIFICATION → 接收方 `n:`；notification flag 的 PRIVATE → 接收方 `n:`，GROUP → `ng:`，普通 GROUP → `g:`；
5. 先按 canonical 会话分桶，再按 `(chatType, notification 决策位)` 切分连续执行语义段；整批一次性调用 `messageHistoryRepository.findMappingsByServerMessageIds` 预取需持久化且未绑定 seq 的已落盘映射，避免按会话逐查 Mongo；
6. 仅为 inbox 尚未绑定 seq 且预取映射中无既有 `serverMsgId` 映射的持久化消息批量申请 seq；若 Redis ingress inbox 已过期但 Mongo 已持久化则直接复用原 seq，并在任何外部副作用前固定；
7. 先发布 `TopicNames.HISTORY` 事件（多事件经 `HistoryEventProducer.publishBatch` 合并提交），再更新用户/会话热状态、创建首会话并发布 delivery 或群 fanout 任务；HISTORY 发布失败时不暴露未持久化消息水位或在线投递；
8. 普通群首会话创建交给独立 fanout worker；超级群不枚举全量成员创建用户会话；
9. delivery 发布分两路（经 `QueueAdapter.sendBatch`），持久化群 fanout 任务携带本执行段 canonical conversationId（`g:` 或 `ng:`），保留 `g:{groupId}` fanout key 和 `g:{groupId}:{memberId}` delivery key：
   - 群聊（`ChatType.GROUP`）根据权限聚合返回的 `GroupTypeEnum` 选择
     - `NORMAL_GROUP`：ingress 只发布按 groupId 分区的 `GROUP_FANOUT` 紧凑任务；独立 worker 查询成员、
       创建首会话、切片并调用 `MessageProducer.publishForTargets`（**写扩散**）
     - `SUPER_GROUP`：不走 `DELIVERY` 写扩散，仅持久化（**读扩散**），辅以 `SuperGroupSeqNudgeService` 按群节流与游标轮转在线推送轻量 `SEQ_NUDGE`，客户端按 seq 拉取
     - 群不存在、权限拒绝或 Dubbo 异常：防御性权限检查失败，不放行
   - 非群聊（单聊/通知）聚合为 `MessageProducer.publishBatch`，同 key 顺序不变
10. 每个执行段的 HISTORY/DELIVERY/GROUP_FANOUT 全部取得发布 ACK 后完成该段 inbox；瞬时/关闭投递的段按其实际副作用完成，遗留 READ_RECEIPT 在 claim 前过滤。后续段失败只释放尚未完成的全部 claimed inbox（包括尚未执行的段），已绑定 seq 保留；同段部分发布失败释放整段，允许下游幂等重放。claim 过程中冲突、部分返回或异常也按当前 owner 释放，不能泄漏已取得的兄弟消息租约；清理异常以 suppressed 保留，原发布失败继续上抛。

Redis 实现按单消息单 key Lua 原子迁移，并使用 pipeline 合并批量网络往返。进程在副作用完成后、inbox 完成前崩溃时仍可能重复发布相同 `serverMsgId + seq`，但不会再分配第二个 seq；history Mongo upsert 和 postoffice delivery dedup 负责承受下游重放。

用户热状态推进采用 seq 感知原子更新（传入 `minBatchSeq` 与排除自身和 `needUnreadCount=false` 后的收件 `unreadSeqs`）：Redis Lua 仅统计 `seq > currentMaxSeq` 的新收件消息以抵御整批或部分批重放；冷缓存下仅在 `minBatchSeq == 1` 时初始化未读键，否则保持未读键缺失交由历史精确回算。撤回成功后主动失效非发送方目标的热未读缓存。`UserMaxSeqPersistenceWriter` 基于 `ShardedAsyncBatchWriter` 按用户分片聚合最大水位，再通过
`UserConversationSyncPointRepository.updateMaxSeqBatch` 执行一次 Mongo unordered bulk upsert；
Mongo 使用 `$max`，多副本与 fallback 乱序不会回退水位。writer 上报 queued/inflight depth 与
动态 oldest age；单 writer 停机等待上限 5 秒（匹配 K8s 30 秒优雅停机窗口）再 drain 剩余队列，超时/最终失败进入固定结果指标。

## 3. seq 分配（生产级，委托 common-core）

委托路径：`ConversationSeqService` → `ConversationSeqAllocator`（common-core）→ Redis Lua + Mongo `$inc`。详见 `common-core/ARCH.md` §3。

## 4. 历史块持久化

- 持久化点：`HistoryEventListener` 消费 `TopicNames.HISTORY`，区分载荷解析异常（`IllegalArgumentException`）与存储持久化异常传播
- 块切分：`blockNo = ConversationSeqUtil.blockNo(seq)`，`message_block._id = {conversationId}:{blockNo}`
- 每条消息块内字段：`messages.{seq-offset}`
- 单独 `MessageIdMappingDoc` 保存 `serverMsgId ⇄ {convId, seq, blockNo, offset}` 映射

**跨会话块先于映射批量写与 `durableSeq` 一致性**：`HistoryEventListener.onBatch` 按微批（默认 `batchSize=200, batchIntervalMs=5`）解码整批 `HistoryEvent`（单条解析失败携带索引抛 `BatchMessageProcessingException`）并调用 `BlockHistoryPersistenceService.persistBatch`。底层 `MongoMessageHistoryRepository.persistBatch` 先按槽位去重同 seq 重放，跨会话按 `(conversationId, blockNo)` 分桶合并为单次 `message_block` unordered `BulkOperations`，再写附件元数据，最后执行 `message_id_mapping` unordered `BulkOperations`（`_id` 按发送者作用域隔离，90 天 TTL 自动回收）。落库提交后 `BlockHistoryPersistenceService` 单调推进会话 Redis `conv:durableSeq:{conversationId}`；`HistoryQueryService.pullMessagesPageBySeqRange` 检测到 `endSeq > durableSeq` 时将本次查询钳制至 `durableSeq` 并返回 `completed=false`，防止异步写滞后导致客户端静默跳过消息。

**附件元数据**：`ContentType.hasAttachment()`（IMAGE/VOICE/VIDEO/FILE）的消息，从 content JSON 提取 `attachmentId` 后批量 upsert `attachment_metadata`（`_id = attachmentId`，含 conversationId/serverMsgId/seq/senderId/contentType/sendTime）；content 非 JSON 或缺 `attachmentId` 静默跳过。本模块 `HistoryQueryService` 按 `_id` 点查并校验会话权限。

postmaster 的历史持久化、查询与 mutation 服务只依赖 `MessageHistoryRepository` 的纯 `MessageSlot` 分页契约与 model，Mongo 块布局与 PostgreSQL/MySQL 行存分别封装在 `storage-mongo` 与 `storage-jdbc` + `storage-postgres` / `storage-mysql` 中，通过全局单一引擎 `cheeseim.storage.type`（默认 `mongo`）条件切换。

## 5. 群扩散

- `GroupFanoutPlanner.partition(memberIds)` 把成员按 `cheeseim.delivery.group-fanout.batch-size`（默认 200）切片
- ingress 按默认 50 条 / 512 KiB 估算拆分 job，并在发布前执行 768 KiB 实际 wire hard limit
- `GroupFanoutPlanner.deliveryKey(groupId, memberId)` 产出 `g:{groupId}:{memberId}` 形式 partition key，保证同成员在同一群内消息落同一 Kafka 分区、按序投递
- `IngressEventListener` 对 NORMAL_GROUP 发布 `GroupFanoutEvent`，不再查询成员或执行 O(N) 水位更新
- 普通群/群通知分别发布同质的 `g:`/`ng:` 任务，history、seq allocator、fanout worker 会话创建和成员水位均使用对应 canonical 身份；fanout topic/key/JSON shape 与下游 Protobuf 不变
- `GroupFanoutEventListener` 按事件携带的 `membershipVersion` 从 `group_member_epoch` 做 `(joinedVersion,userId,epochId)` keyset 分页，并对 `(groupId, membershipVersion, cursor, pageSize)` 不可变成员页快照提供进程内短 TTL 缓存；`MessageProducer.publishForTargets` 跨消息合并成员切片按 1000 条有界批次提交 `DELIVERY` 队列，减少 broker 阻塞次数。
- SUPER_GROUP 不发布 fanout job，仅持久化
- `GroupFanoutPlanner.fanoutKey(groupId)` 保证同群任务有序；worker concurrency 可独立配置
- `MessageProducer.publishForTargets` 通过 protobuf builder 替换 `receiverId`，按成员切片批量发送，避免 Java 侧深拷贝 `Message`
- postman `DeliveryEventListener` 消费 ProtoMessage 载荷；写扩散后的消息已带成员 `receiverId`，直接按 receiverId 投递
- ingress 同步链路不再调用 `loadGroupMembers`；成员枚举故障只阻塞 fanout topic，不阻塞单聊 ingress
- 超过一页的群使用 `group_fanout_job` lease + generation fencing 保存三元页游标，broker ACK 后 checkpoint；
  小群不落 job 状态，重试最多重放默认 200 人的一页

## 6. 控制事件边界

普通消息 `READ_RECEIPT` 遗留旁路已删除，网关明确拒绝该内容类型，postmaster 对遗留队列数据防御性丢弃；typed `CHAT_READ` 是唯一已读入口，统一由 business 的 `ReadStateService` 处理。`CHAT_REVOKE` 由本模块的 `MessageMutationService` 处理，已读与撤回以业务稳定 ID（read 高水位 / mutationId）追加 `conversation_control_event`，repository 再生成确定性分片 ID 并幂等 upsert；中途失败重入只补缺失分片，供 postman 补偿和客户端 cursor 补齐。`CHAT_TYPING` 是纯瞬时在线信号：`TypingStateServiceImpl` 校验会话成员后，通过 Redis `SET NX EX` 按 sender + conversation 做 3-5 秒原子节流/TTL，只尽力通知在线目标，不写 Mongo outbox、message history、ingress 或 seq。普通群成员数默认上限 100（可配置），超级群禁用输入中广播。

## 7. 边界

- `MessageRouteDecision` 表达 ingress 消费的路由位（`needHistory`/`needOnlinePush`/`notification`）；`needUnreadCount` 由 `postmaster` 热未读与历史存储适配器（`storage-mongo` / `storage-jdbc`）冷重算执行；`needOfflinePush` 由 `common-core` 发送管线覆写、`postman` 门控 `OFFLINE_PUSH` 并由 `postbox` 执行离线推送；仅 `needConversation`/`senderSync`/`needLastMessage` 保留 wire 兼容，不提供独立控制语义。保留原默认值与序列化，避免改变发送 inbox 指纹。
- 客户端 `CHAT_SEND` 传入的 `options` 在网关置空；`senderSync` 不提供发送者其他设备实时投递，会话与最新消息更新不受保留字段控制。

- postmaster 不接客户端，不直接做在线投递（在线投递在 postman + postoffice）
- postmaster 通过 Dubbo 调用 `business` 的 `ConversationService`（创建会话、查询）
- 同步链路当前对 ingress 内已经有 1 次 `createConversationIfNeeded` Dubbo，新代码**不要**在 ingress 同步链路再加 Dubbo 调用

## 8. 改动评估 checklist

- [ ] 改 ingress inbox TTL/租约需同时评估 Kafka retention、`max.poll.interval.ms` 与最长群扩散耗时
- [ ] inbox 必须在全部下游 broker ACK 后完成；不得在 seq 分配或 history 发布前提前完成
- [ ] 新增策略决策必须同时具备实际消费分支与行为验证；不要仅复制协议字段
- [ ] 改 seq 分配段大小需考虑单聊/群聊的热度差异（默认 50/100）
- [ ] 改 history block 切分 blockSize 必须同步客户端 gap repair 与历史查询
- [ ] 群扩散改动必须保证成员 receiverId、稳定 delivery key 与下游 ProtoMessage 载荷一致

## 9. 核心一致性测试覆盖

`listener/IngressCanonicalBatchTest.java`、`IngressDurabilityAndUnreadTest.java` 与 `history/HistoryQuery*Test.java` 使用真实 Protobuf/JSON 编码、严格 owner/终态的内存 inbox 和精确发布故障注入，覆盖：

- 同生产 queue key 的 PRIVATE + NOTIFICATION、双向 NOTIFICATION、普通 GROUP + notification flag 群通知的归属、序列顺序与状态更新分流；
- 批次重放、后续会话失败释放、群 fanout 分片失败、claim 冲突清理与 seq 复用；
- `HistoryEventListener.onBatch` 批量落盘、精确未读累加/冷恢复与撤回失效热未读。

验证命令：`./gradlew :postmaster:test`。

# postmaster/ARCH.md — 消息编排核心事实快照

> seq 分配 + 历史块持久化 + delivery event 发布 + 策略引擎。
> 阻断性问题见 `server/docs/architecture/ASSESSMENT.md`。
> 独立进程由 `application-postmaster.yml` 启动，唯一导入 `module-postmaster.yml`，Dubbo application 名为 `cheese-im-postmaster`（20881）；稳定队列 group 为 `postmaster-ingress` 与 `postmaster-history`。

## 1. 核心组件

| 组件 | 文件 | 职责 |
| --- | --- | --- |
| `IngressEventListener` | `listener/IngressEventListener.java` | 消费 ingress topic，批处理 batchSize=500，逐条 canonical 身份与执行语义分组；queue key 仅用于分区 |
| `IngressMessageFingerprint` | `listener/IngressMessageFingerprint.java` | 对 ingress 载荷做确定性指纹，seq 不参与重放冲突判定 |
| `HistoryEventListener` | `listener/HistoryEventListener.java:23` | 消费 history topic，写入 `message_block` |
| `HistoryQueryService` / `MessagePreviewResolver` | `history/` | 历史消息查询、有界 seq-range gap repair 与精确未读计数（导出 `@DubboService MessageHistoryQueryService`，与历史写同源） |
| `MessageSenderImpl` | `service/MessageSenderImpl.java` | 基于 `common-core` `MessageSendPipeline` 导出 `@DubboService MessageSender`，承接 `api-server` S2S 代发与 `NotificationSender` 系统通知 |
| `ConversationSeqService` | `service/ConversationSeqService.java:20` | seq 分配薄包装，委托 `ConversationSeqAllocator`（common-core） |
| `BlockHistoryPersistenceService` | `history/BlockHistoryPersistenceService.java:25` | 历史块 + message id mapping 双 unordered bulk upsert（2026-07-08 P1-8 修复） |
| `DefaultMessagePolicyEngine` | `service/DefaultMessagePolicyEngine.java` | 仅输出实际消费的 persistHistory/notification/sendDelivery |
| `GroupFanoutPlanner` | `service/GroupFanoutPlanner.java` | 群扩散规划器：成员切片 + delivery key 生成（`g:{groupId}:{memberId}`）；2026-07-06 P0-2 修复接通 |
| `UserMaxSeqPersistenceWriter` | `service/UserMaxSeqPersistenceWriter.java` | 用户 maxSeq 异步写 Mongo（按 userId 分桶多线程 drain + 单桶聚合最大水位，workerCount/queueCapacity 可配） |
| `MessageMutationServiceImpl` | `mutation/MessageMutationServiceImpl.java` | 按 serverMsgId 点查原消息，校验发送者/会话/两分钟窗口，幂等 upsert `message_mutation(REVOKED)`；按 `createdAt + mutationId` 复合游标提供离线增量同步并校验会话成员权限 |

## 2. Ingress 处理流程（`IngressEventListener.handle`）

1. 生产 ingress 仍按 `ConversationIdUtil.buildQueueKey` 分区，runtime 按 queue key 分桶；PRIVATE/NOTIFICATION 共用排序后的双方 key，GROUP 共用 groupId。该 key 不是领域会话身份，不能用首条 sample 决定整批会话；
2. 以稳定 `serverMsgId` claim ingress inbox：已完成消息跳过、冲突消息拒绝、活跃租约等待恢复；
3. 群消息按 `(groupId, unique senderIds)` 一次防御性权限查询；拒绝非成员/禁言/异常群，并复用返回的 groupType；
4. `DefaultMessagePolicyEngine.decide` 输出每条消息的策略位，逐条计算 canonical conversationId：普通 PRIVATE → `s:`，纯 NOTIFICATION → 接收方 `n:`；notification flag 的 PRIVATE → 接收方 `n:`，GROUP → `ng:`，普通 GROUP → `g:`；
5. 先按 canonical 会话分桶，再按 `(chatType, notification 决策位)` 切分连续执行语义段。同属 `n:` 的 PRIVATE + notification flag 与纯 NOTIFICATION 不混用创建/状态更新语义；同会话 A/B/A 语义交错保持原顺序，各段内部再按持久化/瞬时分类；
6. 仅为 inbox 尚未绑定 seq 且 Mongo `message_id_mapping` 中无既有 `serverMsgId` 映射的持久化消息批量申请 seq；若 Redis ingress inbox 已过期但 Mongo 已持久化则直接复用原 seq，并在任何外部副作用前固定；
7. 先发布 `TopicNames.HISTORY` 事件（per-batch），再更新用户/会话热状态、创建会话并发布 delivery 或群 fanout 任务；HISTORY 发布失败时不暴露未持久化消息水位或在线投递；
8. 普通群首会话创建交给独立 fanout worker；超级群不枚举全量成员创建用户会话；
9. delivery 发布分两路（2026-07-13 已接入 `QueueAdapter.sendBatch`），持久化群 fanout 任务携带本执行段 canonical conversationId（`g:` 或 `ng:`），但保留 `g:{groupId}` fanout key 和 `g:{groupId}:{memberId}` delivery key：
   - 群聊（`ChatType.GROUP`）根据权限聚合返回的 `GroupTypeEnum` 选择
     - `NORMAL_GROUP`：ingress 只发布按 groupId 分区的 `GROUP_FANOUT` 紧凑任务；独立 worker 查询成员、
       创建首会话、切片并调用 `MessageProducer.publishForTargets`（**写扩散**）
     - `SUPER_GROUP`：不投递，仅持久化（**读扩散**），客户端按 seq 拉取
     - 群不存在、权限拒绝或 Dubbo 异常：防御性权限检查失败，不放行
   - 非群聊（单聊/通知）聚合为 `MessageProducer.publishBatch`，同 key 顺序不变
10. 每个执行段的 HISTORY/DELIVERY/GROUP_FANOUT 全部取得发布 ACK 后完成该段 inbox；瞬时/关闭投递的段按其实际副作用完成，遗留 READ_RECEIPT 在 claim 前过滤。后续段失败只释放尚未完成的全部 claimed inbox（包括尚未执行的段），已绑定 seq 保留；同段部分发布失败释放整段，允许下游幂等重放。claim 过程中冲突、部分返回或异常也按当前 owner 释放，不能泄漏已取得的兄弟消息租约；清理异常以 suppressed 保留，原发布失败继续上抛。

Redis 实现按单消息单 key Lua 原子迁移，并使用 pipeline 合并批量网络往返。进程在副作用完成后、inbox 完成前崩溃时仍可能重复发布相同 `serverMsgId + seq`，但不会再分配第二个 seq；history Mongo upsert 和 postoffice delivery dedup 负责承受下游重放。

用户热状态推进采用 seq 感知原子更新（传入 `minBatchSeq` 与排除自身和 `needUnreadCount=false` 后的收件 `unreadSeqs`）：Redis Lua 仅统计 `seq > currentMaxSeq` 的新收件消息以抵御整批或部分批重放；冷缓存下仅在 `minBatchSeq == 1` 时初始化未读键，否则保持未读键缺失交由历史精确回算。撤回成功后主动失效非发送方目标的热未读缓存。`UserMaxSeqPersistenceWriter` 基于 `ShardedAsyncBatchWriter` 按用户分片聚合最大水位，再通过
`UserConversationSyncPointRepository.updateMaxSeqBatch` 执行一次 Mongo unordered bulk upsert；
Mongo 使用 `$max`，多副本与 fallback 乱序不会回退水位。writer 上报 queued/inflight depth 与
动态 oldest age；停机先等待当前批次最多 30 秒，再 drain 剩余队列，超时/最终失败进入固定结果指标。

## 3. seq 分配（生产级，委托 common-core）

委托路径：`ConversationSeqService` → `ConversationSeqAllocator`（common-core）→ Redis Lua + Mongo `$inc`。详见 `common-core/ARCH.md` §3。

## 4. 历史块持久化

- 持久化点：`HistoryEventListener` 消费 `TopicNames.HISTORY`，区分载荷解析异常（`IllegalArgumentException`）与存储持久化异常传播
- 块切分：`blockNo = ConversationSeqUtil.blockNo(seq)`，`message_block._id = {conversationId}:{blockNo}`
- 每条消息块内字段：`messages.{seq-offset}`
- 单独 `MessageIdMappingDoc` 保存 `serverMsgId ⇄ {convId, seq, blockNo, offset}` 映射

**块先于映射批量写（R07）**：一个 `HistoryEvent` 内先将按 `blockNo` 分桶的块更新合入 unordered `bulkOps` upsert，再写附件元数据，最后写 `message_id_mapping` unordered `bulkOps` upsert（`_id` 按发送者作用域隔离，全部不可变字段仅用 `$setOnInsert`，并发 `E11000` 校验已存储 `(serverMsgId, seq)` 一致后收敛）。块写失败不会留下阻断重试的幽灵 mapping。

**附件元数据（2026-07-08 P1-10）**：`ContentType.hasAttachment()`（IMAGE/VOICE/VIDEO/FILE）的消息，从 content JSON 提取 `attachmentId` 后批量 upsert `attachment_metadata`（`_id = attachmentId`，含 conversationId/serverMsgId/seq/senderId/contentType/sendTime）；content 非 JSON 或缺 `attachmentId` 静默跳过。postbox 附件鉴权按 `_id` 点查（见 `postbox/ARCH.md` §4）。

postmaster 的历史持久化与 mutation 服务只依赖 `MessageHistoryRepository` 的纯 model。Mongo `*Doc`
仅留在独立 `storage-history` adapter，撤回业务不再构造或接收持久化对象。

## 5. 群扩散（**已闭环 2026-07-06**）

- `GroupFanoutPlanner.partition(memberIds)` 把成员按 `cheeseim.delivery.group-fanout.batch-size`（默认 200）切片
- ingress 按默认 50 条 / 512 KiB 估算拆分 job，并在发布前执行 768 KiB 实际 wire hard limit
- `GroupFanoutPlanner.deliveryKey(groupId, memberId)` 产出 `g:{groupId}:{memberId}` 形式 partition key，保证同成员在同一群内消息落同一 Kafka 分区、按序投递
- `IngressEventListener` 对 NORMAL_GROUP 发布 `GroupFanoutEvent`，不再查询成员或执行 O(N) 水位更新
- 普通群/群通知分别发布同质的 `g:`/`ng:` 任务，history、seq allocator、fanout worker 会话创建和成员水位均使用对应 canonical 身份；fanout topic/key/JSON shape 与下游 Protobuf 不变
- `GroupFanoutEventListener` 按事件携带的 `membershipVersion` 从 `group_member_epoch` 做
  `(joinedVersion,userId,epochId)` keyset 分页 → 切片 → 每成员重写 `receiverId` 后批量投递；
  不再用 joinTime/消息时间近似快照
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

- `MessageRouteDecision` 表达 ingress 消费的路由位（`needHistory`/`needOnlinePush`/`notification`）；`needUnreadCount` 由 `postmaster` 热未读与 `storage-history` 冷重算执行；`needOfflinePush` 由 `postbox` 与 `postman` 读取；仅 `needConversation`/`senderSync`/`needLastMessage` 保留 wire 兼容，不提供独立控制语义。保留原默认值与序列化，避免改变发送 inbox 指纹。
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

## 9. R06 验收（2026-09-30）

`listener/IngressCanonicalBatchTest.java` 使用真实 Protobuf/JSON 编码、严格 owner/终态的内存 inbox 和精确发布故障注入，覆盖：

- 同生产 queue key 的 PRIVATE + NOTIFICATION、双向 NOTIFICATION、普通 GROUP + notification flag 群通知，各自交换首条顺序后 history/seq/delivery 或 fanout 归属正确；群 worker 成员投递及 `g:`/`ng:` 创建/水位归属贯通。
- 同 `n:` 但不同 chatType/notification 执行语义的交错批次，保持会话内序列顺序与既有状态更新分流。
- 已完成重放跳过；后续会话 history/delivery 失败，已完成段保持终态，失败/未执行段释放；重建 wire 消息重试复用 seq。
- 同段 delivery 部分 append、群 fanout 第二 chunk 失败、seq bind/completion 已落状态但响应失败、claim 冲突的兄弟消息清理；重放 seq 和 fanout job ID 稳定。
- READ_RECEIPT claim 前过滤、无副作用消息完成、瞬时通知不分配 seq。

验证命令：`./gradlew :postmaster:test`。上述是两后端共享 listener 的代码/编码及状态机验收；真实 Kafka broker/Chronicle runtime 的消费批次联调仍需环境证据。合入远端后按实际收件数传入unreadDelta；已读/冷恢复的精确未读仍需R08完整验收。

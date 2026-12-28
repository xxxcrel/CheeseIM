# postmaster 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、`INGRESS` 跨会话微批流水线与 Inbox 租约

`IngressEventListener` 以 `batch=true, batchSize=500, groupByKey=false` 消费 `TopicNames.INGRESS`（生产者按 `ConversationIdUtil.buildIngressPartitionKey` 路由规范持久身份至同一分区），整批执行：

```mermaid
flowchart TD
    B["Kafka 批拉取 (≤500)"] --> F["过滤 null & 按 serverMsgId 去重保留原始下标"]
    F --> P["群发送权限批量校验 (含已提交重放识别)"]
    P --> C["批量 claim IngressMessageInboxStore 租约"]
    C --> H["MessageHistoryRepository.commitBatch (锁序列表 → 判重/指纹 → 分号 → 历史/映射/附件同事务提交)"]
    H --> V["维护会话视图 + 推进热 maxSeq/未读 + publishBatch(DELIVERY / GROUP_FANOUT / SEQ_NUDGE)"]
    V --> Done["全部发布 ACK 后 completeBatch 完成 inbox"]
```

### 核心一致性不变量
1. **权限零越权与重放不回退**：群消息按 `(groupId, unique senderIds)` 批量校验成员与禁言态；被现行权限拒绝但命中同指纹已提交映射的重放恢复原快照与原 `membershipVersion`，未命中则经 `IngressSendRejectionNotifier` 持久化 `ControlEventType=7` 并尽力直推 `ContentType=7004` 向发送方收敛，随后（及指纹冲突场景）通过 `CommitBatchOutcome` 迭代恢复前缀并精确抛出 `BatchMessageProcessingException(earliestOriginalIdx)` 仅隔离毒消息入 `.DLT`。
2. **历史事务先提交后可见**：`commitBatch` 事务未提交时禁止推进任何热水位、会话视图或下游投递；事务提交后经 `runPostCommitPipeline` 更新热状态并编排下游，若因后续发布失败释放 inbox 租约重放，`commitBatch` 命中原映射直接恢复原 `seq`、快照与原版本，不分配第二号。
3. **重放免疫**：`IngressMessageInboxStore` 维护单消息单 key Lua 租约（集群 180s TTL），配合历史库唯一键、`payloadFingerprint` 校验与 `postoffice` 投递去重实现端到端精确幂等。

---

## 二、历史事务内会话 `seq` 分配

会话序号统一收口于无状态领域计算器 `ConversationSeqAllocator` 与 `MessageHistoryRepository.commitBatch`：

- **事务持锁定序**：`commitBatch` 在开启事务前完成载荷与指纹准备；进入历史库本地事务后，按规范 `conversationId` 升序补缺并加锁（关系库 `im_conversation_sequence` 行锁 / Mongo 副本集事务写冲突保护），核对批内与库内已有映射及槽位。
- **批内去重与连续分号**：同一批内相同 `(conversationId, senderId, clientMsgId)` 且同指纹只分号一次；`ConversationSeqAllocator.assignBatchSeqs` 基于已锁定上界计算连续区间与各身份序号并校验 `long` 上界溢出，随后与消息槽位、附件元数据和幂等映射同事务原子写入。
- **不变量**：允许事务回滚产生未提交空洞，严禁 seq 重复、回退或提前对外暴露未提交序号。

---

## 三、已提交历史读视图

- **`commitBatch` 原子提交**：关系型实现（`JdbcMessageHistoryRepository`）按表主键升序分块批写（100 条/块），Mongo 实现（`MongoMessageHistoryRepository`）在副本集多文档事务内写序列、块、映射与附件并重试 WriteConflict；发现同身份异指纹或映射与槽位不一致时回滚整笔事务并抛出对应异常。
- **`findCommittedMaxSeq` 读视图钳制**：客户端经 `MessageHistoryQueryServiceImpl.pullMessagesPageBySeqRange(startSeq, endSeq)` 拉取历史时，服务端从同一历史存储读取 `findCommittedMaxSeq` 作为已提交上界，将请求钳制为 `queryEndSeq = min(endSeq, committedMaxSeq)`（被钳制时返回 `completed = false`），杜绝跨库/慢副本视角的跳消息与伪缺口猜测。

---

## 四、群扩散分级、异步扇出与超大群游标轮转

| 群类型 | 判定边界 | 扩散策略 |
| --- | --- | --- |
| `NORMAL_GROUP` | 成员数 ≤ 500（超限在 `GroupMembershipCommandServiceImpl` 事务内自动升格 `SUPER_GROUP`） | 异步写扩散：`INGRESS` 仅写紧凑 `GROUP_FANOUT` 任务（key=`g:{groupId}`）；`GroupFanoutEventListener` 按 `group_member_epoch` 不可变快照分页（200 人/页，带 30s 本地页缓存，多页经 `processMultiPageJob` 续跑），严格先 `advanceUserMaxSeqBatch` 推进成员 `maxSeq`/未读，再按 1,000 条合批投递 `DELIVERY`（key=`g:{groupId}:{memberId}` 打散热点） |
| `SUPER_GROUP` | 成员数 > 500 或显式创建的超级群 | 读扩散：不进 `GROUP_FANOUT` / `DELIVERY`，仅持久化并推进会话 `maxSeq`；辅以 `SuperGroupSeqNudgeService` 异步推送轻量 `SEQ_NUDGE`（`needHistory=false, needUnreadCount=false, needOfflinePush=false`） |

- **超大群游标轮转**：`SuperGroupSeqNudgeService` 按群节流（默认 2,000ms），单轮默认最多扫描 20 页（4,000 人），并通过 `BoundedLocalCache<String, NudgeCursor>` 记录未扫完的下一页游标，在下个节流窗继续向后轮转覆盖全群成员（直至扫描到尾部绕回），消除 2,000+ 成员永久收不到水位提示的问题。

---

## 五、消息撤回叠加层（Mutation Overlay）

`MessageMutationServiceImpl` 遵循“原消息块不可变”原则：校验发送者、会话归属与 2 分钟撤回窗口后，幂等写入 `message_mutation(REVOKED)`；历史查询统一合并 `mutation_overlay` 替换展示内容，并支持客户端按 `(createdAt, mutationId)` 复合游标增量拉取撤回变更。大群撤回将控制事件写入、热未读失效（`invalidateUnreadBatch`）与在线通知派发（`dispatchBatch`）全面批量化，> 16 人群转异步派发。

---

## 六、故障窗口恢复矩阵与条件性 Outbox 边界

### 6.1 故障窗口与恢复语义

| 故障窗口 | 恢复策略与不变量 |
| --- | --- |
| Broker ACK 丢失 | 客户端沿用原 `clientMsgId` 重试；确定性 `serverMsgId` 与 `send-inbox` / 历史映射去重 |
| 历史事务失败 | 事务回滚，不推进热水位、不发布持久投递；保留消费位点重试 |
| 历史已提交、下游发布失败 | 释放未完成 inbox 租约并重放；`commitBatch` 命中原映射复用原 `seq`/快照/`membershipVersion`，下游按稳定身份幂等 |
| 下游已发布、消费位点未提交 | 允许重放产生重复投递事件（由 `postoffice` 投递去重吸收），禁止重复历史或重复未读累加 |
| 确定性毒消息（结构非法 / 异指纹冲突 / 权限拒绝） | 先完成健康前缀，再由 `VerifiedDeadLetterPublishingRecoverer` 确认写入 `.DLT` 后越过并回拨后缀 |
| 系统性依赖故障（DB / Redis / Dubbo 不可用） | 有界重试后暂停受影响分区（`pausePartition`），保留精确恢复位点等待恢复 |
| Redis 故障或 inbox 租约过期 | 不以 Redis 缓存作为历史事实；历史库唯一键与 `payloadFingerprint` 为最终裁决 |
| Kafka 重平衡 | 旧消费者在途事务与新消费者重放交错时，依靠数据库序列表锁与映射唯一键防止重复分号 |
| 历史库主从切换 | 读视图以同一存储 `findCommittedMaxSeq` 为上界，不回退已提交水位 |

### 6.2 条件性 Outbox 演进门槛

当前历史事务提交后仍在 `INGRESS` 消费路径内同步执行视图准备、热状态更新与下游队列发布；当提交后副作用变慢或依赖抖动时可能拖慢同分区消费。是否拆出独立 Transactional Outbox 遵循实测门槛：

1. **先观测再演进**：优先测量提交后耗时（`postmaster_orchestrate` 减去 `history_persist`）、Redis/Dubbo 抖动影响与 `INGRESS` lag；未证实队头阻塞瓶颈前不引入 Outbox。
2. **演进不变量**：若后续实施 Transactional Outbox，须在同一历史事务内持久化事件意图后才允许推进 `INGRESS` 位点；独立 dispatcher 使用稳定事件 ID 维护同会话必要顺序、按租约恢复并确认后标完成，同时配套积压告警与清理策略；瞬时消息继续保留独立处理契约。

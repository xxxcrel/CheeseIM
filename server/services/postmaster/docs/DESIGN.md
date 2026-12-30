# postmaster 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、`INGRESS` 跨会话微批流水线与历史库原子幂等

`IngressEventListener` 以 `batch=true, batchSize=500, groupByKey=false` 消费 `TopicNames.INGRESS`（生产者按 `ConversationIdUtil.buildIngressPartitionKey` 路由规范持久身份至同一分区），整批执行：

```mermaid
flowchart TD
    B["Kafka 批拉取 (≤500)"] --> F["过滤 null & 批内按 serverMsgId / 业务三元组去重保留原始下标"]
    F --> P["群发送权限批量校验 (含已提交重放识别)"]
    P --> H["MessageHistoryRepository.commitBatch (锁序列表 → 判重/指纹 → 分号 → 历史/映射/附件同事务提交)"]
    H --> V["首条单聊建视图 → 发布会话水位"]
    V --> A["单聊 · 按会话分片异步直推"]
    V --> G["普通群 · group-fanout"]
    V --> N["超级群 · SEQ_NUDGE"]
    G --> M["按成员页核权并复用路由"]
    M --> O["postoffice 网关"]
    A --> O
    M -->|符合离线条件| P["offlinepush → postman"]
    A -->|符合离线条件| P
```

### 核心一致性不变量
1. **发送校验与重放**　群发送按群与发送者批量校验。权限变化后，相同指纹的已提交消息仍复用原快照和成员版本。拒收新消息时，`IngressSendRejectionNotifier` 尝试记录拒收结果并向发送者在线推送 `content_type=7004`。
2. **历史事务先提交后可见**：`commitBatch` 事务未提交时禁止推进任何热水位、会话视图或下游投递；事务提交后经 `runPostCommitPipeline` 更新热状态并编排下游，若因后续发布失败触发消费重试，`commitBatch` 命中原映射直接恢复原 `seq`、快照与原版本，不分配第二号。
3. **重放去重**　历史库以消息身份与 `payloadFingerprint` 裁决重复和冲突。网关在连接内做有界去重，重放或重连仍可能产生重复传输，客户端按消息身份合并。

---

## 二、历史事务内会话 `seq` 分配

会话序号统一收口于无状态领域计算器 `ConversationSeqAllocator` 与 `MessageHistoryRepository.commitBatch`：

- **事务持锁定序**：`commitBatch` 在开启事务前完成载荷与指纹准备；进入历史库本地事务后，按规范 `conversationId` 升序补缺并加锁（PostgreSQL `im_conversation_sequence` 行锁），核对批内与库内已有映射及槽位。
- **批内去重与连续分号**：同一批内相同 `(conversationId, senderId, clientMsgId)` 且同指纹只分号一次；`ConversationSeqAllocator.assignBatchSeqs` 基于已锁定上界计算连续区间与各身份序号并校验 `long` 上界溢出，随后与消息槽位、附件元数据和幂等映射同事务原子写入。
- **不变量**：允许事务回滚产生未提交空洞，严禁 seq 重复、回退或提前对外暴露未提交序号。

---

## 三、已提交历史读视图

- **`commitBatch` 原子提交**　`JdbcMessageHistoryRepository` 将序号、消息、映射与附件写入同一 PostgreSQL 事务。身份指纹冲突或映射与槽位不一致时回滚。
- **`findCommittedMaxSeq` 读视图钳制**：客户端经 `MessageHistoryQueryServiceImpl.pullMessagesPageBySeqRange(startSeq, endSeq)` 拉取历史时，服务端从同一历史存储读取 `findCommittedMaxSeq` 作为已提交上界，将请求钳制为 `queryEndSeq = min(endSeq, committedMaxSeq)`（被钳制时返回 `completed = false`），杜绝跨库/慢副本视角的跳消息与伪缺口猜测。

---

## 四、群扩散分级、异步扇出与超大群游标轮转

| 群类型 | 判定边界 | 扩散策略 |
| --- | --- | --- |
| `NORMAL_GROUP` | 默认最多 500 人，超限自动升格 | `ingress` 按群发布 `group-fanout`。`GroupFanoutEventListener` 在一次消费内用内存游标遍历成员页，默认每页 500 人。按页检查群状态和版本，版本变化时取当前授权交集。`deliverGroupBatch` 在页内复用路由，异常交给队列重试。 |
| `SUPER_GROUP` | 成员数 > 500 或显式创建的超级群 | 读扩散：不进 `group-fanout`，仅持久化并推进会话 `maxSeq`；辅以 `SuperGroupSeqNudgeService` 异步推送轻量 `SEQ_NUDGE`（`needHistory=false, needUnreadCount=false, needOfflinePush=false`） |

- **超大群游标轮转**：`SuperGroupSeqNudgeService` 按群节流（默认 2,000ms），单轮默认最多扫描 20 页（4,000 人），并通过 `BoundedLocalCache<String, NudgeCursor>` 记录未扫完的下一页游标，在下个节流窗继续向后轮转覆盖全群成员（直至扫描到尾部绕回），消除 2,000+ 成员永久收不到水位提示的问题。

---

## 五、消息撤回叠加层（Mutation Overlay）

`MessageMutationServiceImpl` 校验发送者、会话归属与撤回窗口后，幂等写入 `im_message_mutation`。历史查询叠加撤回状态，在线尽力推送 `CHAT_REVOKE`。客户端按会话调用 `GET /api/im/conversations/{conversationId}/mutations`，通过复合游标 `(afterCreatedAt, afterMutationId)` 获取变更，即使最高消息序号没有变化也能同步撤回。

---

## 六、故障窗口恢复矩阵与条件性 Outbox 边界

### 6.1 故障窗口与恢复语义

| 故障窗口 | 恢复策略与不变量 |
| --- | --- |
| Broker ACK 丢失 | 客户端沿用原 `clientMsgId` 重试；确定性 `serverMsgId` 与历史映射去重 |
| 历史事务失败 | 事务回滚，不推进热水位、不发布持久投递；保留消费位点重试 |
| 历史已提交、同步建视图或群扇出发布抛错 | 消费重放时按原映射恢复 `seq`、快照与成员版本 |
| 下游已发布、消费位点未提交 | 允许重放和重复传输，历史唯一键防止重复入库 |
| 异步直推已排队、进程退出 | 消费位点可能已提交。未完成的在线或离线提示可能丢失，持久消息由客户端同步补拉 |
| 确定性毒消息（结构非法 / 异指纹冲突 / 权限拒绝） | 先完成健康前缀，再由 `VerifiedDeadLetterPublishingRecoverer` 确认写入 `.DLT` 后越过并回拨后缀 |
| 系统性依赖故障（DB / Redis / Dubbo 不可用） | 有界重试后暂停受影响分区（`pausePartition`），保留精确恢复位点等待恢复 |
| Redis 故障或缓存淘汰 | 不以 Redis 缓存作为历史事实；历史库唯一键与 `payloadFingerprint` 为最终裁决 |
| Kafka 重平衡 | 旧消费者在途事务与新消费者重放交错时，依靠数据库序列表锁与映射唯一键防止重复分号 |
| 历史库主从切换 | 读视图以同一存储 `findCommittedMaxSeq` 为上界，不回退已提交水位 |

### 6.2 条件性 Outbox 演进门槛

`INGRESS` 同步准备首条单聊视图、更新会话水位并发布普通群任务。`deliverBatchAsync` 按会话散列到有界单线程分片，只在分片内串行执行。队列饱和时按 `needOfflinePush` 尝试离线分流。是否拆出独立 Transactional Outbox 取决于实测数据。

1. **先观测再演进**：优先测量提交后耗时（`postmaster_orchestrate` 减去 `history_persist`）、Redis/Dubbo 抖动影响与 `INGRESS` lag；未证实队头阻塞瓶颈前不引入 Outbox。
2. **演进不变量**：若后续实施 Transactional Outbox，须在同一历史事务内持久化事件意图后才允许推进 `INGRESS` 位点；独立 dispatcher 使用稳定事件 ID 维护同会话必要顺序、按租约恢复并确认后标完成，同时配套积压告警与清理策略；瞬时消息继续保留独立处理契约。

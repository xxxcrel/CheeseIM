# postmaster 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、`INGRESS` 跨会话微批流水线与 Inbox 租约

`IngressEventListener` 以 `batch=true, batchSize=500, groupByKey=false` 消费 `TopicNames.INGRESS`（同会话消息由生产者按 `ConversationIdUtil.buildQueueKey` 路由至同一分区），整批收敛为单一 `handleRuns` 流水线：

```mermaid
flowchart TD
    B["Kafka 批拉取 (≤500)"] --> F["过滤旧 READ_RECEIPT & 校验重复 serverMsgId 指纹"]
    F --> P["群发送权限校验 (3s L1 放行缓存 + business 批量回源)"]
    P --> C["批量 claim IngressMessageInboxStore 租约"]
    C --> R["按 canonical conversationId + (chatType, notification) 切分执行段"]
    R --> M["预取缺失 seq 的已落盘 mapping (5 分钟新鲜窗口跳过回查)"]
    M --> S["ConversationSeqAllocator.allocateBatch 批量分配 seq 并绑定 inbox"]
    S --> H["publishBatch(HISTORY) 必须先获 Broker ACK"]
    H --> D["推进热 maxSeq/未读 + 首会话建单聊 + publishBatch(DELIVERY / GROUP_FANOUT / SEQ_NUDGE)"]
    D --> Done["completeBatch 完成段 inbox"]
```

### 核心一致性不变量
1. **权限零越权**：群消息在 `validateGroupSendPermissions` 校验成员与禁言态；3s 有界 L1 缓存仅缓存 `allowed` 决策，拒绝与异常始终透传。批内发现非法消息精确抛出 `BatchMessageProcessingException(earliestDeniedIdx)`，仅隔离该条毒消息入 `.DLT`，不连坐健康前缀。
2. **先持久化后可见**：任何在线投递、群扇出与用户热水位推进，必须严格等待 `HISTORY` 批次取得 Broker ACK 后才执行；同段发布部分失败时，仅释放未完成段的 inbox 租约（已绑定的 `seq` 永久保留不重分配），交由下游幂等重放。
3. **重放免疫**：`IngressMessageInboxStore` 维护单消息单 key Lua 租约（集群 900s TTL），配合历史表唯一键与 `postoffice` 投递去重实现端到端精确幂等。

---

## 二、会话 `seq` 分段预分配状态机

会话序号统一收口于 `ConversationSeqAllocator`（严禁 `INCRBY` 或第二条分配路径）：

- **Redis 状态机**：单 HASH key `im:seq:conv:{conversationId}` 维护 `CURR`、`LAST`、`TIME`、`LOCK`、`LOCK_UNTIL`（数据 TTL 30 天，锁 TTL 3 秒）。
- **Lua 原子扣减**：`allocateBatch` 优先批量通过 `EVALSHA` 扣减预留号段，返回四态之一：`ALLOCATED`（直接命中）、`MISS`（冷会话）、`EXHAUSTED`（号段耗尽）、`LOCKED`（同会话正在扩段）。
- **存储原子扩段**：`MISS`/`EXHAUSTED` 时在 Redis 写入字段级 `LOCK_UNTIL`（不缩短 30 天数据 TTL），调用存储层原子递增（Mongo `findAndModify $inc` / PG & MySQL 单语句原子递增）一次性预留号段（集群默认单聊 `100`、群聊 `500`），写回 Redis 后在 `finally` 立即释放锁。
- **不变量**：允许进程重启产生少量 `seq` 空洞，严格禁止 `seq` 重复或回退；集群模式由 `ConversationSeqAllocatorConfigurer` 强制校验 Redis 就绪。

---

## 三、历史微批持久化与 `durableSeq` 一致性闭环

- **微批落盘**：`HistoryEventListener`（`batchSize=200`）调用 `BlockHistoryPersistenceService.persistBatch`，先写消息体（Mongo `message_block` 100 条/块稀疏 upsert，或 PG/MySQL jOOQ 按主键升序批插），再写 `message_id_mapping`；发现同 `(conversationId, seq)` 对应不同 `serverMsgId` 时回滚整批，拒绝静默裂脑。
- **`durableSeq` 防跳消息**：每批历史落盘成功后，单调推进 Redis `conv:durableSeq:{conversationId}`。客户端经 `HistoryQueryService.findMessagesBySeqRange(startSeq, endSeq)` 拉取历史时，若请求区间超过 `durableSeq`，服务端自动将本次响应钳制为 `coveredEndSeq = min(endSeq, durableSeq)` 且返回 `completed = false`，迫使客户端在历史异步写入追平后重试，杜绝因落盘滞后导致的永久跳消息。

---

## 四、群扩散分级、异步扇出与超大群游标轮转

| 群类型 | 判定边界 | 扩散策略 |
| --- | --- | --- |
| `NORMAL_GROUP` | 成员数 ≤ 500（超限在 `GroupMembershipCommandServiceImpl` 事务内自动升格 `SUPER_GROUP`） | 异步写扩散：`INGRESS` 仅写紧凑 `GROUP_FANOUT` 任务（key=`g:{groupId}`）；`GroupFanoutEventListener` 按 `group_member_epoch` 不可变快照分页（200 人/页，带 30s 本地页缓存），批量推进成员 `maxSeq`/未读，并按 1,000 条合批投递 `DELIVERY`（key=`g:{groupId}:{memberId}` 打散热点） |
| `SUPER_GROUP` | 成员数 > 500 或显式创建的超级群 | 读扩散：不进 `GROUP_FANOUT` / `DELIVERY`，仅持久化并推进会话 `maxSeq`；辅以 `SuperGroupSeqNudgeService` 异步推送轻量 `SEQ_NUDGE`（`needHistory=false, needUnreadCount=false, needOfflinePush=false`） |

- **超大群游标轮转**：`SuperGroupSeqNudgeService` 按群节流（默认 2,000ms），单轮默认最多扫描 20 页（4,000 人），并通过 `BoundedLocalCache<String, NudgeCursor>` 记录未扫完的下一页游标，在下个节流窗继续向后轮转覆盖全群成员（直至扫描到尾部绕回），消除 2,000+ 成员永久收不到水位提示的问题。

---

## 五、消息撤回叠加层（Mutation Overlay）

`MessageMutationServiceImpl` 遵循“原消息块不可变”原则：校验发送者、会话归属与 2 分钟撤回窗口后，幂等写入 `message_mutation(REVOKED)`；历史查询统一合并 `mutation_overlay` 替换展示内容，并支持客户端按 `(createdAt, mutationId)` 复合游标增量拉取撤回变更。大群撤回将控制事件写入、热未读失效（`invalidateUnreadBatch`）与在线通知派发（`dispatchBatch`）全面批量化，> 16 人群转异步派发。

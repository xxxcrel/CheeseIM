# 单聊入站提交与重放

## 范围与假设

一个会话、一个发送者、两个消费者，每次处理一条需要投递的持久消息。初始状态含四条已受理事件，领取顺序任意。事件编号代表不同的 serverMsgId，也是独立的 Inbox 键。固定会话和发送者后，clientMsgId 唯一标识业务身份。

| 事件 | 身份 | 指纹 | 语义 |
| --- | --- | --- | --- |
| 1、2 | A | x | 同内容重试 |
| 3 | A | y | 与 1、2 竞争首次提交，后到的不同指纹被隔离 |
| 4 | B | x | 独立消息，共享会话序号上界 |

历史事务按会话串行，提交后快照持久保留。抽象的下游发布成功表示 Broker 已确认受理，允许重复发布，集合只保留是否成功。活跃租约提前失效、Redis 清空、事务回滚各至多一次，两个消费者合计至多崩溃两次。崩溃后可重新领取，遗留租约可到期。每个消费者同时最多持有一个执行上下文，因此可用其编号表示当前持有者。

不覆盖真实隔离级别、批处理前缀、消费位点提交窗口、分库、群权限、附件、撤回、过期、会话发现和设备送达。分号模型只产生连续号，性质允许空号。

## 动作与实现

| 动作 | 对应实现与抽象 |
| --- | --- |
| Init、Claim | [IngressEventListener](../../server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L1053) 的 claimBatch 和 inboxKey。pending 保留可重放事件，租约释放后重新 Claim |
| Commit | [JdbcMessageHistoryRepository](../../server/infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L208) 的 lockSequenceRows、查映射、assignBatchSeqs 与写入合为一个事务动作。重放取原快照，冲突移除当前事件 |
| Publish、Complete | [IngressEventListener](../../server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L618) 先 publishAll 再 completeBatch。完成与移除可重放事件合并，失去租约的消费者不能完成新持有者的事件 |
| Abort、Expire、RedisLoss | 事务回滚及 releaseBatch、进程崩溃、租约超时和缓存丢失。崩溃清除本地执行上下文，正常配置的历史及映射均保留 |

实现侧已有 [P004IngressAndHistoryIdempotencyTest](../../server/services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/P004IngressAndHistoryIdempotencyTest.java) 覆盖 Redis 丢失、身份冲突和重放恢复。

## 验收性质

- UniqueIdentity、UniqueSeq 分别约束业务身份和历史序号的唯一性。
- MappingConsistent、CommittedBound 检查映射与历史一一对应，序号位于已提交上界内。
- ReplayStable 检查消费者快照与事件身份、指纹及完整历史记录一致。ConflictCannotOverwrite 跨步骤检查历史只增且上界不回退，两者结合唯一性约束保留首次提交的 serverMsgId 和 seq。
- PublishAfterCommit 要求已发布快照存在于历史中。CompleteAfterPublish 要求已完成事件对应的身份及指纹已有发布确认。
- EventuallyPublished 要求最终持续满足 pending 为空且历史与已发布快照集合相等。故障有界，Progress 采用弱公平，假定持续可推进时系统最终执行正常动作，包含租约回收。允许处理结束后停留在终态。

## 反例与结果

故障配置只检查共同的安全性断言。幂等反例跳过 MappingConsistent，以便观察映射丢失后发生的重复写入。两个故障开关仅用于模型对照。

| 配置 | 本次轨迹 | 预期结果 |
| --- | --- | --- |
| IngressBrokenDedup | Claim → Commit → Claim → RedisLoss → Commit | UniqueIdentity 失败，同一身份占用 seq 1、2 |
| IngressBrokenComplete | Claim → Commit → Complete | CompleteAfterPublish 失败，published 仍为空 |

多线程搜索可能返回等价的不同轨迹。脚本以指定不变量和退出码判定。

2026-12-23 本地验证，Temurin 25、TLC 2.19、两个 worker。Ingress.cfg 生成 11,555,714 个状态，遍历 2,587,654 个不同状态，队列剩余 0，耗时 95 秒，安全性和活性检查通过。两项反例均以退出码 12 命中预期不变量，各耗时不足 1 秒。未运行 Java 或中间件集成测试。

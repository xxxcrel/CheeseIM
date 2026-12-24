# infra-queue 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、双后端队列抽象与主题契约

`QueueAdapter` 屏蔽底层传输差异，通过 `cheeseim.queue.type` 切换：
- **`chronicle`（默认，仅单机 `all-in-one`）**：本地 8 分片文件队列，经 `HashMix.shardIndex` 按 key 路由 + `LockSupport` 唤醒，零外部依赖，禁止生产使用。
- **`kafka`（集群生产）**：统一声明 4 个业务主主题与 4 个 `.DLT` 死信主题（共 8 个 topic），`profiles/cluster.yml` 强制 `auto-create-enabled=false` 并在启动期通过 `KafkaTopicConfiguration` 强校验实际分区与副本契约（`replication-factor=3, min.insync.replicas=2, retention=7d`）。

| 主主题 | 集群默认分区 | 分区 Key 策略 | 载荷格式 | 消费组 / 批大小 / 集群并发 |
| --- | ---: | --- | --- | --- |
| `ingress` | 64 | `buildIngressPartitionKey` 按规范会话 ID 分区，瞬时消息缺少规范键时回退 `buildQueueKey` | Protobuf | `postmaster-ingress` / 500 / 8 |
| `group-fanout` | 64 | `g:{groupId}` | JSON（上限 768 KiB） | `postmaster-group-fanout` / 32 / 8 |
| `delivery` | 128 | 单聊会话键；群聊 `g:{groupId}:{memberId}` | Protobuf | `push-delivery` / 200 / 8 |
| `offlinepush` | 64 | `userId` | Protobuf | `push-offline` / 100 / 8 |

- **副本与分区对齐**：单副本消费线程为 `concurrency=8`，因此 `postmaster`/`postbox` 在 64 分区下 HPA 上限对齐为 `8` Pod，`postman` 在 128 分区下对齐为 `16` Pod；进一步水平扩容前需先同步扩 Kafka 分区。
- **`ops-cli` 对齐**：`application-ops.yml` 显式同步 `64/128` 主题分区覆盖，确保生产集群运行 DLT 查询/redrive 时通过启动契约校验。

### 分区扩容约束（`INGRESS` 禁止在线直接扩分区）

- **取模路由风险**：在常规按 key 哈希取模路由下，直接在线增加 `INGRESS` 分区会使同一 `ConversationId` 的新旧消息落入不同分区并被并发消费，破坏单会话处理顺序并加剧序列表锁竞争。因此容量规划应优先依据压测预设目标分区数。
- **受控扩容步骤**：未引入在线迁移协议前，扩分区必须执行「受控停写 → 排空旧分区积压 → 扩容并切换路由 → 恢复写入」；未完成旧流排空前不得放行新流。
- **长期在线扩容前提**：若未来确需零停写扩分区，须先引入固定 Logical Slot、版本化路由、旧写入 fencing 以及 drain/cutover/resume 迁移协议，并保证迁移失败时回落到单一有效路由。

---

## 二、Producer 吞吐调优与 Consumer 稳定性

- **Producer 幂等非阻塞发送**：集群默认 `transactional-send=false` 关闭 2PC，保留 `acks=all` + `enable.idempotence=true` + `retries=Integer.MAX_VALUE`，由下游 Redis inbox 与存储唯一索引兜底精确幂等；透传 `batch.size=128KB`、`linger.ms=5`、`buffer.memory=64MB`、`compression.type=lz4`，支持网关 `sendAsync` 非阻塞接入。
- **Consumer 无停顿重平衡**：`KafkaQueueAdapter.consumerFactory` 默认配置 `isolation.level=read_committed`、`enable.auto.commit=false`、`CooperativeStickyAssignor`（避免滚动发布 Stop-The-World rebalance）、`session.timeout.ms=30000`、`max.poll.interval.ms=300000`；并根据监听器的 `batchIntervalMs` 分档设置 `fetch.min.bytes`（低延迟 4KB / 历史 32KB）与 `fetch.max.wait.ms`。

---

## 三、批消费单条毒消息隔离、位点保护与 `.DLT`

```mermaid
flowchart TD
    Poll["Kafka 批量 Poll (N 条)"] --> Deser["按序解码（遇首个确定性坏载荷截断）"]
    Deser -->|健康前缀非空| Biz["业务 Batch Listener 处理前缀"]
    Biz -->|直接抛出合法 BatchMessageProcessingException| Map["绑定原 ConsumerRecord 的\nBatchListenerFailedException"]
    Biz -->|非 INGRESS 单条终态 NonRetryableQueueFailure| Map
    Biz -->|系统异常 / 越界 / 交错未完成 / 原生绕过| Unindexed["无索引或 BatchFailureMappingException"]
    Biz -->|前缀成功且存在截断坏载荷| MalErr["绑定坏记录的\nBatchListenerFailedException"]
    Deser -->|首条即确定性坏载荷| MalErr
    Map --> EH["INGRESS: IngressBatchErrorHandler\n其他主题: DefaultErrorHandler"]
    MalErr --> EH
    Unindexed --> EH
    EH -->|确定性坏记录且 VerifiedDeadLetterPublishingRecoverer ACK 成功| Isolate["提交前序与坏记录位点\n安全回拨后续记录重放"]
    EH -->|INGRESS 系统/映射/DLT 失败耗尽有界重试| Pause["逐分区校验归属安全回拨\ncontainer.pausePartition 暂停受影响分区\n抛出 IngressBatchConsumptionPausedException"]
    EH -->|非 INGRESS 批/单条耗尽重试| LegacyDLT["沿用 DefaultErrorHandler 转入 <topic>.DLT"]
```

- **严格索引映射与统一 DLT 隔离**：负索引在 `BatchMessageProcessingException` 构造期拒绝；解码遇首个确定性坏载荷即截断，先完成正常前缀再以 `BatchListenerFailedException` 统一经 `VerifiedDeadLetterPublishingRecoverer` 隔离，消除前置直发 DLT 导致的健康记录连坐与重复 DLT；`QueueListenerBeanPostProcessor` 与 `KafkaQueueAdapter` 不解包外层 cause 链、不截断越界下标、不在分组失败时猜测首条，并阻断原生 `BatchListenerFailedException` 绕过映射；非 `INGRESS` 单条批次直接抛出终态 `NonRetryableQueueFailure` 时定位唯一记录保留 0 退避直达 DLT。
- **DLT 确认先于越过**：所有确定性坏记录与坏载荷均由 `VerifiedDeadLetterPublishingRecoverer` 定向发送至 `<topic>.DLT` 同分区并强校验 broker ACK 目标一致；未获得有效 ACK 时不得推进位点。
- **`INGRESS` 位点保护、重平衡安全与分区级暂停恢复**：`IngressBatchErrorHandler` 固定 `isAckAfterHandle=false`，对无索引系统异常、映射异常、DLT 发布失败及可重试单条耗尽执行有界重试；休眠期间发生重平衡撤销或重分配本批分区时立即退出旧批次重试并仅对仍持有分区安全回拨，休眠结束时精确恢复非外部暂停的当前已分配分区（含新分配分区，不解除运维主动暂停）；重试耗尽后仅对受影响分区调用 `container.pausePartition(tp)`（不影响同容器健康分区），通过 `ImMetrics.ingressPartitionPaused` 上报低基数指标，经 `QueueListenerControl.list` 可见且支持 `QueueListenerControl.resume` 从精确恢复位点继续消费；若仍持有分区回拨失败则停止受影响子容器强制从 Broker 位点重载。
- **优雅启停排空**：`QueueListenerBeanPostProcessor` 实现 `SmartLifecycle`，在停机阶段先停止拉取新消息、等待在途批次处理与 `syncCommits=true` 同步提交完成后再退出，避免重复消费与半提交。

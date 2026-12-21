# CheeseIM P0-01 独立代码审查与验收报告

> 过程记录 · 入站消费位点专项验收。现行设计见[架构评估](../ASSESSMENT.md)。

| 项目 | 内容 |
| --- | --- |
| 验收对象 | P0-01（防止批量消费跳过正常消息）当前工作树全部改动 |
| 基准对照 | `HEAD`（`ca5e8e1c`） vs 当前未暂存工作树及未跟踪文件 |
| 整改依据 | [`MILLION_DAU_REMEDIATION.md`](MILLION_DAU_REMEDIATION.md) §1.1、§1.2、P0-01、§6.1、§6.3 |
| 最终结论 | **不通过** |
| 是否建议进入 P0-02 | **否**（存在 3 项阻断级消息可靠性缺陷与 1 项跨主题退避回归，须先修复并完成真实 Broker 回归） |

---

## 1. 最终结论

**判定：不通过。**

原 P0-01 基线缺陷（`IngressEventListener` 跨批冲突跳过前序、`IdentityHashMap` 覆盖同对象首位置、去重/过滤后下标偏移、`BatchMessageProcessingException` 负索引归零、`QueueListenerBeanPostProcessor` 交错分组漏检及原生 `BatchListenerFailedException` 绕过映射）均已修复并通过单测与无重平衡场景下的真实 KRaft Broker 验证。

但在真实嵌入式 KRaft Kafka 4.4.0 Broker 验收及边界探针中，本次新增的队列错误处理路径暴露出 **4 项阻断合并问题**（触发了“正常消息被跳过”、“消费位点无依据推进”、“健康消息被错误隔离”、“暂停后无法可靠恢复”及“跨主题可靠性/退避回归”全部高危红线）：

1. **阻断（P0）**：`IngressBatchErrorHandler.seekPartitions` 未校验分区归属且无逐分区异常隔离。重试休眠期间或 `CommitFailedException` 触发协作重平衡撤销部分分区时，`consumer.seek` 抛出 `IllegalStateException`，中断剩余保留分区的回拨并跳过 `container.pause()`。真实 KRaft Broker 实测（C12）8 条消息仅处理 6 条，`ingress-0@0` 与 `ingress-1@0` 永久丢失且位点被推进至 `2`。
2. **阻断（P0）**：`IngressBatchErrorHandler.sleepWithConsumerHeartbeat` 与 `onPartitionsAssigned` 存在休眠期重平衡状态不一致。重平衡期间新分配给当前消费者的分区会被 `onPartitionsAssigned` 暂停，但 `finally` 仅恢复休眠前快照 `toPause`，重试成功后新分配分区永久处于 `KafkaConsumer.paused()` 饥饿状态而 `container.isPaused()` 为 `false`。真实 KRaft Broker 实测（C13）新接管的 `ingress-0`、`ingress-1` 永久不消费后续消息。
3. **阻断（P0）**：`KafkaQueueAdapter.subscribeBatch` 在执行业务 `handler.handle` 前即同步直发损坏记录到 `.DLT`。真实 KRaft Broker 实测（C14）在非 `INGRESS` 主题（`DELIVERY`）中，批次 `[healthyA, malformed]` 遇瞬时 DLT 故障恢复时，从未进入 `handler` 的健康记录 `healthyA` 被连坐送入 `delivery.DLT`；在 `INGRESS` 主题中，多分区/重试场景对单条损坏记录产生 2–3 份重复 DLT 污染（C02、C06）。
4. **高危（P1）**：`KafkaQueueAdapter.createBatchDefaultErrorHandler` 将非 `INGRESS` 批处理的 0 退避条件收窄为必须存在 `BatchListenerFailedException`，破坏了 `OfflinePushEventListener.onBatch` 单条批次直接抛出 `OfflinePushDeliveryException(TERMINAL_FAILED)` 的快路径，实测（C10）由 0 次额外重试退化为全量退避重试。

此外，`server/build.gradle:543-544` 全局排除了 `log4j-api` / `log4j-core`，导致 `spring-kafka-test` 自带的 `EmbeddedKafkaKraftBroker` 无法在 `./gradlew --offline :infra-queue:test` 中直接启动（`NoClassDefFoundError: org/apache/logging/log4j/LogManager`），致使仓库内原有 P0-01 队列测试全部停留在 A/B 层（Mockito + `MockConsumer`），未能暴露上述 C 层真实重平衡缺陷。

---

## 2. 修改范围与新增复杂度统计

### 2.1 工作树改动清单（P0-01 相关）

| 类别 | 文件 | 变更 | 行数统计 |
| --- | --- | --- | --- |
| 生产代码 | [BatchMessageProcessingException.java](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/queue/BatchMessageProcessingException.java) | 修改 | 78 行（+24/-7） |
| 生产代码 | [BatchFailureMappingException.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/processor/BatchFailureMappingException.java) | 新增（未跟踪） | 15 行 |
| 生产代码 | DltPublishFailureException.java（原 `server/infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/DltPublishFailureException.java`） | 新增（未跟踪） | 44 行 |
| 生产代码 | [IngressBatchConsumptionPausedException.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchConsumptionPausedException.java) | 新增（未跟踪） | 96 行 |
| 生产代码 | [IngressBatchErrorHandler.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java) | 新增（未跟踪） | 648 行 |
| 生产代码 | [VerifiedDeadLetterPublishingRecoverer.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/VerifiedDeadLetterPublishingRecoverer.java) | 新增（未跟踪） | 90 行 |
| 生产代码 | [KafkaQueueAdapter.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java) | 修改 | 673 行（+221/-36） |
| 生产代码 | [QueueListenerBeanPostProcessor.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/processor/QueueListenerBeanPostProcessor.java) | 修改 | 375 行（+46/-18） |
| 生产代码 | [IngressEventListener.java](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) | 修改 | 1,228 行（+256/-124） |
| 测试代码 | [BatchMessageProcessingExceptionTest.java](../../../common/common-core/src/test/java/com/cheeseocean/im/common/core/queue/BatchMessageProcessingExceptionTest.java) | 新增（未跟踪） | 63 行 |
| 测试代码 | [QueueListenerBeanPostProcessorTest.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/config/QueueListenerBeanPostProcessorTest.java) | 修改 | 447 行（+270） |
| 测试代码 | [KafkaQueueAdapterP001Test.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Test.java) | 新增（未跟踪） | 947 行 |
| 测试代码 | [KafkaQueueAdapterLiveContainerP001Test.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterLiveContainerP001Test.java) | 新增（未跟踪） | 647 行 |
| 测试代码 | [IngressCanonicalBatchTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressCanonicalBatchTest.java) | 修改 | +376/-9 |
| 测试代码 | [IngressCrossConversationBatchTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressCrossConversationBatchTest.java) | 修改 | +89 |
| 独立验收测试 | [IngressP001AcceptanceTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressP001AcceptanceTest.java) | 本轮新增 | 569 行 |
| 模块文档 | `common-core/ARCH.md`、`infra-queue/ARCH.md`、`infra-queue/docs/DESIGN.md`、`postmaster/ARCH.md` | 修改 | +40/-11 |

- 生产代码净增：5 个未跟踪新类（893 行）+ 4 个核心类净增 362 行，合计约 **1,255 行净增生产代码**，其中仅 `IngressBatchErrorHandler` 单类占 648 行（约 52%）。
- 仓库工作树中另有与 P0-01 无关的已有改动（`docs/DEPLOYMENT.md`、`docs/INDEX.md`、`server/docs/architecture/ASSESSMENT.md`、`server/docs/architecture/MILLION_DAU_REMEDIATION.md`、`start.py`），本轮全部保留未动。

---

## 3. 全链路追踪与原始故障修复判定

### 3.1 消费链路 8 项核心核查结论

| # | 核查问题 | 结论 | 源码定位与执行证据 |
| --- | --- | --- | --- |
| 1 | 原始位置经反序列化、过滤、分组、去重、claim、群权限后能否准确还原？ | **业务层与单分区通过；多分区含坏字节时有提前写 DLT 副作用** | `IngressEventListener.java:233-243,772-805` 用 `IndexedMessage` 绑定原始下标，移除 `IdentityHashMap`；`QueueListenerBeanPostProcessor.java:281-342` 严格校验 `groupByKey=false/true` 下标及全局前序；`KafkaQueueAdapter.java:229-270` 通过 `originalIndices` 映射回原 `ConsumerRecord`（C01、C02、场景 01–16 通过）。 |
| 2 | 是否存在正常消息未处理但消费位点已推进的路径？ | **存在（阻断）** | 正常无重平衡路径下不存在；但重平衡撤销部分分区时，`IngressBatchErrorHandler.java:419,633-637` 的 `seekPartitions` 对已撤销分区 `consumer.seek` 抛 `IllegalStateException`，跳过其余保留分区的 `seek` 与 `container.pause()`，保留分区跳过未处理记录并推进位点（C08、C11、C12 实测复现）。 |
| 3 | 是否存在异常包装后重新提取错误索引的路径？ | **已阻断** | `BatchMessageProcessingException.java:75` 仅接受直接抛出实例；`QueueListenerBeanPostProcessor.java:284,308` 仅捕获直接 `BatchMessageProcessingException`；`KafkaQueueAdapter.java:247-277` 仅映射直接抛出且校验 cause 不含原生 `BatchListenerFailedException`；`IngressBatchErrorHandler.java:519-527` 仅剥离 `ListenerExecutionFailedException`。 |
| 4 | 是否存在系统级异常导致整批健康消息进入 DLT 的路径？ | **`INGRESS` 已阻断；非 `INGRESS` 存在新回归** | `INGRESS` 装配 `IngressBatchErrorHandler`（`isAckAfterHandle=false`），系统异常耗尽后暂停容器不写 DLT（C03 通过）。但非 `INGRESS` 主题（如 `DELIVERY`）若批内含反序列化坏字节且 `publishMalformedRecordToDlt` 瞬时失败，则 `FallbackBatchErrorHandler` 在 DLT 恢复后将整批未执行健康记录拖入 `.DLT`（C14 实测复现）。 |
| 5 | 是否存在 DLT 发布失败但原始 offset 已提交的路径？ | **无重平衡时已阻断** | `VerifiedDeadLetterPublishingRecoverer.java:36-89` 强制等待 broker ACK 并校验目标 topic 与 partition；`IngressBatchErrorHandler.java:219-263` 仅在 DLT ACK 后调用 `commitOffsets`（C01 Step2、C03 `wrong-dlt-ack-part`、C04 验证通过）。 |
| 6 | 是否存在暂停后无法恢复、无限重试、死循环或消费线程泄漏？ | **存在分区永久饥饿（阻断）；无无限重试与线程泄漏** | 重试休眠期重平衡分配新分区时，`IngressBatchErrorHandler.java:108-123` 暂停全部分区，但 `480-492` 仅恢复旧集合 `toPause`，新分区永久暂停且 `container.isPaused()==false`（C09、C13 实测复现）。常规暂停可通过 `KafkaControlledSubscription.resume()`（`KafkaQueueAdapter.java:328-331`）可靠恢复；所有重试循环均受 `FixedBackOff` 有界约束。 |
| 7 | 是否影响其他 topic、单条消费、Chronicle 和已有重试策略？ | **影响 `OFFLINE_PUSH` 单条批次与非 `INGRESS` 含坏字节批次** | Chronicle 未改动；单条消费沿用 `createErrorHandler` 未回归；但 `createBatchDefaultErrorHandler`（`KafkaQueueAdapter.java:591-603`）导致 `OfflinePushEventListener.onBatch(size==1)` 抛出 `NonRetryableQueueFailure` 时丧失 0 退避快路径（C10 实测复现）；`DELIVERY` 遇坏字节 DLT 瞬时失败会连坐健康记录（C14）。 |
| 8 | 是否存在租约泄漏、错释放其他 owner 租约、已完成消息重复执行或稳定 seq 丢失？ | **未发现租约泄漏或错释放；存在一次冗余 `releaseBatch` 调用风险** | `RedisIngressMessageInboxStore.java:162-241` 的 Lua 脚本严格校验 `owner == ARGV[1]` 与 `status == 'PROCESSING'`，且 `releaseLua` 保留 `assignedSeq`；`IngressEventListener.java:930-975` 遵守 `ownerToken`。但 `acquireClaims` 在 `releaseBatch(trailingAcquiredKeys)` 抛异常后会进入外层 `catch` 再次调用 `releaseBatch(currentRequestedKeys)`，复用异常实例时触发 `IllegalArgumentException: Self-suppression not permitted`（场景 14 实测发现）。 |

### 3.2 原始基线故障修复判定

| 原始 P0-01 故障 | 状态 | 依据 |
| --- | --- | --- |
| 同分区 `[A, B(冲突), C]` 跳过 A | **已修复** | `IngressP001AcceptanceTest` 场景 01、真实 KRaft Broker C01 |
| `[A, A, B(冲突)]` 将第二个 A 误报为 B | **已修复** | `IngressP001AcceptanceTest` 场景 02/04/05（同对象与独立反序列化副本均报下标 2） |
| `null` / 旧 `READ_RECEIPT` / 坏字节 / 冲突混合下标漂移 | **位置映射已修复；坏字节存在重复 DLT** | 场景 03、C02（下标与位点准确，但多分区坏字节重复入 DLT） |
| 负索引钳制归零与越界下标截断 | **已修复** | `BatchMessageProcessingExceptionTest`、C03 `oob` |
| 原生 `BatchListenerFailedException` 绕过映射 | **已修复** | `KafkaQueueAdapterP001Test`、C03 `native-bypass` |
| `INGRESS` 系统异常整批进 DLT 或隐式 ACK | **常规路径已修复；重平衡路径引入新阻断缺陷** | C03 `sys-error` 通过；C12、C13 暴露重平衡新缺陷 |

---

## 4. 业务正确性验收结果（16 个场景）

测试入口：[IngressP001AcceptanceTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressP001AcceptanceTest.java)（使用真实 `IngressEventListener`、严格 `ownerToken`/终态/租约校验的内存 `StrictStatefulInbox` 与真实 Protobuf/JSON 编解码）。

| 编号 | 场景 | 结果 | 关键核对证据（HISTORY / DELIVERY / inbox / seq / 未读 / 下标 / 重放） |
| --- | --- | --- | --- |
| 01 | `[A, B, C]`，B 与已有 inbox 指纹冲突 | 通过 | `failedIndex=1`（nonRetryable）；A 完成 HISTORY/DELIVERY（seq=2）、u2 未读 `[1,2]`、`inbox(A)=COMPLETED`；C 释放（seq=0）；重放 C 后 seq=3、u2 未读 `[1,2,3]`；`crossConv=false/true` 均通过 |
| 02 | `[A, A, B]`，B 冲突 | 通过 | `failedIndex=2`；A 仅发布 1 次 HISTORY/DELIVERY（seq=2），未读仅增加 1 次 |
| 03 | `[null, 旧回执, A, A, B, C]`，B 冲突 | 通过 | `failedIndex=4`；旧回执未入 inbox；A 仅发布 1 次（seq=1），C 释放（seq=0）后重放完成 |
| 04 | 同一个 Java `Message` 实例重复出现 | 通过 | `[a1, a1, conflictB]` 报 `failedIndex=2`；[IngressCanonicalBatchTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressCanonicalBatchTest.java) 另验证同实例在权限拒绝/缺失 ID/冲突阶段均报首次下标且 `claimBatch` 仅 1 次 |
| 05 | 独立反序列化的相同业务消息重复出现 | 通过 | `[a1, a2, conflictB]` 报 `failedIndex=2`，HISTORY/DELIVERY/未读均仅 1 份 |
| 06 | A 已完成，B 冲突 | 通过 | `failedIndex=1`；A 无重复 HISTORY/DELIVERY 发布；C 释放并重放成功 |
| 07 | A 持有其他 owner 有效租约，B 冲突 | 通过 | `claimBatch` 首轮返 `IN_PROGRESS`，断言另一 owner 租约未被当前节点误释放；另一 owner 完成 A 后次轮精准报 `failedIndex=1`，C 释放并重放 |
| 08 | A 的 HISTORY 发布失败，B 冲突 | 通过 | 上抛 `IllegalStateException` 且 `BatchMessageProcessingException.unwrap==null`；A 释放保留 `seq=1`，C 释放 `seq=0`；恢复后重放复用 `seq=1`（`allocateBatch` 共 1 次）并完成 A，再报 B(1)，C 重放完成 |
| 09 | A 的 DELIVERY 发布失败，B 冲突 | 通过 | 同 08，上抛系统异常无索引；重放复用 `seq=1` 并精准隔离 B(1)，C 完成 |
| 10 | A 的 `completeBatch` 响应丢失，B 冲突 | 通过 | 上抛系统异常无索引；Redis 侧已落 `COMPLETED` 且 `catch` 中 `releaseBatch` 不破坏终态；整批重放不重复发布 A，直接报 B(1)，C 完成 |
| 11 | 前序权限拒绝，后序指纹冲突 | 通过 | 群 `crew-1` 禁言成员（idx=2）早于 `C-conflict`（idx=5）与空 ID（idx=6）；先完成 `[ok1, okg]`（含 `GROUP_FANOUT`），精准报 `failedIndex=2`，跳过 `crew-2` 无效权限 RPC |
| 12 | 多会话交错，多个确定性错误 | 通过 | 依次重放剩余段精确收敛：`failedIndex=2 -> 1 -> 0 -> 0`，无健康前序跳过 |
| 13 | `claimBatch` 部分/乱序/空列表/空元素返回 | 通过 | 4 种契约违例全部上抛系统异常（`unwrap==null`），已获租约全部释放（`seq=0`），0 发布 |
| 14 | `releaseBatch` 抛出异常 | **通过（暴露次级隐患）** | 冲突后释放尾项失败升级为系统异常（不吐出索引 1）；前序发布失败且清理失败时清理异常挂于 `suppressed`。实测暴露复用同一异常实例时 `acquireClaims` 二次调用 `releaseBatch` 触发 `Self-suppression not permitted` |
| 15 | `crossConversationBatchEnabled` 开/关 | 通过 | 场景 01 与场景 16 在 `false/true` 两种模式下业务结果、下标、inbox 与重放语义一致 |
| 16 | 最大正常批次 500 条（下标 0/250/499 冲突） | 通过 | 两种模式 × 3 个冲突位置（共 6 组）：`[0, conflictIdx)` 全部完成并发布，`(conflictIdx, 500)` 全部释放并在尾批重放后补齐至 500 条 |

---

## 5. Kafka 真实位点验收（证据分层与位点变化表）

### 5.1 三层证据界定

| 证据层级 | 覆盖载体 | 状态与说明 |
| --- | --- | --- |
| **A 层（Mockito 单元测试）** | `KafkaQueueAdapterTest`、`KafkaQueueAdapterP001Test`、`QueueListenerBeanPostProcessorTest`、`BatchMessageProcessingExceptionTest` | 全量通过（共 135 个单测含 `common-core` 72 + `infra-queue` 63），仅验证单测桩件逻辑 |
| **B 层（真实 Spring Container + `MockConsumer`）** | `KafkaQueueAdapterLiveContainerP001Test`（7 用例）+ 本轮 `RebalanceDefectProbeRunner`（C08/C09/C11） | 原 7 用例通过；新增重平衡/所有权变更探针 C08/C09/C11 **全部复现严重缺陷** |
| **C 层（真实嵌入式 KRaft Kafka 4.4.0 Broker + `AdminClient` 位点查询）** | 本轮隔离环境运行 `EmbeddedBrokerP001Runner`（C01–C07）与 `RealBrokerRebalanceAndPerfProbe`（C12–C14） | **已完成实测**（因 `server/build.gradle:543-544` 排除 `log4j-api`，隔离运行器在独立类路径补充 2 个最小 SLF4J 桥接类启动真实 Kafka 4.4.0 KRaft Broker，未连接用户环境任何外部中间件） |

### 5.2 核心场景 C01 真实 Broker 位点变化表

配置：真实 KRaft Kafka 4.4.0 Broker + 真实 `KafkaQueueAdapter` + 真实 `IngressEventListener` + 状态化 `ConcurrentStatefulInbox`，消费组 `c01-core-*`，分区 `ingress-0` 写入 `core-A@0`、`core-B(冲突)@1`、`core-C@2`。全部位点由 `AdminClient.listConsumerGroupOffsets` 实时读取。

| 阶段 | 注入事件 / 业务状态 | Broker 实测已提交位点 (`ingress-0`) | `ingress.DLT-0` 实测记录 | 业务发布与容器状态 | 判定 |
| --- | --- | ---: | --- | --- | --- |
| 初始 | 写入 A@0、B@1、C@2 | `0` | 空（0 条） | A 尚未完成，卡在 HISTORY 发布门闩 | 通过（未越过 0） |
| 阶段 1 | 放行 A 完成 HISTORY/DELIVERY/inbox；B 触发确定性冲突，但注入 DLT 写入失败 | `1` | 空（0 条） | `historyIds=[core-B, core-A]`，容器重试 2 次后暂停（`paused=true`） | 通过（A 提交至 1，未越过 B） |
| 阶段 2 | 恢复 DLT 并调用 `control.resume()`；B 写 DLT 成功；C 投递阶段模拟进程故障 | `2` | 1 条：仅 `core-B`（原 payload 字节与 `DLT_ORIGINAL_TOPIC/PARTITION/OFFSET=ingress/0/1` 全部一致） | 容器因 C 故障重试耗尽后暂停 | 通过（DLT ACK 后才推进至 2） |
| 阶段 3 | 关闭 `app1`，同 `groupId` 启动全新容器 `app2`，放行 C | `3` | 仍为 1 条（仅 `core-B`） | `countA_history=1`、`countA_delivery=1`、`countC_delivery=1`（C 的 HISTORY 传输重放经 inbox 幂等，DELIVERY 仅 1 次） | 通过（重启只补 C，A 零业务重复） |

### 5.3 其余 C 层真实 Broker 场景实测结果

| 编号 | 场景 | Broker 位点 / DLT 实测结果 | 判定 |
| --- | --- | --- | --- |
| C02 | 坏字节 + 业务冲突 + 多分区（`p0:[mal,a,bad,c]`, `p1:[a,bad,c]`） | 位点 `p0=7(+4), p1=3(+3)`，4 条健康记录全部处理；但 `ingress.DLT-0` 收到 **2 份重复 `k-mal`**（`[k-mal, k-mal, k-p0bad]`） | **缺陷（重复 DLT）** |
| C03 | 越界下标(99) / 原生 `BatchListenerFailedException` / 系统异常 / DLT ACK 返回错误分区(0≠2) | 4 项均保持真实 Broker 位点不变（`0/2/4/6`），0 误入 DLT，容器均暂停；修复后 `resume()` 全部恢复推进（`2/4/6/8`） | 通过 |
| C04 | DLT 发布 ACK 后、`commitSync(base+2)` 超时失败并重启同 `groupId` | `commitSync` 失败后容器暂停，Broker 位点停在 `base+1=8`（A 已提交、B 未越过）；重启后推进至 `10`，`completed=[c04-A, c04-C]`，A 无重复（DLT 含 2 份 B，属 at-least-once 允许重复） | 通过 |
| C05 | 暂停期间加入第 2 个健康消费者触发真实重平衡 | `app1` 暂停时 Broker 位点保持 `(10,3,8)` 未推进；`app2` 加入后接管 `p2` 并完成 `r-2`；`app1` 恢复后完成 `r-0, r-1`，3 分区位点全部 `+1` | 通过 |
| C06 | 批内 `[A, malformed, C]` 且 A 瞬时重试 2 次后成功 | `ingress.DLT-0` 写入 **3 份重复 `k-mal`**（offsets `[6, 7, 8]`） | **缺陷（重复 DLT）** |
| C07 | `concurrency=2`，仅 `p0` 系统异常耗尽 | 容器暂停后向健康分区 `p1/p2` 发新消息 1.5s 内 **0 条被消费**（`healthyProcessed=[]`，`p1/p2` 位点冻结） | **容量风险（整容器连坐）** |
| C10 | `OFFLINE_PUSH` 单条批抛 `NonRetryableQueueFailure` | `extraRetryInvocations=3`（HEAD 为 `0`） | **不通过（跨主题退避回归）** |
| C12 | 重试休眠期加入 `c2` 触发真实重平衡撤销 `ingress-2/3` | `IngressBatchErrorHandler` 抛 `IllegalStateException: No current assignment for partition ingress-2`；`c1Paused=false`，**`m-0-0` 与 `m-1-0` 永久丢失**，Broker 位点全部推进至 `2`（6/8 处理） | **不通过（真实数据丢失）** |
| C13 | 重试休眠期关闭 `c2` 触发真实重平衡将 `ingress-0/1` 分配给 `c1` | `c1` 重试成功后 `c1Paused=false` 且持有全部 4 分区，但发往 `ingress-0/1` 的 `after-rebal-p0/p1` **永久不被消费**（`starvedNewPartitions=[after-rebal-p0, after-rebal-p1]`） | **不通过（分区永久饥饿）** |
| C14 | 非 `INGRESS`（`DELIVERY`）`[healthyA, malformed]` DLT 瞬时失败 2 次后恢复 | `handlerReceived=[]`，`delivery.DLT-0` 收到 `[k-healthyA, k-malformed]`（**从未执行的健康记录被拖入 DLT**） | **不通过（健康记录误隔离）** |

---

## 6. 尚未验证的场景

以下场景在当前隔离单机验收环境中未执行，须在准生产多节点集群阶段补测：

1. **真实多 Broker 集群网络分区 / Leader 切换 / `min.insync.replicas=2` 下的 DLT 写入降级与 `acks=all` 超时边界**（嵌入式单 Broker 的 `replication.factor=1`、`min.isr=1`）。
2. **真实 Redis Cluster（跨槽 Lua pipeline）+ PostgreSQL 联调下的 `RedisIngressMessageInboxStore` 租约过期竞争与长 GC 停顿**（本轮 `RedisIngressMessageInboxStore` 基于源码审查与现有单测，未接入真实 Redis Cluster）。
3. **开启 2PC 事务发送（`cheeseim.queue.kafka.transactional-send=true` 且 `allowNonTransactional=false`）时，长事务超时对 `VerifiedDeadLetterPublishingRecoverer` 与消费者 `read_committed` LSO 阻塞的真实影响**。
4. **长时间运行（24h）+ 多次滚动发布期间的消费者线程与 `retryStates` 内存监控**。

---

## 7. 新引入的可靠性风险

本次改动在修复原基线缺陷的同时，新引入 **7 项可靠性、可用性与测试基建风险**（其中 4 项构成合并阻断，完整详情见 [§11 阻断合并的问题清单](#11-阻断合并的问题清单)）：

| 编号 | 严重等级 | 是否阻断合并 | 风险点 | 触发位置 |
| --- | --- | --- | --- | --- |
| #1 | P0 | **是（见 §11）** | 重平衡撤销部分分区时 `seekPartitions` 崩溃导致保留分区跳过消息并丢失 | `IngressBatchErrorHandler.java:412-436,633-637` |
| #2 | P0 | **是（见 §11）** | 重试休眠期重平衡分配新分区后永久处于暂停饥饿状态 | `IngressBatchErrorHandler.java:108-123,438-493` |
| #3 | P0 | **是（见 §11）** | 反序列化坏字节前置直发 `.DLT` 导致非 `INGRESS` 健康记录连坐入 DLT 及 `INGRESS` 重复 DLT | `KafkaQueueAdapter.java:229-243,385-491` |
| #4 | P1 | **是（见 §11）** | `OFFLINE_PUSH` 单条批次终态失败丧失 0 退避快路径（跨主题回归） | `KafkaQueueAdapter.java:591-603` |
| #5 | P1 | 否（容量与可用性风险） | `concurrency > 1` 时单分区故障触发整容器级暂停，连坐同节点全部健康分区 | `IngressBatchErrorHandler.java:434` |
| #6 | P2 | 否（次级缺陷） | `IngressEventListener.acquireClaims` 释放异常二次调用与自抑制风险 | `IngressEventListener.java:933-975` |
| #7 | P2 | 否（测试基建缺口） | `EmbeddedKafkaKraftBroker` 在 Gradle 离线单测中被全局 `log4j-api` 排除阻断 | `server/build.gradle:543-544` |

以下列出非合并阻断类风险（#5–#7）的完整定位、复现证据与修复方案：

### 风险项 #5（P1-运维与容量）：`concurrency > 1` 时单分区故障触发整容器级暂停，连坐同节点全部健康分区

- **严重等级**：P1（百万 DAU 可用性风险）
- **文件路径及行号**：[IngressBatchErrorHandler.java:434](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L434)（`container.pause()`）
- **触发条件**：`postmaster` 实例配置 `concurrency > 1`（集群 profile 按 64 分区多并发消费），单一分区因 DLT/映射/可重试异常耗尽重试。
- **实际后果**：Spring Kafka 传入 `handleBatch` 的 `container` 是父级 `ConcurrentMessageListenerContainer`（`thisOrParentContainer`），调用 `container.pause()` 会一次性暂停该 Pod 全部并发线程与全部已分配分区，且保持消费组成员心跳不触发重平衡，导致同 Pod 上十余个健康分区全部停摆。
- **复现证据**：真实 KRaft Broker（C07，`concurrency=2`）：`p0` 耗尽后，发往健康分区 `p1/p2` 的新消息 1.5s 内 0 条被消费，位点完全冻结。
- **最小修复方案**：仅暂停受影响分区（对 `recoveryOffsets.keySet()` 逐个调用 `container.pausePartition(tp)`），并同步扩展 `QueueListenerControl` 与告警指标以支持单分区暂停可见性与恢复（或明确停机交出健康分区重平衡）。
- **对应回归测试**：真实 Broker `concurrency=2` 用例，断言 `p0` 暂停期间 `p1/p2` 持续正常消费并提交位点。

### 风险项 #6（P2）：`IngressEventListener.acquireClaims` 释放异常二次调用与自抑制风险

- **严重等级**：P2
- **文件路径及行号**：[IngressEventListener.java:933-975](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L933-L975)
- **触发条件**：`acquireClaims` 发现冲突后调用 `releaseBatch(trailingAcquiredKeys, ownerToken)` 抛异常，进入 `catch` 后再次调用 `releaseBatch(currentRequestedKeys, ownerToken)`。
- **实际后果**：在 Redis 不可用时额外多打一次必败的 pipeline，且若异常对象被复用，`exception.addSuppressed(releaseFailure)` 抛出 `IllegalArgumentException: Self-suppression not permitted` 掩盖原始异常。
- **复现证据**：`IngressP001AcceptanceTest` 场景 14 首次运行实测抛出 `java.lang.IllegalArgumentException: Self-suppression not permitted`。
- **最小修复方案**：`trailingAcquiredKeys` 释放失败时，仅释放尚未释放的 `prefixAcquiredKeys`（排除已尝试的 `trailingAcquiredKeys`），并在 `addSuppressed` 前判断 `releaseFailure != exception`。
- **对应回归测试**：在 `IngressP001AcceptanceTest` 场景 14 复用单异常实例或验证 `releaseBatch` 调用次数，断言单次释放失败不重复释放已失败键且不抛 `IllegalArgumentException`。

### 风险项 #7（P2）：`EmbeddedKafkaKraftBroker` 在 Gradle 离线单测中被全局 `log4j-api` 排除阻断

- **严重等级**：P2（测试基建缺口）
- **文件路径及行号**：[server/build.gradle:543-544](../../../build.gradle#L543-L544)
- **触发条件**：在 `:infra-queue:test` 中直接使用项目已引入的 `spring-kafka-test` `EmbeddedKafkaKraftBroker`。
- **实际后果**：Kafka 4.4.0 `LoggingController.<clinit>` 调用 `org.apache.logging.log4j.LogManager.getLogger` 抛出 `NoClassDefFoundError`，导致仓库 CI 无法运行 C 层真实 Broker 回归，只能退回 `MockConsumer`。
- **复现证据**：在 `:infra-queue:test` 启动 `EmbeddedKafkaKraftBroker` 时 `LoggingController.<clinit>` 直接报错 `java.lang.NoClassDefFoundError: org/apache/logging/log4j/LogManager`。
- **最小修复方案**：仅在 `testRuntimeOnly`（或集成测试源集）放开 `log4j-api` + `log4j-to-slf4j`（不引入 `log4j-core`，保持生产运行零 Log4j 实现），将 C01–C14 纳入真实 Broker 回归集。
- **对应回归测试**：在 `:infra-queue:test` 运行嵌入式 KRaft Broker 回归集并验证零跳过通过。

---

## 8. 过度设计专项审查表

| 组件 / 机制 | 代码量 | 解决的具体故障 | 能否复用现有机制 / 存在问题 | 裁定 |
| --- | ---: | --- | --- | --- |
| `IngressBatchErrorHandler` | 648 行 | 阻止 `INGRESS` 无索引/映射/DLT 失败走 `FallbackBatchErrorHandler` 整批进 DLT 或隐式提交 | **明显过度自研**。重复实现了 Spring Kafka 的 `FailedBatchProcessor`、`SeekUtils.seekPartitions`、`ErrorHandlingUtils.retryBatch`、`FailedRecordTracker` 与 `BackOffHandler`，反而在重平衡 `seek`（C12）与新分区 `resume`（C13）上引入 Spring Kafka 原本已解决的严重缺陷。完全可复用 `FailedBatchProcessor`（自定义仅暂停不写 DLT 的 fallback `CommonErrorHandler`）或 `SeekUtils` + `ErrorHandlingUtils`，将实现压缩至 ~150–200 行并消除状态重复维护。 | **简化（重构复用 Spring Kafka 原语）** |
| `VerifiedDeadLetterPublishingRecoverer` | 90 行 | 阻止 `DeadLetterPublishingRecoverer` 默认 `verifyPartition=true` 在元数据超时时静默将分区降级为 `null`，并强校验 ACK 元数据目标一致 | Spring Kafka 未内置 `RecordMetadata` 目标分区强校验，保留该子类有必要；但 `metadata != null` 放行了 `null` 元数据，且与 `KafkaQueueAdapter.publishMalformedRecordToDlt` 重复实现了一套 ACK 校验。 | **保留并精简** |
| `DltPublishFailureException` | 44 行 | 仅标记 `publishMalformedRecordToDlt` 失败以便映射到 `"DLT_PUBLISH_FAILED"` | 仅由前置坏字节旁路抛出，且仅被 `classifyUnindexedReason` 字符串分类消费。若坏字节统一改为经 `BatchListenerFailedException` -> `VerifiedDeadLetterPublishingRecoverer` 隔离，该异常与 ~135 行手动头拷贝/发送代码整体冗余。 | **删除** |
| `BatchFailureMappingException` | 15 行 | 明确阻断越界、交错分组未完成前序与原生 `BatchListenerFailedException` 绕过 | 非 `BatchMessageProcessingException` 且非 `NonRetryableQueueFailure`，语义清晰、成本极低。 | **保留** |
| `IngressBatchConsumptionPausedException` | 96 行 | 携带 `topic`/`group`/`recoveryOffsets`/`attempts`/`reason` 便于日志与排障 | `IngressBatchErrorHandler.lastPauseException` 仅被单测读取，尚未接入监控指标或 `QueueListenerControl`；若不上报控制面/指标，可精简 `sortedCopy` 等辅助逻辑。 | **简化** |
| `BatchMessageProcessingException` 改动 | 78 行 | 构造期拒负索引、禁止从外层 cause 链解包旧索引 | 最小必要变更，语义边界清晰。 | **保留** |
| `QueueListenerBeanPostProcessor` 改动 | 375 行 | `groupByKey=true` 交错分组前序校验、越界拒绝；`groupByKey=false` 越界拒绝 | 解决真实分组映射缺陷；`groupByKey=false` 越界校验与 `KafkaQueueAdapter` 有轻微重复，但同时保护了 Chronicle 后端，可保留。 | **保留** |
| `IngressEventListener` 新增 6 个内部 record | ~40 行 | 替代 `IdentityHashMap` 并消除两处递归 `handle(msgs.subList(...))` | 1) `UniqueIngressEntry.originalIndices`（`List<Integer>`）全程写入但**从未读取**，属于无效分配；2) `validateGroupSendPermissions` 重复校验 `groupId`/`senderId` 空值（`prepareUniqueBatch` 已拦截）。其余 5 个 record 清晰支撑单遍非递归管线。 | **简化（删除 `originalIndices` 字段与重复空值校验）** |
| `KafkaQueueAdapterP001Test` 与 `KafkaQueueAdapterLiveContainerP001Test` | 1,594 行 | 覆盖映射、DLT 失败、暂停恢复等路径 | `AssembledBatchContainer.dispatch`（~120 行）手工复刻了 `ListenerConsumer` 错误调用循环，无法发现真实容器与重平衡缺陷；`LogBackedMockConsumer` 同样绕过了真实协调器重平衡，导致 C12/C13 漏网。应压减 A/B 层样板代码，将核心位点与重平衡回归迁移至 C 层真实嵌入式 KRaft Broker 测试。 | **简化并补齐 C 层 Broker 回归** |

---

## 9. 正常路径性能与百万 DAU 影响

### 9.1 复杂度与网络往返对照（HEAD vs 当前工作树）

| 指标 | HEAD | 当前工作树 | 变化评价 |
| --- | --- | --- | --- |
| 正常批时间复杂度 | O(n) + `pendingKeys.removeAll` O(n²) | O(n) + `pendingKeys.removeAll` O(n²) | 持平（原有 O(n²) 未消除，群权限截断分支新增一处 `pendingKeys.removeAll(suffixKeys)`） |
| `IngressMessageFingerprint.payload` 计算次数 | **2n 次**（`uniqueMessages` 与 `acquireClaims` 各算 1 次 Protobuf 序列化 + SHA-256） | **n 次**（`prepareUniqueBatch` 缓存于 `UniqueIngressEntry` 复用） | **显著改善（减少 50% 指纹 CPU 开销）** |
| 正常批临时对象分配 | `IdentityHashMap` + `unique` + `fingerprints` + `requests` + `claimByKey` | `accepted` (`IndexedMessage`×n) + `uniqueByKey` (`UniqueIngressEntry`×n + 无用 `ArrayList<>(1)`×n + 装箱 `Integer`×n) | 略增 GC 分配；删除未使用的 `originalIndices` 后基本持平 |
| Redis `claim` / `bind` / `complete` 调用次数 | 1 / 1 / 1 | 1 / 1 / 1 | **无增加** |
| Kafka `HISTORY` / `DELIVERY` 批发布次数 | 1 / 1 | 1 / 1 | **无增加** |
| Dubbo 群权限查询次数 | 按唯一群数 1 次/群 | 按唯一群数 1 次/群（冲突/拒绝截断时跳过其后无关群） | **持平或更少** |
| 异常路径对健康分区的影响 | 整批 DLT 或错误提交 | `container.pause()` 暂停整个 `ConcurrentMessageListenerContainer` | **退化（单分区故障连坐整 Pod 全部并发线程与健康分区）** |
| 单条冲突是否重复执行整批 | `uniqueMessages` / 群权限分支递归重跑整段前序（最多 3 次 `claimBatch`） | 仅 1 次 `claimBatch` + 1 次前序执行，尾项由 Kafka 下次 poll 重放 | **显著改善** |

### 9.2 本机实测数据（不推演生产绝对吞吐）

在隔离单机环境（OpenJDK 25，内存状态化 inbox 与 mock 队列）实测：

1. **端到端 `IngressEventListener.onMessage` 正常热路径均值（预热 5 轮，测 20 轮，`crossConversationBatchEnabled=true`）**：

| 批大小 | 平均耗时 (ms) | `claimCalls` | `bindCalls` | `completeCalls` | `historyCalls` | `deliveryCalls` |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 0.611 | 1 | 1 | 1 | 1 | 1 |
| 50 | 4.028 | 1 | 1 | 1 | 1 | 1 |
| 200 | 7.957 | 1 | 1 | 1 | 1 | 1 |
| 500 | 9.765 | 1 | 1 | 1 | 1 | 1 |

2. **单项微基准对比（HEAD 双指纹 vs 当前单指纹；`ArrayList.removeAll` vs `HashSet.removeAll`）**：

| 批大小 | 单次指纹 (ms) | HEAD 双次指纹 (ms) | 单指纹节省 (ms) | `ArrayList.removeAll` O(n²) (ms) | `HashSet.removeAll` O(n) (ms) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 0.052 | 0.052 | 0.000 | 0.001 | 0.002 |
| 50 | 0.222 | 0.181 | -0.041 | 0.011 | 0.004 |
| 200 | 0.291 | 0.329 | +0.038 | 0.060 | 0.008 |
| 500 | 0.387 | 0.790 | **+0.404** | **0.360** | **0.025** |

在 500 条满批下，缓存指纹节省约 `0.404 ms`，但 `pendingKeys` 使用 `ArrayList.removeAll(ArrayList)` 的 O(n²) 开销达 `0.360 ms`（为 `HashSet` 的 14.4 倍），几乎抵消了指纹优化收益；改为 `LinkedHashSet<String>` 可直接收回该开销。

---

## 10. 对其他模块的兼容性影响与测试执行汇总

### 10.1 执行命令与实际报告统计

- `git diff --check`：通过（0 处空白/格式问题）。
- `cd server && ./gradlew --offline compileJava`：通过，全部架构边界门禁（`verifyQueueArchitectureBoundary`、`verifyHistoryArchitectureBoundary`、`verifyBusinessStorageArchitectureBoundary`、`verifyStateArchitectureBoundary`、`verifyCodeConventions`）通过。
- 六模块单测强制重跑与 JUnit XML 统计（含本轮新增 [IngressP001AcceptanceTest.java](../../../services/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressP001AcceptanceTest.java)）：

| 模块 | 测试套件数 | 用例总数 | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| `:common-core:test` | 27 | 72 | 0 | 0 | 0 |
| `:infra-queue:test` | 8 | 63 | 0 | 0 | 0 |
| `:postmaster:test` | 15 | 105（含新增验收 20） | 0 | 0 | 0 |
| `:postoffice:test` | 26 | 97 | 0 | 0 | 0 |
| `:postman:test` | 5 | 28 | 0 | 0 | 0 |
| `:postbox:test` | 10 | 38 | 0 | 0 | 0 |
| **合计** | **91** | **403** | **0** | **0** | **0** |

### 10.2 跨模块兼容性影响

| 模块 / 主题 | 影响评估 |
| --- | --- |
| `postbox`（`OFFLINE_PUSH`） | **存在回归（问题 #4）**：单条批次终态失败（`TERMINAL_FAILED`）由 0 退避直达 DLT 退化为全量重试退避。 |
| `postman`（`DELIVERY`）/ `postmaster`（`HISTORY`、`GROUP_FANOUT`） | **存在隐患（问题 #3）**：批内含反序列化坏字节且 DLT 瞬时失败恢复时，未执行健康记录会被连坐入 DLT；正常反序列化批次兼容。 |
| `postoffice` | 无直接消费变化，全部 97 单测通过。 |
| `ChronicleQueueAdapter` | 未修改；受 `QueueListenerBeanPostProcessor` 统一保护，行为兼容。 |
| `BatchMessageProcessingException` 调用方 | 负索引由静默归零改为抛 `IllegalArgumentException`，`unwrap` 不再穿透外层包装异常；全仓现有 6 模块编译与单测均无破坏。 |

---

## 11. 阻断合并的问题清单

以下 4 项问题触发了验收红线（正常消息跳过、消费位点无依据推进、健康消息错误隔离、暂停后分区永久饥饿、跨主题退避回归），须全部闭环后方可合入主干：

### 阻断项 #1（P0-阻断）：重平衡撤销部分分区时 `seekPartitions` 崩溃导致保留分区跳过消息并丢失

- **严重等级**：P0（阻断合并）
- **文件路径及行号**：
  - [IngressBatchErrorHandler.java:412-436](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L412-L436)（`pauseContainerWithError`）
  - [IngressBatchErrorHandler.java:633-637](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L633-L637)（`seekPartitions`）
  - [IngressBatchErrorHandler.java:190-204,250-262](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L190-L204)（`commitOffsets` 失败分支）
- **触发条件**：消费者同时持有多个分区，在 `sleepWithConsumerHeartbeat`（执行 `consumer.poll(0)`）或 `commitSync` 抛出 `CommitFailedException` 时发生协作重平衡，导致批次中部分分区被撤销、其余分区仍归当前消费者持有。
- **实际后果**：`seekPartitions` 按迭代顺序对已撤销分区调用 `consumer.seek(tp, offset)`，抛出 `IllegalStateException: No current assignment for partition ...`，直接中断循环——后续保留分区未执行回拨且 `container.pause()` 未被调用。容器继续运行并从内存高游标拉取下一条记录提交，**造成保留分区上未处理的正常消息永久丢失且无任何 DLT 记录**。
- **复现证据**：
  - 真实 KRaft Broker（C12）：`java.lang.IllegalStateException: No current assignment for partition ingress-2`，`c1Paused=false`，`committedOffsets={ingress-0=2, ingress-1=2, ingress-2=2, ingress-3=2}`，`allProcessedCount=6`（8 条丢 2 条：`m-0-0`、`m-1-0`）。
  - B 层探针（C08、C11）：`containerPaused=false`，`retainedP1Position=21`（安全应为 `20`）。
- **最小修复方案**：
  1. `seekPartitions` 仅对 `consumer.assignment().contains(tp)` 的分区执行 `seek`，并对单分区 `seek` 逐个 `try/catch`（与 Spring Kafka `SeekUtils.seekPartitions` 对齐），确保已撤销分区绝不阻断其余保留分区回拨。
  2. `pauseContainerWithError` 先完成全部仍持有分区的安全回拨，再无条件执行暂停（或分区级暂停）并记录异常。
  3. 在 `handleUnindexedOrMappingFailure` 休眠返回后、再次调用 `invokeListener.run()` 之前，检查 `consumer.assignment()` 是否仍完整持有 `data.partitions()`；若已发生分区撤销，立即对仍持有分区安全回拨并退出本轮重试交由下一次 `poll()` 重新拉取。
- **对应回归测试**：新增真实嵌入式 KRaft Broker 测试（C12 场景）与 `CommitFailedException` 撤销部分分区测试（C11 场景），断言所有保留分区位点精确回拨、0 消息跳过。

### 阻断项 #2（P0-阻断）：重试休眠期重平衡分配新分区后永久处于暂停饥饿状态

- **严重等级**：P0（阻断合并）
- **文件路径及行号**：
  - [IngressBatchErrorHandler.java:108-123](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L108-L123)（`onPartitionsAssigned`）
  - [IngressBatchErrorHandler.java:438-493](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L438-L493)（`sleepWithConsumerHeartbeat`）
- **触发条件**：消费者处于重试休眠（`retryingThreads` 为 `TRUE`）期间，同组其他副本重启/缩容触发协作重平衡，向当前消费者新分配分区（如 `ingress-0`、`ingress-1`）；随后当前批次重试成功。
- **实际后果**：`onPartitionsAssigned` 在休眠期将 `consumer.assignment()`（含新分区）全部 `consumer.pause(...)`，但 `sleepWithConsumerHeartbeat` 的 `finally` 仅遍历休眠前快照 `toPause` 执行 `consumer.resume`，导致新分配分区在重试成功后**永久停留在 `KafkaConsumer.paused()` 集合中不再拉取消息**；同时 `container.isPaused()` 为 `false`，控制面与监控无法察觉容器已部分假死。
- **复现证据**：
  - 真实 KRaft Broker（C13）：`c1Assigned=[ingress-1, ingress-0, ingress-3, ingress-2]`、`c1Paused=false`，向 `ingress-0/1` 发送 `after-rebal-p0/p1` 后 `starvedNewPartitions=[after-rebal-p0, after-rebal-p1]`。
  - B 层探针（C09）：`containerPaused=false`，`consumerPausedPartitions=[ingress-2]`。
- **最小修复方案**：`sleepWithConsumerHeartbeat` 的 `finally` 中，在 `!container.isPauseRequested()` 时应对 `currentAssignment` 中所有不属于外部主动 `container.isPartitionPauseRequested(tp)` 的分区统一 `consumer.resume(...)`（或直接复用 Spring Kafka `ErrorHandlingUtils.retryBatch` 机制）。
- **对应回归测试**：新增真实嵌入式 KRaft Broker 重平衡接管分区测试（C13 场景），断言重试成功后新接管分区正常消费并推进位点。

### 阻断项 #3（P0-阻断）：反序列化坏字节前置直发 `.DLT` 导致非 `INGRESS` 健康记录连坐入 DLT 及 `INGRESS` 重复 DLT

- **严重等级**：P0（阻断合并）
- **文件路径及行号**：
  - [KafkaQueueAdapter.java:229-243](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L229-L243)
  - [KafkaQueueAdapter.java:385-491](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L385-L491)（`publishMalformedRecordToDlt`）
- **触发条件**：
  1. 非 `INGRESS` 主题（如 `DELIVERY`）批次为 `[healthyA, malformed]`，`publishMalformedRecordToDlt` 在 `handler.handle` 之前因 DLT 瞬时故障失败，随后在 `FallbackBatchErrorHandler` 执行整批恢复时 DLT 恢复。
  2. `INGRESS` 多分区批次 `[p1:(ok, bad, ok), p0:(malformed, ok)]` 或同分区 `[A, malformed, C]` 中前序失败/重试。
- **实际后果**：
  1. 非 `INGRESS` 场景下，从未交给业务 `handler` 的健康记录 `healthyA` 被整批拖入 `delivery.DLT`（健康消息错误隔离）。
  2. `INGRESS` 场景下，单条 `malformed` 在每次前序失败或重试时被重复写入 `.DLT`（实测 2–3 份重复 DLT）。
- **复现证据**：
  - 真实 KRaft Broker（C14）：`handlerReceived=[]`，`delivery.DLT-0` 写入 `[k-healthyA, k-malformed]`。
  - 真实 KRaft Broker（C02）：`dltP0Keys=[k-mal, k-mal, k-p0bad]`；C06：`realDltCountForSingleMalformed=3`。
- **最小修复方案**：删除反序列化阶段的前置 `publishMalformedRecordToDlt` 旁路。反序列化遇到首个损坏记录 `records.get(i)` 时立即停止继续解码：若前缀 `[0, i)` 非空，先执行 `handler.handle(prefixBatch)`（若前缀失败按常规错误优先处理）；前缀成功后再对 `records.get(i)` 抛出绑定原记录且携带 `NonRetryableQueueFailure` 语义的 `BatchListenerFailedException`，统一交由 `VerifiedDeadLetterPublishingRecoverer` 完成单条 DLT 发布、标准头填充与 ACK 确认，同时删除 `DltPublishFailureException` 与约 135 行重复 DLT 写逻辑。
- **对应回归测试**：新增 C02（断言 `dltP0Keys` 仅 1 份 `k-mal`）、C06（断言重试后仅 1 份 `k-mal`）与 C14（断言 `healthyA` 不进入 `delivery.DLT`）。

### 阻断项 #4（P1-阻断）：`OFFLINE_PUSH` 单条批次终态失败丧失 0 退避快路径（跨主题回归）

- **严重等级**：P1（高危回归）
- **文件路径及行号**：
  - [KafkaQueueAdapter.java:591-603](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L591-L603)（`createBatchDefaultErrorHandler`）
  - 关联消费方：[OfflinePushEventListener.java:85-88,218-224](../../../services/postbox/src/main/java/com/cheeseocean/im/postbox/listener/OfflinePushEventListener.java#L85-L88)
- **触发条件**：`OFFLINE_PUSH`（`batch=true`）拉取到 1 条记录并触发 `OfflinePushDeliveryException(TERMINAL_FAILED)`（实现 `NonRetryableQueueFailure`，非 `BatchMessageProcessingException`）。
- **实际后果**：`KafkaQueueAdapter.subscribeBatch` 将该异常包装为 `IllegalStateException`（无 `BatchListenerFailedException`），新 `createBatchDefaultErrorHandler` 的 `BackOffFunction` 仅在 `batchFailure != null` 时返回 0 退避，导致原本 0 退避直达 `offlinepush.DLT` 的失效 token/终态失败退化为全量重试退避（默认 5 次），阻塞离线推送消费线程。
- **复现证据**：探针 C10：`extraRetryInvocations=3`（配置 `maxAttempts=4`，HEAD 预期 `0`）。
- **最小修复方案**：在 `createBatchDefaultErrorHandler` 的 `BackOffFunction` 中，仅排除 `BatchFailureMappingException` / `DltPublishFailureException` 走默认退避，对其他显式实现 `NonRetryableQueueFailure` 的异常（或单条批次 `batch.size()==1`）保留 `FixedBackOff(0L, 0L)`，恢复与 HEAD 一致的向后兼容行为。
- **对应回归测试**：在 `KafkaQueueAdapterP001Test` 补充 `OFFLINE_PUSH` 1 条批次抛 `NonRetryableQueueFailure` 的 0 退避直达 DLT 用例。

---

## 12. 最小必要整改建议（按严重程度排序）

1. **【P0】修复 `IngressBatchErrorHandler` 重平衡分区回拨崩溃与新分区永久饥饿（问题 #1、#2）**：
   - 优先重构为复用 Spring Kafka `FailedBatchProcessor` / `SeekUtils.seekPartitions` / `ErrorHandlingUtils.retryBatch`（或在 `IngressBatchErrorHandler` 中严格过滤 `consumer.assignment()`、单分区 `try/catch` 回拨、重试前复核分区所有权，且 `finally` 恢复全部当前持有且未被显式暂停的分区）。
2. **【P0】消除 `KafkaQueueAdapter.subscribeBatch` 前置直发坏字节到 `.DLT`（问题 #3）**：
   - 反序列化遇首个坏字节即停止，先完成健康前缀，再对坏字节抛出绑定原记录的 `BatchListenerFailedException`，统一经 `VerifiedDeadLetterPublishingRecoverer` 完成 DLT 发布与 ACK，顺带删除 `DltPublishFailureException` 与重复 DLT 发送/头部代码。
3. **【P1】恢复 `createBatchDefaultErrorHandler` 对非 `INGRESS` 批 `NonRetryableQueueFailure` 的 0 退避兼容（问题 #4）**：
   - 排除 `BatchFailureMappingException` 后，恢复对显式 `NonRetryableQueueFailure`（含 `OfflinePushDeliveryException(TERMINAL_FAILED)`）的 `FixedBackOff(0L, 0L)`。
4. **【P1】收敛 `INGRESS` 暂停粒度至受影响分区并接入观测（问题 #5）**：
   - 使用 `container.pausePartition(tp)` 替代整容器 `container.pause()`（或明确停机交出健康分区），避免单分区故障拖垮整 Pod 健康分区；同步 `QueueListenerControl` 与 `ImMetrics` 暴露暂停分区与恢复位点。
5. **【P2】清理 `IngressEventListener` 冗余开销与 `releaseBatch` 二次调用（问题 #6、§8、§9）**：
   - 删除未读取的 `UniqueIngressEntry.originalIndices` 与 `validateGroupSendPermissions` 重复空值校验；将 `pendingKeys` 改为 `LinkedHashSet<String>` 消除 O(n²)；修复 `acquireClaims` 中 `trailingAcquiredKeys` 释放失败后重复调用 `releaseBatch` 及自抑制问题。
6. **【P2】打通 `:infra-queue` 的真实嵌入式 KRaft Broker 回归基建（问题 #7）**：
   - 在测试运行期放开 `log4j-api` + `log4j-to-slf4j`（不引入 `log4j-core`），将 C01–C14 固化为常驻 C 层回归测试，压减 A/B 层自建模拟代码。

---

## 13. 是否建议进入 P0-02

**不建议立即进入 P0-02。**

按照 [`MILLION_DAU_REMEDIATION.md`](MILLION_DAU_REMEDIATION.md) §1.2 与 §6.3 的准出约束，P0-01 是后续 P0-02/P0-04/P0-05 的写入可靠性与位点安全底座。须先关闭上述问题 #1–#4，并在真实嵌入式 KRaft Kafka Broker 上验证 C01、C02、C03、C04、C05、C06、C10、C12、C13、C14 全部通过后，再将 P0-01 标记为“已通过”并推进 P0-02。


---

## 14. 第二轮整改及复验

> 本节在保留第一轮（§1–§13）原始失败证据的前提下，记录第二轮整改的架构选型、根因修复、重复机制清理、C 层真实嵌入式 KRaft Broker 回归结果与剩余风险。本节不自行将 P0-01 标记为“最终验收通过”，最终结论仍交由独立审查会话裁定。

### 14.1 架构选型与问题根因修复方案

#### 1) 嵌入式 KRaft Kafka 测试环境打通（问题 #7）
- **根因**：[server/build.gradle:554-560](../../../build.gradle#L554-L560) 在 `configurations.all` 中全局排除 `org.apache.logging.log4j:log4j-api`，Gradle 将父配置排除规则沿 `implementation`/`runtimeOnly` 继承至 `testRuntimeClasspath`，导致 Kafka 4.4.0 `LoggingController.<clinit>` 启动 `EmbeddedKafkaKraftBroker` 抛出 `NoClassDefFoundError`。
- **修复**：
  - `server/build.gradle` 保持全局排除 `log4j-core`、`log4j`、`slf4j-log4j12`，对除 `:infra-queue` 外的所有模块维持 `configurations.all` 排除 `log4j-api`，对 `:infra-queue` 仅在 `compileClasspath`/`runtimeClasspath`/`compileOnly`/`annotationProcessor`/`apiElements`/`runtimeElements` 排除 `log4j-api`。
  - [infra-queue/build.gradle](../../../infra/infra-queue/build.gradle) 仅在 `testRuntimeOnly` 引入标准 `org.apache.logging.log4j:log4j-api` 与 `org.apache.logging.log4j:log4j-to-slf4j`（由 Spring Boot 4 BOM 管理为 `2.26.1`，不引入 `log4j-core`，不伪造第三方日志 API）。
  - 生产依赖核验：`:infra-queue`、`:postmaster`、`:postman`、`:postbox`、`:postoffice` 的 `runtimeClasspath` 均无任何 `log4j` 依赖。

#### 2) `IngressBatchErrorHandler` 方案对比与选型
对比 Spring Kafka 4.2.0 实际字节码（`FailedBatchProcessor`、`DefaultErrorHandler`、`FallbackBatchErrorHandler`、`ErrorHandlingUtils`、`SeekUtils`、`FailedRecordTracker`、`ConcurrentMessageListenerContainer`、`KafkaMessageListenerContainer$ListenerConsumer`）：
- **方案 A（直接继承 `DefaultErrorHandler` / `FailedBatchProcessor`）不可行**：
  1. `FailedBatchProcessor.getBatchListenerFailedException` 沿整个 cause 链解包，违反 P0-01 禁止穿透包装异常提取旧索引的约束；
  2. `FailedBatchProcessor.seekOrRecover` 吞掉前序 `commit` 异常后仍继续执行恢复；
  3. `FailedBatchProcessor` 对可重试单条在耗尽后会调用 `recoverer` 送入 DLT，违反 `INGRESS` 可重试失败不得入 DLT 的不变量；
  4. `ErrorHandlingUtils.retryBatch` 休眠后不校验 `data.partitions()` 所有权即再次执行 `invokeListener.run()`，且 `finally` 无条件调用 `consumer.resume(consumer.assignment())` 会破坏运维单分区暂停；
  5. `SeekUtils.seekPartitions` 吞掉仍持有分区的 `seek` 异常，无法阻断高位消费。
- **采用方案 B（复用 Spring Kafka 安全原语 + 轻量 `IngressBatchErrorHandler` 协调）**：
  - 复用 `ListenerUtils.conditionalSleepWithPoll`、`MessageListenerContainer.pausePartition`/`resumePartition`/`isPartitionPauseRequested`、`VerifiedDeadLetterPublishingRecoverer` 与 `BackOff`/`BackOffExecution`；不复制框架内部实现，不反射调用私有方法，不新增独立位移存储、定时任务或线程池。

#### 3) 逐项缺陷根因与实际修复

| 缺陷 | 根因 | 实际修复 | 代码定位 |
| --- | --- | --- | --- |
| **C12（重平衡撤销分区丢消息 / C11 `CommitFailedException`）** | `seekPartitions` 不检查 `consumer.assignment()` 且无逐分区隔离；休眠期分区被撤销或撤销后重分配时未中断旧批次重试；`commitOffsets` 失败未过滤已撤销分区 | 引入线程级 `RetryWindow`：在 `clearThreadState()`（`onPartitionsRevoked` 回调）与 `onPartitionsAssigned` 命中批内分区时标记 `ownershipChanged` 并记录 `reassignedBatchPartitions`，`conditionalSleepWithPoll` 立即退出休眠且不再执行旧批次业务/DLT/提交；`safeSeekStillOwned` 仅对仍合法持有且未重分配分区逐个 `seek`；若仍持有分区 `seek` 失败，记录 `seekFailures`、暂停受影响分区并调用受影响子容器 `stopAbnormally` 强制重载位点；`commitOffsets` 仅提交当前持有分区 | [IngressBatchErrorHandler.java:93-147,557-748](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L93-L147) |
| **C13（重平衡新分配分区永久暂停）** | `onPartitionsAssigned` 在休眠期暂停 `consumer.assignment()`，但 `finally` 仅恢复休眠前快照 `toPause`，遗漏新分配分区 | `sleepWithConsumerHeartbeat` 的 `finally` 在 `!container.isPauseRequested()` 时遍历 `consumer.assignment()`，仅恢复当前处于 `consumer.paused()` 且满足 `!container.isPartitionPauseRequested(tp) && !prePaused.contains(tp)` 的分区，既恢复新分配分区又不误解除运维主动暂停 | [IngressBatchErrorHandler.java:684-748](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L684-L748) |
| **C14 / C02 / C06（前置直发 DLT 拖累健康记录与重复 DLT）** | `KafkaQueueAdapter.subscribeBatch` 在 `handler.handle` 前即调用 `publishMalformedRecordToDlt`，造成前序重试重复写 DLT 以及非 `INGRESS` DLT 瞬时失败恢复时连坐健康记录进 DLT | 删除 `publishMalformedRecordToDlt`、`sendDltRecordAndAwaitAck`、`copyMalformedDltHeaders`、`originalIndices` 与 `DltPublishFailureException`。按序解码遇首个确定性坏载荷（仅 `InvalidProtocolBufferException`/`JsonProcessingException`/`IllegalArgumentException`/空载荷）即截断：先执行正常前缀 `invokeBatchHandler`，前缀失败优先处理，前缀成功后再对坏记录抛出绑定原 `ConsumerRecord` 且实现 `NonRetryableQueueFailure` 的 `BatchListenerFailedException`，全部统一由 `VerifiedDeadLetterPublishingRecoverer` 隔离与 ACK 校验 | [KafkaQueueAdapter.java:214-315,571-583](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L214-L315) |
| **C10（`OFFLINE_PUSH` 单条终态失败退避回归）** | `OfflinePushEventListener.onBatch(size==1)` 走 `onMessage` 抛出无索引 `OfflinePushDeliveryException(TERMINAL_FAILED)`，被包装为 `IllegalStateException` 失去 0 退避 | 在 `KafkaQueueAdapter.invokeBatchHandler` 中，仅对 `!TopicNames.INGRESS.equals(topic) && batch.size() == 1 && isNonRetryableFailure(e)`（排除 `BatchFailureMappingException` 与原生 `BatchListenerFailedException`）包装为 `BatchListenerFailedException(e.getMessage(), e, records.get(0))`；`createBatchDefaultErrorHandler` 维持 `batchFailure != null && isNonRetryableFailure` 才返回 `FixedBackOff(0, 0)`，保障单条终态 0 退避、临时错误有界重试、无索引多条批次不误隔离健康记录 | [KafkaQueueAdapter.java:301-306,527-537](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L301-L306) |
| **C07（整容器暂停连坐健康分区）** | `IngressBatchErrorHandler` 调用父容器 `container.pause()` 冻结同 Pod 全部并发线程与健康分区 | 改为仅对受影响且仍持有的分区调用 Spring Kafka 原生 `container.pausePartition(tp)`（确定性 DLT 失败与可重试单条耗尽仅暂停 `failedTp` 并回拨健康尾分区；无索引系统失败暂停本批所涉分区）；通过 `KafkaControlledSubscription.isPaused()` 与 `resume()` 复用现有 `QueueListenerControl` 实现控制面发现与精确恢复，并经 `ImMetrics.ingressPartitionPaused` / `ingressPausedPartitions` 暴露低基数计数与水位 | [IngressBatchErrorHandler.java:152-173,557-612](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L152-L173)、[KafkaQueueAdapter.java:359-374](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L359-L374)、[ImMetrics.java:53-70](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/metrics/ImMetrics.java#L53-L70) |
| **`IngressEventListener` 冗余、O(n²) 与自抑制（问题 #6）** | `UniqueIngressEntry.originalIndices` 只写未读、`claimByKey` 冗余 Map、`validateGroupSendPermissions` 重复判空、`pendingKeys` 使用 `ArrayList.removeAll` O(n²)、`acquireClaims` 尾项释放失败重复释放且未防异常自抑制 | 删除 `UniqueIngressEntry.originalIndices`、`claimByKey`（由 `ClaimedIngressEntry` 直接携带 `assignedSeq`）与重复空值校验；`pendingKeys` 改为 `LinkedHashSet` 按键逐项 O(n) 移除；`acquireClaims` 释放尾项前将兜底释放集合收窄为 `prefixAcquiredKeys` 并在 `addSuppressed` 前判断 `releaseFailure != exception` | [IngressEventListener.java:270-360,795-845,940-1055,1140-1180](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L270-L360) |

---

### 14.2 生产类与测试代码规模对比及组件评估

| 文件 / 类 | HEAD 行数 | 第一轮行数 | 第二轮行数 | 评估与依据 |
| --- | ---: | ---: | ---: | --- |
| `BatchMessageProcessingException.java` | 77 | 78 | 78 | **保留**：构造期拒负索引与禁止穿透解包属核心契约 |
| `ImMetrics.java` | 360 | 360 | 380 | **保留**：复用既有 Micrometer 低基数指标入口增加 `INGRESS` 分区暂停观测 |
| `QueueListenerBeanPostProcessor.java` | 347 | 375 | 375 | **保留**：保障 `groupByKey=true/false` 严格下标校验与交错前序保护 |
| `BatchFailureMappingException.java` | — | 15 | 15 | **保留**：独立表达越界/交错/原生绕过映射失败，避免误判为可跳过坏消息 |
| `DltPublishFailureException.java` | — | 44 | **已删除** | **删除**：前置 `publishMalformedRecordToDlt` 移除后无独立用途 |
| `VerifiedDeadLetterPublishingRecoverer.java` | — | 90 | 90 | **保留**：关闭 `verifyPartition` 静默降级并强校验目标 topic/partition 与 broker ACK |
| `IngressBatchConsumptionPausedException.java` | — | 96 | 96 | **保留**：统一承载 `topic`/`group`/`recoveryOffsets`/`attempts`/`reason` 供日志告警与定位 |
| `KafkaQueueAdapter.java` | 488 | 673 | 611 | **简化（-62 行）**：移除 ~135 行前置 DLT 发送/头部复制/索引表，统一至 `VerifiedDeadLetterPublishingRecoverer` |
| `IngressBatchErrorHandler.java` | — | 648 | 1,019 | **保留（重平衡与分区保护重构）**：增加所有权校验、`RetryWindow` 重分配识别、逐分区安全回拨、不可恢复回拨停子容器及分区级暂停恢复，不含任何独立存储或外部状态机 |
| `IngressEventListener.java` | 1,096 | 1,228 | 1,240 | **保留（热路径清理）**：消除未读 `originalIndices`、`claimByKey` Map、`ArrayList.removeAll` O(n²) 与自抑制风险 |
| `KafkaQueueAdapterP001Test.java` | — | 947 | 529 | **大幅简化（-418 行）**：移除 ~250 行手工模拟 Spring Kafka 容器循环的 `AssembledBatchContainer`，收敛为纯 A 层契约单测（含 C11、回拨失败保护、撤销重分配） |
| `KafkaQueueAdapterLiveContainerP001Test.java` | — | 647 | 647 | **保留（B 层）**：7 项真实 `ConcurrentMessageListenerContainer` + `LogBackedMockConsumer` 确定性测试全通过 |
| `KafkaQueueAdapterEmbeddedBrokerP001Test.java` | — | —（临时脚本） | 1,180 | **新增常驻 C 层回归**：基于标准依赖的真实 `EmbeddedKafkaKraftBroker` + `AdminClient` 位点验证（12 场景） |

---

### 14.3 已删除或合并的重复机制清单

1. **删除 `DltPublishFailureException`**：不再需要第二套 DLT 失败异常分类。
2. **删除 `KafkaQueueAdapter.publishMalformedRecordToDlt` / `sendDltRecordAndAwaitAck` / `copyMalformedDltHeaders`**：消除第二套 DLT 发送、Header 构造与 ACK 校验实现，统一收敛至 `VerifiedDeadLetterPublishingRecoverer`。
3. **删除 `KafkaQueueAdapter.subscribeBatch` 的 `originalIndices` 映射表**：前缀截断后业务批次 `[0, batch.size())` 与原始记录 `[0, batch.size())` 天然 1:1 对齐。
4. **删除 `IngressEventListener` 的 `UniqueIngressEntry.originalIndices`、`ClaimOutcome.claimByKey` 与 `validateGroupSendPermissions` 重复空值校验**。
5. **删除 `KafkaQueueAdapterP001Test` 手工模拟容器样板 `AssembledBatchContainer`**：真实容器与重平衡回归全部上收至 B/C 层测试。

---

### 14.4 C01–C14 修复前后对比与关键分区实际提交位点

| 场景 | 测试层级 | 修复前（红测基线） | 修复后结果 | 关键分区实际提交位点 / DLT 核对（`AdminClient` 实测） |
| --- | --- | --- | --- | --- |
| C01（`[A,B冲突,C]` + 重启） | C 层真实 Broker | 通过 | **通过** | `ingress-0`: `base -> base+1`（A 完成、DLT 失败暂停）`-> base+2`（B 进 DLT ACK 后）`-> base+3`（重启补 C）；`ingress.DLT-0` 仅 1 条 `k-b`；A 业务执行 1 次 |
| C02（多分区坏字节+业务冲突） | C 层真实 Broker | **失败**：`dlt0=["k-mal-p0","k-mal-p0","k-p0-bad"]`（重复 DLT） | **通过** | `ingress-0: b0+4`、`ingress-1: b1+3`；`ingress.DLT-0` 精确为 `["k-mal-p0","k-p0-bad"]`，`ingress.DLT-1` 精确为 `["k-p1-bad"]`，4 条健康全完成 |
| C03（越界/原生绕过/系统异常/错分区 ACK） | C 层真实 Broker | 通过 | **通过** | `ingress-0`: 越界/原生绕过/系统异常均停在 `base`（0 DLT），前 3 条放行后停在 `base+3`（错分区 ACK 拒越过），恢复后推进至 `base+4`，DLT 仅 `k-wrong-ack` |
| C04（DLT ACK 后 `commitSync` 失败重启） | C 层真实 Broker | 第一轮独立脚本通过 | **通过（已常驻）** | 失败暂停后 Broker 位点停在 `base+1`（不越过 B），重启同 `groupId` 后推进至 `base+3`；A/C 各执行 1 次；DLT 记录保持一致 `topic/partition/offset=base+1` 身份头 |
| C05（暂停期间加入健康副本重平衡） | C 层真实 Broker | 通过（需按实际接管分区校验） | **通过** | `p0` 暂停停在 `b0`，`app2` 接管健康分区推进至 `peerBase+1`，恢复后 `p0` 推进至 `b0+1` |
| C06（`[A重试2次, mal1(首DLT失败), mal2, B冲突, C]`） | C 层真实 Broker | **失败**：`expected: 8L but was: 3L`（前置 DLT 失败耗尽并重复写 DLT） | **通过** | `ingress-0` 推进至 `base+5`；`processed=["c06-A","c06-C"]`；`ingress.DLT-0` 精确为 `["k-mal-1","k-mal-2","k-b-conflict"]` 各 1 份，身份头对应 `base+1/2/3` |
| 连续前导坏字节（`[mal1, mal2, A]`） | C 层真实 Broker | 新增覆盖 | **通过** | `ingress-0` 推进至 `base+3`；`processed=["lead-healthy-A"]`；`ingress.DLT-0` 精确为 `["k-lead-mal-1","k-lead-mal-2"]` |
| C07（`concurrency=2` 单分区故障隔离） | C 层真实 Broker | **失败**：`isPartitionPaused(p0)==false`（整容器暂停冻结 p1/p2/p3） | **通过** | `p0` 暂停停在 `b0` 且 `control.list().paused()==true`；健康分区 `p1/p2/p3` 实时推进至 `b1+1/b2+1/b3+1`；`control.resume` 后 `p0` 推进至 `b0+1` |
| C10（`OFFLINE_PUSH` 单条终态/临时/多条无索引） | C 层真实 Broker | **失败**：单条终态 `expected: 1 but was: 4` | **通过** | 单条终态 `terminalCalls==1`（0 额外重试）、进 `offlinepush.DLT` 并推进 `+1`；临时错误重试 3 次成功（0 DLT）；独立多条无索引批次（size=2）未 0 退避，重试成功（0 DLT） |
| C11（`CommitFailedException` 撤销部分分区） | A 层单测 | 第一轮复现 `retainedP1Position=21` | **通过** | 跳过已撤销 `p0`，回拨保留 `p1` 至 `20L`，仅调用 `container.pausePartition(p1)`，不抛 `IllegalStateException` |
| C12（重试休眠期真实协作重平衡撤销分区） | C 层真实 Broker | **失败**：`expected: 3L but was: 2L`（`seek` 抛 `IllegalStateException` 丢消息） | **通过** | 4 分区位点全部精确推进至 `baseOffsets[p]+2`；8/8 健康消息全部完成；4 个 DLT 分区均为 0 条 |
| C13（重试休眠期缩容接管新分区 + 外部暂停保护） | C 层真实 Broker | **失败**：新分配分区 `c13-new-p0/p1` 永久饿死 | **通过** | 全部新分配分区正常消费并推进至 `beforeOffset+1`；同时外部显式 `pausePartition(extTp)` 在重试与重平衡后仍保持 paused，直至显式 `resumePartition` 才消费推进 |
| C14（`DELIVERY` `[healthyA, malformed]` DLT 瞬时失败恢复） | C 层真实 Broker | **失败**：`healthyA` 被连坐送入 `delivery.DLT` | **通过** | `delivery-0` 推进至 `base+2`；`handlerReceived=["deliv-healthy-A"]`；`delivery.DLT-0` 仅含 `["k-malformed"]`（身份头 `offset=base+1`） |

---

### 14.5 真实 Broker 回归命令、重复稳定性与六模块全量验证

1. **真实嵌入式 KRaft Broker 连续 3 轮稳定性回归**：
   ```bash
   cd server
   for r in 1 2 3; do
     ./gradlew --offline :infra-queue:test \
       --tests "com.cheeseocean.im.infra.queue.kafka.KafkaQueueAdapterEmbeddedBrokerP001Test" \
       --rerun-tasks
   done
   ```
   - Round 1：`BUILD SUCCESSFUL`（30s，12/12 通过，0 跳过）
   - Round 2：`BUILD SUCCESSFUL`（28s，12/12 通过，0 跳过）
   - Round 3：`BUILD SUCCESSFUL`（27s，12/12 通过，0 跳过）
   - 合计：**3 轮 × 12 场景 = 36/36 全绿，零抖动**；`@AfterAll` 释放 `ProducerFactory`、`AdminClient` 与 `EmbeddedKafkaKraftBroker` 临时目录。

2. **六模块全量编译、门禁与 `--rerun-tasks` 单测结果**：
   ```bash
   cd server
   ./gradlew --offline compileJava
   ./gradlew --offline :common-core:test :infra-queue:test :postmaster:test --rerun-tasks
   ./gradlew --offline :postoffice:test :postman:test :postbox:test --rerun-tasks
   ```

| 模块 | 测试套件数 | 用例总数 | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| `:common-core:test` | 27 | 72 | 0 | 0 | 0 |
| `:infra-queue:test` | 9 | 74（A 层 11 + B 层 7 + C 层 12 + 既有 44） | 0 | 0 | 0 |
| `:postmaster:test` | 15 | 105（含增强后场景 14 及 16 业务验收场景） | 0 | 0 | 0 |
| `:postoffice:test` | 26 | 97 | 0 | 0 | 0 |
| `:postman:test` | 5 | 28 | 0 | 0 | 0 |
| `:postbox:test` | 10 | 38 | 0 | 0 | 0 |
| **合计** | **92** | **414** | **0** | **0** | **0** |

- `git diff --check`：通过（0 格式问题）。
- `postmaster` 热路径复测（`IngressP001AcceptanceTest.measureNormalHotPathLatencyAndCallCountsForBatchSizes1_50_200_500`）：1/50/200/500 批均保持 `claimCalls=1, bindCalls=1, completeCalls=1, historyCalls=1, deliveryCalls=1`，O(n) `LinkedHashSet` 消除 500 条批 `ArrayList.removeAll` 二次扫描。

---

### 14.6 未验证事项、跨主题兼容性与剩余风险

- **未验证事项（同 §6，须在准生产集群阶段验证）**：
  1. 多 Broker 真实集群网络分区 / Leader 切换 / `min.insync.replicas=2` 下的 DLT 写入超时与退避；
  2. 真实 Redis Cluster（跨槽 Lua pipeline）+ PostgreSQL 联调下的租约过期竞争与长 GC 停顿；
  3. 开启 2PC 事务发送（`transactional-send=true` 且 `allowNonTransactional=false`）时与消费者 `read_committed` LSO 的交互；
  4. 24h 长稳运行与多次滚动发布下的消费线程及内存观测。
- **对其他主题的兼容性影响**：
  - `OFFLINE_PUSH`：恢复单条批次明确 `TERMINAL_FAILED` 0 退避直达 DLT，临时错误继续有界重试，多条无索引批次不误隔离健康记录（C10 实测通过）；
  - `DELIVERY` / `HISTORY` / `GROUP_FANOUT`：批内坏字节改为前缀先完成再经统一恢复器隔离，消除 DLT 瞬时失败连坐健康记录入 DLT 的回归（C14 实测通过）；
  - 单条监听与 `ChronicleQueueAdapter`：行为不变，相关测试全绿。
- **剩余风险及严重程度**：
  1. **中（P2，运维认知与跨副本行为）**：C07 采用进程内 `container.pausePartition(tp)`，若故障分区因扩缩容重平衡迁移至其他 Pod，新 Pod 将从未提交恢复位点重新执行有界重试并在故障持续时于新 Pod 再次暂停（保障不越过位点且可自愈单机故障，但不具备跨 Pod 全局熔断状态）；同时 `QueueListenerControl.ListenerSnapshot` 仅暴露布尔 `paused`，精细分区级排查需结合 `ImMetrics` 指标与 `IngressBatchConsumptionPausedException` 错误日志中的 `recoveryPositions`。
  2. **低（P2，升级适配）**：`IngressBatchErrorHandler` 依赖 Spring Kafka `CommonErrorHandler.clearThreadState()` 在 `onPartitionsRevoked` 中被调用以及 `MessageListenerContainer.pausePartition`/`resumePartition` 语义，未来跨大版本升级 Spring Kafka 时须重跑 C12/C13/C07 真实 Broker 回归确认契约未变。

---

### 14.7 是否满足再次独立验收条件

第二轮整改已消除验收报告 §11 所列全部 4 项阻断缺陷及 §7 所列全部 3 项容量/次级/测试基建隐患，未触发任何红线（正常消息丢失、无依据 offset 推进、健康消息误入 DLT、分区永久暂停、DLT 未确认推进位点、已撤销分区执行业务、离线推送终态退避回归），并在仓库内固化 3 轮连续通过的 C 层真实嵌入式 KRaft Broker 回归集。**当前工作树已满足再次独立验收条件；P0-01 最终验收结论及是否进入 P0-02 交由独立审查会话裁定。**

---

## 15. 第二轮独立复验结论

| 项目 | 内容 |
| --- | --- |
| 复验对象 | P0-01 第二轮整改后当前工作树全部生产代码、依赖配置与测试 |
| 复验方式 | 源码与 Spring Kafka 4.2.0 字节码逐行审计 + 独立新增 C 层真实 KRaft Broker 探针（[KafkaQueueAdapterP001Round2IndependentAuditTest.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Round2IndependentAuditTest.java)） + 3 轮重平衡稳定性验证 + 六模块全量回归 |
| 最终结论 | **C. 不通过** |
| 是否可进入 P0-02 | **否**（存在 1 项真实 Broker 可稳定复现的**永久分区暂停**阻断缺陷，须完成最小修复并重验后放行） |

### 15.1 第一轮问题逐项复验结果

| 编号 | 原问题 | 实际修复方式 | 复验输入 | 实测结果 | 判定 | 剩余风险 |
| --- | --- | --- | --- | --- | --- | --- |
| **C12** | 重平衡撤销部分分区时 `seekPartitions` 抛 `IllegalStateException` 跳过保留分区回拨与暂停，8 条消息丢 2 条 | [IngressBatchErrorHandler.java:638-682](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L638-L682) 改为 `safeSeekStillOwned` 过滤 `consumer.assignment()` 并逐分区隔离 `seek` 异常；仍持有分区 `seek` 失败时暂停分区并调用受影响子容器 `stopAbnormally`；[IngressBatchErrorHandler.java:488-520](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L488-L520) 重试休眠返回所有权变更后立即退出不执行旧批次 | 1) 既有 `KafkaQueueAdapterEmbeddedBrokerP001Test.c12`（4 分区、2 消费者、8 条消息）；2) 独立严格探针 `auditProbe2`（显式断言 `c1` 首批覆盖全部 4 分区、`c2` 撤销严格真子集、撤销后 0 次陈旧 4 分区重放）；3) 独立探针 `auditProbe3`（DLT 重试休眠期间真实重平衡撤销分区） | 连续 3 轮全绿：`auditProbe2` 实测 `c1BatchSizes=[4, 2, 2, 2]`、`staleFullBatchAfterRevoke=0`、`c1Processed=4`、`c2Processed=4`，4 分区 Broker 位点全部精确至 `baseOffsets[p]+2`，4 个 DLT 分区均为 0；`auditProbe3` 全部 5 条健康消息完成且 `ingress.DLT-0` 仅含 1 条 `k-p0-bad` | **通过** | `IngressBatchErrorHandler.clearThreadState()` 注释错误假定 Spring Kafka `onPartitionsRevoked` 会调用该方法（见 §15.3）；`recoverDeterministicRecordToDlt` / `handleRetryableIndexedRecord` 的 `RetryWindow` 仅观察 `Set.of(failedTp)`，若尾分区先被撤销后重分配回同一线程可能触发一次可幂等吸收的尾分区回拨 |
| **C13** | 重试休眠期重平衡分配新分区后，新分区永久处于 `KafkaConsumer.paused()` 饥饿状态且 `container.isPaused()==false` | [IngressBatchErrorHandler.java:725-744](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L725-L744) 的 `finally` 改为遍历 `consumer.assignment()`，对 `currentlyPaused.contains(tp) && !container.isPartitionPauseRequested(tp) && !prePaused.contains(tp)` 执行 `consumer.resume` | 1) 既有 `c13`（休眠前外部 `pausePartition` + 缩容接管新分区）；2) 独立探针 `auditProbe1`（`p0` 处于 `sleepWithConsumerHeartbeat` 期间对同消费者活跃兄弟分区 `p1` 调用 `container.pausePartition(p1)`，随后 `resumePartition(p1)` 并发送新消息）；3) 独立探针 `auditProbe1b`（`p0` 重试休眠期间对 `p0` 自身调用 `pausePartition(p0)`，随后恢复故障并 `resumePartition(p0)`）；4) 独立探针 `auditProbe1c`（休眠期整容器 `control.pause()` + `control.resume()`） | 既有 `c13` 与 `auditProbe1c` 通过；但 **`auditProbe1` 与 `auditProbe1b` 在真实 KRaft Broker 上 100% 复现永久分区暂停**：`auditProbe1` 输出 `p1Resumed=false, isPartitionPauseRequested(p1)=false, isPartitionPaused(p1)=false, committedP1=2, expectedP1=3`；`auditProbe1b` 输出 `p0Resumed=false, isPartitionPauseRequested(p0)=false, isPartitionPaused(p0)=false, committedP0=7, expectedP0=8` | **失败（阻断）** | **P0 阻断**：`sleepWithConsumerHeartbeat` 直接调用 `consumer.pause` 且 `finally` 以 `!container.isPartitionPauseRequested(tp)` 跳过 `resume`，导致 `ListenerConsumer.pausedPartitions` 失同步，分区永久停止消费且控制面与容器均报告未暂停（详见证据 §15.5） |
| **C14** | 非 `INGRESS`（`DELIVERY`）批次 `[healthyA, malformed]` 前置写 DLT 瞬时失败恢复时，将未进入业务 `handler` 的 `healthyA` 拖入 `delivery.DLT` | [KafkaQueueAdapter.java:229-265](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L229-L265) 删除 `publishMalformedRecordToDlt` 与 `DltPublishFailureException`，按序解码至首个确定性坏载荷后先执行前缀 `invokeBatchHandler`，再经 `BatchListenerFailedException` 统一走 `VerifiedDeadLetterPublishingRecoverer` | 既有 `c14`（`DELIVERY` `[deliv-healthy-A, malformed]`，DLT 前 2 次失败第 3 次成功） | `delivery-0` Broker 位点精确推进至 `base+2`，`handlerReceived=["deliv-healthy-A"]`，`delivery.DLT-0` 仅含 `["k-malformed"]` 且身份头为 `delivery/0/(base+1)`，0 健康记录入 DLT | **通过** | 仅覆盖 `InvalidProtocolBufferException`/`JsonProcessingException`/`IllegalArgumentException`/空载荷 4 类确定性解码错误；其余异常走系统错误路径 |
| **C02 / C06** | 前序失败重试或多分区坏字节混合导致单条损坏记录被重复写入 `.DLT`（2–3 份） | 同 C14 统一前缀截断与 `VerifiedDeadLetterPublishingRecoverer` 单路径隔离，删除 `originalIndices` 映射表 | 1) 既有 `c02`（2 分区混合坏字节与业务冲突）、`c06`（`[A重试2次, mal1(首DLT失败), mal2, B冲突, C]`）与 `consecutiveLeadingMalformedRecords`；2) 独立探针 `auditProbe4`（真实 `@QueueListener(groupByKey=true)` 交错分组失败 `[k1:A, k2:B, k1:C(fail), k-mal, k1:D]`） | `c02`：`dlt0=["k-mal-p0","k-p0-bad"]`、`dlt1=["k-p1-bad"]` 均严格单份；`c06`：`processed=["c06-A","c06-C"]`、`dlt=["k-mal-1","k-mal-2","k-b-conflict"]` 均严格单份；`auditProbe4` 交错分组触发 `BATCH_INDEX_MAPPING_FAILED` 保持位点 `base` 且 0 DLT，恢复后位点至 `base+5` 且 `dlt=["k-mal"]` 单份 | **通过** | 常规前序重试零重复 DLT；仅在 DLT Broker ACK 成功后 `commitSync` 失败/崩溃场景（C04）产生合法 at-least-once 重放并保持一致 `DLT_ORIGINAL_TOPIC/PARTITION/OFFSET` 身份头 |
| **C10** | `OFFLINE_PUSH` 单条批次直接抛出 `OfflinePushDeliveryException(TERMINAL_FAILED)` 丧失 0 退避快路径，退化为全量重试 | [KafkaQueueAdapter.java:301-306](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L301-L306) 对 `!INGRESS && batch.size()==1 && isNonRetryableFailure(e)`（排除 `BatchFailureMappingException` 与原生 `BatchListenerFailedException`）绑定 `records.get(0)` 抛 `BatchListenerFailedException` | 1) 既有 `c10`（单条终态、临时错误、独立消费组 2 条无索引批次）；2) 独立探针 `auditProbe5`（真实 `@QueueListener` + `QueueListenerBeanPostProcessor` 链路，覆盖单条终态、2 条批次带索引 `BatchMessageProcessingException(1, ..., Terminal)` 与 `BatchFailureMappingException`） | 单条终态 `singleTerminalCalls==1`（0 额外重试）直达 `offlinepush.DLT`；2 条带索引终态 `indexedBatchTerminalCalls==1` 且第 1 条提交、第 2 条直达 DLT；`BatchFailureMappingException` 重试 3 次（未被误分类为 0 退避永久坏消息）；多条无索引终态不 0 退避 | **通过** | `OFFLINE_PUSH` 业务监听器 `OfflinePushEventListener.onBatch` 契约与 `KafkaQueueAdapter` 一致；无跨主题回归 |
| **C07** | 单分区故障调用父容器 `container.pause()` 冻结整 Pod 全部并发线程与健康分区 | [IngressBatchErrorHandler.java:580-585](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L580-L585) 改用 `container.pausePartition(tp)` 并记录 `errorPausedPartitions`；[KafkaQueueAdapter.java:359-374](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L359-L374) 联动 `QueueListenerControl` 与 `ImMetrics` | 1) 既有 `c07`（`concurrency=2`，`p0` 故障暂停期间向 `p1/p2/p3` 发消息，`control.resume` 恢复）；2) 独立探针 `auditProbe8`（`app1` 故障暂停后 `app2` 扩缩容接管并处理 `ingress-2/3`，随后 `app2` 关闭分区回迁 `app1`） | `c07`：`p0` 暂停停在 `b0` 且 `control.paused()==true`，健康分区 `p1/p2/p3` 实时推进至 `b+1`，`control.resume` 恢复 `p0`；`auditProbe8`：`app2` 成功接管并提交 `ingress-2/3`，但 `app1` 在失去所有权期间仍保持 `app1PauseRequestedForMoved0=true` 与 `app1ControlPaused=true`，回迁后 `autoRepausedOnReturn=true`，需调用 `app1.control().resume` 解除 | **通过（含 P2 运维风险）** | 1) P2：故障分区迁移至其他 Pod 处理完毕后，旧 Pod 仍保留 `requestedPartitionPauses` 与 `errorPausedPartitions`（gauge 与 `control.isPaused()` 持续告警，分区回迁时自动再暂停，但可经 `control.resume` 恢复）；2) 受限于 §15.5 阻断项，重试休眠期外部并发触发 `pausePartition` 会导致永久暂停 |
| **C04** | DLT Broker ACK 成功后 `commitSync` 失败的恢复与业务幂等 | [IngressBatchErrorHandler.java:354-366](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L354-L366) 捕获 `commitOffsets` 异常后回拨 `remainingRecoveryOffsets` 并暂停 `failedTp` | 1) 既有 `c04`（同 `groupId` 重启新消费者恢复）；2) 独立探针 `auditProbe7`（同一消费者经 `control.resume()` 原地恢复） | 两种恢复路径下，暂停期真实 Broker 位点均停在 `base+1`（不越过 B）；恢复后推进至 `base+3`，`executions=["A","C"]` 零业务重复，at-least-once DLT 记录均携带一致 `ingress/0/(base+1)` 身份头 | **通过** | 无额外阻断风险；与 §1.1 第 2/4 条一致 |

---

### 15.2 真实嵌入式 KRaft Broker 复验与既有测试质量审计

1. **既有测试真实性与盲区核查**：
   - `KafkaQueueAdapterEmbeddedBrokerP001Test`（12 项）均使用真实 `EmbeddedKafkaKraftBroker`（Kafka 4.4.0）与 `AdminClient.listConsumerGroupOffsets` 查询 Broker 实际提交位点，未发现跳过测试、放宽位点断言或以 `MockConsumer` 冒充 Broker 位点的情况。
   - 核查出既有测试集的 **3 处覆盖盲区** 并已在 [KafkaQueueAdapterP001Round2IndependentAuditTest.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Round2IndependentAuditTest.java) 补测：
     - **盲区 1（C12 触发强度）**：既有 `c12` 未断言 `c1` 首次失败批实际包含全部 4 个分区，也未断言重平衡后 `c1` 对陈旧 4 分区批次的执行次数为 0；独立 `auditProbe2` 实测确认 `c1BatchSizes=[4, 2, 2, 2]` 且 `staleFullBatchAfterRevoke=0`，`auditProbe3` 补充验证了 DLT 重试休眠期重平衡，均通过。
     - **盲区 2（装配链路缺失）**：既有 12 项全部直接调用 `adapter.subscribeBatch`，绕过了 `@QueueListener` + `QueueListenerBeanPostProcessor` 反射分发、`groupByKey=true` 及单条消费链路；独立 `auditProbe4`、`auditProbe5`、`auditProbe6` 走完整注解装配链路在真实 Broker 上验证通过。
     - **盲区 3（C13 并发时序）**：既有 `c13` 仅在进入重试休眠**之前**调用 `container.pausePartition(externallyPausedTp)`（此时 `ListenerConsumer.pausePartitionsIfNecessary()` 已将其登记进 `pausedPartitions`），未覆盖在重试休眠**期间**调用 `container.pausePartition(tp)` 的竞态；独立 `auditProbe1` 与 `auditProbe1b` 暴露了该场景下的 100% 永久分区暂停缺陷。

2. **真实 KRaft Broker 3 轮重平衡稳定性实测**：
   - 命令：连续 3 轮执行 `KafkaQueueAdapterEmbeddedBrokerP001Test`（12 项）+ `auditProbe2` + `auditProbe3`（每轮 14 项、`--rerun-tasks`）。
   - 结果：**Round 1 通过（38s，14/14）**、**Round 2 通过（35s，14/14）**、**Round 3 通过（34s，14/14）**，合计 **42/42 全绿，0 抖动**。

---

### 15.3 代码质量、状态机、热路径、依赖与兼容性复验

| 审查维度 | 实测结论与源码/字节码依据 |
| --- | --- |
| **重复 Kafka 状态管理收敛** | **未彻底收敛（引发本轮阻断缺陷）**。`KafkaQueueAdapter`（673→611 行）与 `DltPublishFailureException` 删除达标；但 `IngressBatchErrorHandler` 从第一轮 648 行增至 **1,019 行（+57%）**，并行维护 `activeRetries`、`retryStates`、`errorPausedPartitions`、`lastPauseException` 4 套状态。经 `javap` 核查 `spring-kafka-4.2.0.jar`：`ListenerConsumerRebalanceListener.onPartitionsRevoked` **从未调用** `commonErrorHandler.clearThreadState()`（仅在消费者关闭时调用），[IngressBatchErrorHandler.java:96-103](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L96-L103) 的设计注释与 [KafkaQueueAdapterP001Test.java:332](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Test.java#L332) 手工调用 `clearThreadState()` 模拟撤销的桩逻辑与框架实际行为不符；更关键的是，`sleepWithConsumerHeartbeat` 绕过 `ListenerConsumer.pausedPartitions` 直接操控 `consumer.pause/resume`，直接制造了 `auditProbe1`/`auditProbe1b` 永久暂停故障。 |
| **正常热路径 RPC / Redis / Kafka 成本** | **通过，无退化**。`IngressP001AcceptanceTest` 实测批大小 `1 / 50 / 200 / 500` 均保持 `claimCalls=1, bindCalls=1, completeCalls=1, historyCalls=1, deliveryCalls=1`（均值 `0.445 / 3.414 / 7.696 / 10.331 ms`）；单次指纹计算保留；无额外同步 RPC、Redis 或 Kafka 往返。 |
| **`postmaster` 租约释放、自抑制与复杂度** | **通过**。[IngressEventListener.java:273-315,969-1010](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L273-L315) 已删除 `UniqueIngressEntry.originalIndices`、`ClaimOutcome.claimByKey` 及 `validateGroupSendPermissions` 重复判空；`pendingKeys` 改为 `LinkedHashSet` 消除 `ArrayList.removeAll` O(n²)；`acquireClaims` 释放尾项前将兜底集合收窄为 `prefixAcquiredKeys` 并校验 `releaseFailure != exception`，`scenario14` 验证共用同一异常实例时 0 自抑制且仅 2 次无重叠 `releaseBatch` 调用。 |
| **测试依赖对生产运行环境的影响** | **通过，零污染**。对 `:infra-queue`、`:postmaster`、`:postbox`、`:postman`、`:postoffice`、`:bootstrap-all` 6 个模块执行 `./gradlew --offline ...:dependencies --configuration runtimeClasspath` 核验，`log4j` 匹配数为 **0**；仅 `:infra-queue:testRuntimeClasspath` 含标准 `org.apache.logging.log4j:log4j-api:2.26.1` 与 `log4j-to-slf4j:2.26.1`（无 `log4j-core`，无自造 API）。 |
| **跨主题、单条消费与 Chronicle 兼容性** | **通过**。`ChronicleQueueAdapter` 与 `postoffice`/`postman`/`postbox` 生产源码零改动；真实 Broker `auditProbe5`（`OFFLINE_PUSH`）、`c14`（`DELIVERY`）、`auditProbe6`（`@QueueListener(batch=false)` 单条消费）与三下游服务全部单测通过。 |

---

### 15.4 六模块回归与 JUnit XML 实际报告统计

- `git diff --check`：通过（0 格式问题）；本轮独立复验未修改任何生产源码。
- `cd server && ./gradlew --offline compileJava`：通过（全部架构边界校验与 `verifyCodeConventions` 通过）。
- 全量 6 模块 `--rerun-tasks` 执行结果（解析自各模块 `build/test-results/test/TEST-*.xml`）：

| 模块 | 测试套件数 | 用例总数 | Passed | Failures | Errors | Skipped | 说明 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `:common-core:test` | 27 | 72 | 72 | 0 | 0 | 0 | 全通过 |
| `:infra-queue:test` | 10 | 84 | 82 | **2** | 0 | 0 | 既有 74 项全通过；独立新增 `KafkaQueueAdapterP001Round2IndependentAuditTest` 10 项中 8 项通过，**`auditProbe1` 与 `auditProbe1b` 失败（复现永久分区暂停阻断缺陷）** |
| `:postmaster:test` | 15 | 105 | 105 | 0 | 0 | 0 | 全通过 |
| `:postoffice:test` | 26 | 97 | 97 | 0 | 0 | 0 | 全通过 |
| `:postman:test` | 5 | 28 | 28 | 0 | 0 | 0 | 全通过 |
| `:postbox:test` | 10 | 38 | 38 | 0 | 0 | 0 | 全通过 |
| **合计** | **93** | **424** | **422** | **2** | **0** | **0** | 0 跳过；2 项失败均对应真实 Broker 永久分区暂停阻断项 |

---

### 15.5 阻断问题与最小修复建议

#### 阻断项 #1（P0-阻断）：重试休眠期间触发 `container.pausePartition(tp)` 后分区永久暂停且状态不可见

- **严重等级**：P0（阻断合并，命中“永久暂停”硬红线）
- **文件路径及行号**：[IngressBatchErrorHandler.java:725-744](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L725-L744)（`sleepWithConsumerHeartbeat` `finally` 块）
- **触发条件**：
  1. 消费线程持有分区（如 `p0`、`p1`）并进入 `sleepWithConsumerHeartbeat`（该方法直接调用 `consumer.pause(toPause)`，未将分区加入 Spring Kafka `ListenerConsumer.pausedPartitions`）；
  2. 在休眠期间，运维/控制面调用 `container.pausePartition(p1)` 或 `container.pausePartition(p0)`（亦可在 `concurrency > 1` 场景下，因同容器另一子线程发生会话超时/`CommitFailedException` 并对已迁至当前线程的分区调用父容器 `container.pausePartition(tp)` 触发）；
  3. 后续调用 `container.resumePartition(tp)`（或 `QueueListenerControl.resume`）解除暂停。
- **根因与框架字节码证据**：
  - Spring Kafka 4.2.0 `ListenerConsumer.pausePartitionsIfNecessary()` 仅对满足 `isPartitionPauseRequested(tp) && !consumer.paused().contains(tp)` 的分区执行暂停并将其加入 `ListenerConsumer.pausedPartitions`；
  - `ListenerConsumer.resumePartitionsIfNecessary()` 仅对满足 `!isPartitionPauseRequested(tp) && this.pausedPartitions.contains(tp)` 的分区调用 `consumer.resume`；
  - `IngressBatchErrorHandler.java:734` 在 `finally` 中判断 `!container.isPartitionPauseRequested(tp)`，跳过对 `tp` 的 `consumer.resume`，使 `tp` 留在 `consumer.paused()` 中却永远无法进入 `ListenerConsumer.pausedPartitions`，后续 `resumePartition(tp)` 永久失效。
- **实际后果**：`tp` 永久停止拉取新消息，且 `container.isPartitionPauseRequested(tp)`、`container.isPartitionPaused(tp)` 与 `QueueListenerControl.isPaused()` 均为 `false`，仅重启进程可恢复。
- **复现证据**：
  - [KafkaQueueAdapterP001Round2IndependentAuditTest.java:149-206](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Round2IndependentAuditTest.java#L149-L206)（`auditProbe1`）：`p1Resumed=false, isPartitionPauseRequested(p1)=false, isPartitionPaused(p1)=false, committedP1=2, expectedP1=3`。
  - [KafkaQueueAdapterP001Round2IndependentAuditTest.java:208-266](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Round2IndependentAuditTest.java#L208-L266)（`auditProbe1b`）：`p0Resumed=false, isPartitionPauseRequested(p0)=false, isPartitionPaused(p0)=false, committedP0=7, expectedP0=8`。
- **最小修复方案**：
  - 在 [IngressBatchErrorHandler.java:732-736](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L732-L736) 将 `!container.isPartitionPauseRequested(tp)` 改为 `!container.isPartitionPaused(tp)`（经字节码核实 `KafkaMessageListenerContainer.isPartitionPaused(tp)` 等价于 `ListenerConsumer.pausedPartitions.contains(tp)`）：
    - 休眠前已暂停或重平衡 `repauseIfNeeded` 已登记到 `pausedPartitions` 的分区保持暂停；
    - 休眠期间由 `sleepWithConsumerHeartbeat` 临时暂停且尚未进入 `pausedPartitions` 的分区在 `finally` 先归还 `consumer.resume`，随后 `ListenerConsumer.pollAndInvoke()` 在下一次 `doPoll()` 之前由 `pausePartitionsIfNecessary()` 原子完成 `consumer.pause` 与 `pausedPartitions.add`，从而保证零消息泄漏且 `resumePartition` 可 100% 恢复。
- **对应回归测试**：修复后直接重跑 `KafkaQueueAdapterP001Round2IndependentAuditTest`（10/10 全绿）及 `KafkaQueueAdapterEmbeddedBrokerP001Test`（12/12 全绿，含既有 `c13`）。

#### 非阻断改进项（P2，建议随阻断项一并收敛）

1. **修正 `clearThreadState()` 错误契约假设与尾分区重分配跟踪**：删除 [IngressBatchErrorHandler.java:96-103](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L96-L103) 中关于 `onPartitionsRevoked` 调用 `clearThreadState()` 的不实注释，调整 `KafkaQueueAdapterP001Test` 对应模拟，并将 `recoverDeterministicRecordToDlt` / `handleRetryableIndexedRecord` 传入 `sleepWithConsumerHeartbeat` 的重分配观察集合扩展为 `remainingRecoveryOffsets.keySet()`。
2. **收紧 `VerifiedDeadLetterPublishingRecoverer` 空元数据校验**：[VerifiedDeadLetterPublishingRecoverer.java:65](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/VerifiedDeadLetterPublishingRecoverer.java#L65) 将 `metadata != null && (...)` 改为 `metadata == null || (...)` 时抛 `KafkaException`。
3. **收敛 `errorPausedPartitions` 残余与准生产集群待验项**：在分区已脱离当前容器分配或外部直接 `resumePartition` 后同步收敛 `ImMetrics` 暂停分区水位；并在准生产环境补测 §6 所列多 Broker 切主、真实 Redis Cluster + PostgreSQL、2PC 事务发送及 24h 长稳场景。

### 15.6 最终裁定

**结论：C. 不通过。**

第一轮验收指出的 C12、C14、C02/C06、C10、C07、C04 及 `postmaster` 热路径冗余均已获真实 KRaft Broker 与六模块回归验证通过；但在 C13 的边界交互中，独立复验在真实嵌入式 KRaft Kafka Broker 上稳定复现了重试休眠期触发 `pausePartition` 后的**永久分区暂停**阻断缺陷（`auditProbe1` / `auditProbe1b`）。须先按 §15.5 完成最小修复并令全部 424 项用例（含新增 10 项独立探针）全绿后，再行复核放行进入 P0-02。

---

## 16. 第三轮最小修复与回归结果

### 16.1 C13 根因与框架字节码核验

- 经 `javap` 核对 `spring-kafka-4.2.0.jar` 实际字节码：
  1. `ListenerConsumer.pollAndInvoke()` 执行顺序为 `pauseConsumerIfNecessary()`（字节码 33）→ `pausePartitionsIfNecessary()`（字节码 37）→ `doPoll()`（字节码 67）→ `invokeIfHaveRecords()`（字节码 199）→ `resumeConsumerIfNecessary()`（字节码 210）→ `resumePartitionsIfNecessary()`（字节码 221）。
  2. `ListenerConsumer.pausePartitionsIfNecessary()` 仅对满足 `isPartitionPauseRequested(tp) && !consumer.paused().contains(tp)` 的分区执行 `consumer.pause` 并登记到 `this.pausedPartitions`；`resumePartitionsIfNecessary()` 仅对满足 `!isPartitionPauseRequested(tp) && this.pausedPartitions.contains(tp)` 的分区执行 `consumer.resume`。
  3. `ConcurrentMessageListenerContainer.isPartitionPaused(tp)` 聚合子容器的 `KafkaMessageListenerContainer.isPartitionPaused(tp)`，后者直接判断 `ListenerConsumer.pausedPartitions.contains(tp)`。
- 第二轮实现中 `IngressBatchErrorHandler.sleepWithConsumerHeartbeat` 直接调用 `consumer.pause(toPause)` 而不进入 `ListenerConsumer.pausedPartitions`，但 `finally` 块以 `!container.isPartitionPauseRequested(tp)` 跳过 `consumer.resume`。当休眠期间收到 `container.pausePartition(tp)` 请求时，`tp` 滞留在 `consumer.paused()` 中导致 `pausePartitionsIfNecessary()` 跳过登记，`pausedPartitions` 缺失 `tp`，最终造成后续 `container.resumePartition(tp)` 永久失效。

### 16.2 实际生产代码修改范围与复杂度对照

本轮严格限定为局部最小修复，仅修改 2 个生产文件，未新增任何类、字段级状态容器、线程池、定时任务或新恢复机制：

| 生产文件 | 修改前行数 | 修改后行数 | 净变化 | 修改内容 |
| --- | ---: | ---: | ---: | --- |
| [IngressBatchErrorHandler.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java) | 1,019 | 1,027 | **+8 行** | 1) [第 743 行](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L743) 将 `!container.isPartitionPauseRequested(tp)` 改为 `!container.isPartitionPaused(tp)` 并补中文职责注释；2) [第 99 行](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L99) 修正 `clearThreadState()` 注释以匹配 Spring Kafka 4.2.0 实际生命周期；3) 既有 `RetryWindow` 记录 `recoveryPartitions`（`recoveryOffsets.keySet()`），`onPartitionsAssigned` 与 `recoverDeterministicRecordToDlt` 局部累计重分配分区，防止已重分配尾分区被回拨到旧 offset |
| [VerifiedDeadLetterPublishingRecoverer.java](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/VerifiedDeadLetterPublishingRecoverer.java) | 90 | 93 | **+3 行** | [第 65-75 行](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/VerifiedDeadLetterPublishingRecoverer.java#L65-L75) 收紧 `RecordMetadata` 校验：`metadata == null` 视为无法确认 broker ACK 并抛 `KafkaException` |

- `IngressBatchErrorHandler` 实例级状态字段数量不变（仍为原有 4 个字段），未增加任何新的状态管理职责。

### 16.3 修复前后暂停状态及 Broker 位点对照

全部位点通过 `AdminClient.listConsumerGroupOffsets` 从真实嵌入式 KRaft Kafka 4.4.0 Broker 读取：

| 场景 / 用例 | 修复前实测（红测） | 修复后实测（绿测） | 暂停期间消息安全 | 恢复后消费完整性 |
| --- | --- | --- | --- | --- |
| `auditProbe1`（休眠期暂停兄弟分区 `p1` 后恢复） | **失败**：`p1Resumed=false, isPartitionPauseRequested(p1)=false, isPartitionPaused(p1)=false, committedP1=0, expectedP1=1` | **通过**：`p1Resumed=true, isPartitionPauseRequested(p1)=false, isPartitionPaused(p1)=false, committedP1=5, expectedP1=5` | 无泄漏（见 `auditProbe9` 9a） | `probe1-p1-after` 完整消费并精确提交 |
| `auditProbe1b`（休眠期暂停失败分区 `p0` 自身后恢复） | **失败**：`p0Resumed=false, isPartitionPauseRequested(p0)=false, isPartitionPaused(p0)=false, committedP0=2, expectedP0=3` | **通过**：`p0Resumed=true, isPartitionPauseRequested(p0)=false, isPartitionPaused(p0)=false, committedP0=12, expectedP0=12` | 无泄漏（见 `auditProbe9` 9b） | `probe1b-p0-0` 完整消费并精确提交 |
| `auditProbe1c`（休眠期整容器 `control.pause` + `resume`） | 通过（`committedP0=1`） | **通过**：`isContainerPaused()==true` 时位点停在 `b0`；恢复后推进至 `b0+1`（`committedP0=6`） | 零泄漏、零位点推进 | `probe1c-p0-0` 完整消费并提交 |
| `auditProbe9`（9a 休眠期暂停兄弟分区 + 9b 休眠期暂停失败分区，暂停期间双向注入新探针消息） | 新增严格双向验证 | **通过**：9a 暂停后 `isPartitionPaused(p1)==true`，追加 2 条探针消息 500ms 内 0 消费、`committedOffset(p1)==b1`；9b 暂停后 `isPartitionPaused(p0)==true` 且故障已清除、追加新探针消息 500ms 内 0 消费、`committedOffset(p0)==b0Self` | **零泄漏、零无依据位点推进** | 9a `resumePartition(p1)` 后 2 条全消费且位点 `b1+2`；9b `resumePartition(p0)` 后原消息与新消息全消费且位点 `b0Self+2` |
| `auditProbe10`（`concurrency=2` 子容器休眠期暂停同子容器兄弟分区，同时向暂停分区与另一子容器健康分区发消息） | 新增并发双向验证 | **通过**：另一子容器健康分区实时推进 `+1`；触发分区重试成功推进 `+1`；暂停兄弟分区 `isPartitionPaused==true`、0 消费、`committedOffset==base` | **零泄漏，健康子容器不阻塞** | `resumePartition` 后消费 `p10-sibling-paused` 且位点推进至 `base+1`，`isPartitionPaused==false` |
| `c13`（休眠前外部已暂停分区 + 缩容接管新分区） | 通过 | **通过**：全部新接管分区自动恢复消费并提交 `+1`；预先暂停分区持续 `isPartitionPaused==true` 且 0 消费 `c13-ext-paused` | 零泄漏 | 显式 `resumePartition` 后消费并提交 `+1` |
| `c12` / `auditProbe2` / `auditProbe3`（重平衡撤销部分分区） | 通过 | **通过**：8/8 消息全部完成，`staleFullBatchAfterRevoke=0`，4 分区位点精确 `+2`，0 DLT | 撤销分区零非法 `resume` 或提交 | 保留与迁移分区均完整消费 |

### 16.4 三轮真实 Broker 稳定性回归与六模块全量回归

1. **真实嵌入式 KRaft Broker 连续 3 轮非缓存回归**：
   ```bash
   cd server
   for r in 1 2 3; do
     ./gradlew --offline :infra-queue:test \
       --tests '*KafkaQueueAdapterP001Round2IndependentAuditTest' \
       --tests '*KafkaQueueAdapterEmbeddedBrokerP001Test' \
       --rerun-tasks
   done
   ```
   - Round 1：`BUILD SUCCESSFUL`（1m 2s，24/24 通过，0 跳过）
   - Round 2：`BUILD SUCCESSFUL`（51s，24/24 通过，0 跳过）
   - Round 3：`BUILD SUCCESSFUL`（49s，24/24 通过，0 跳过）
   - 合计：**3 轮 × 24 场景 = 72/72 全通过，零抖动**。

2. **六模块全量编译、门禁与 `--rerun-tasks` 回归（实际 JUnit XML 汇总）**：
   ```bash
   cd server
   ./gradlew --offline compileJava
   ./gradlew --offline :common-core:test :infra-queue:test :postmaster:test :postoffice:test :postman:test :postbox:test --rerun-tasks
   git diff --check
   ```

| 模块 | 测试套件数 | 测试总数 | 成功数 | 失败数 | 错误数 | 跳过数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `:common-core:test` | 27 | 72 | 72 | 0 | 0 | 0 |
| `:infra-queue:test` | 10 | 88（原有 84 + 本轮新增 4） | 88 | 0 | 0 | 0 |
| `:postmaster:test` | 15 | 105 | 105 | 0 | 0 | 0 |
| `:postoffice:test` | 26 | 97 | 97 | 0 | 0 | 0 |
| `:postman:test` | 5 | 28 | 28 | 0 | 0 | 0 |
| `:postbox:test` | 10 | 38 | 38 | 0 | 0 | 0 |
| **合计** | **93** | **428** | **428** | **0** | **0** | **0** |

- `compileJava`、全部架构边界任务（`verifyQueueArchitectureBoundary`、`verifyHistoryArchitectureBoundary`、`verifyBusinessStorageArchitectureBoundary`、`verifyStateArchitectureBoundary`、`verifyCodeConventions`）与 `git diff --check` 全部通过。

### 16.5 非阻断随修项处理情况

1. **`clearThreadState()` 注释与模拟测试对齐**：修正 [IngressBatchErrorHandler.java:99](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L99) 注释，移除 [KafkaQueueAdapterP001Test.java:312](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterP001Test.java#L312) 手工调用 `clearThreadState()` 模拟 `onPartitionsRevoked` 的不实桩代码，确认仅靠 `onPartitionsAssigned` 即可正确拦截同分区撤销重分配。
2. **`VerifiedDeadLetterPublishingRecoverer` 空 `RecordMetadata` 校验**：新增 `verifiedDeadLetterRecovererShouldRejectNullRecordMetadataWithoutAdvancingSourceOffset` 先复现红测，修复后确认 `metadata == null` 抛出 `KafkaException`、`IngressBatchErrorHandler` 暂停 `p0` 且零 `commitSync`；同步修正 [KafkaQueueAdapterTest.java](../../../infra/infra-queue/src/test/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapterTest.java#L412-L420) 中 4 处未桩 `RecordMetadata` 的既有 `mock(SendResult)`，不降低任何断言标准。
3. **尾分区重分配观察集合**：新增 `reassignedTrailingPartitionDuringDltRetrySleepMustNotBeSeekedBackToStaleOffset` 先复现红测（修复前 `consumer.seek(p1, 20L)` 被误调），在 `RetryWindow` 纳入 `recoveryOffsets.keySet()` 并在 `recoverDeterministicRecordToDlt` 透传 `reassigned` 后转绿。

### 16.6 剩余技术债与 P0-01 最终放行结论

- **剩余非阻断技术债（暂缓，不阻塞 P0-01）**：
  1. `IngressBatchErrorHandler` 体积为 1,027 行，属自协调重试实现，后续在 P2 复杂度治理阶段可结合 Spring Kafka 升级窗口评估进一步收敛；
  2. 故障分区因重平衡迁移至其他 Pod 后，旧 Pod 仍保留 `requestedPartitionPauses` 与 `errorPausedPartitions`（迁移后由新 Pod 正常消费，回迁时自动再暂停并可经 `control.resume` 恢复，`auditProbe8` 已实测确认）；
  3. 准生产多节点集群级实验（§6 所列多 Broker `min.insync.replicas=2` 切主、真实 Redis Cluster + PostgreSQL 联调、2PC `transactional-send=true` 与 24h 长稳）按整改计划在准生产验收阶段补测。
- **最终结论**：**满足 P0-01 最终放行条件（通过，可进入 P0-02）。**全部阻断缺陷（第一轮 C12/C13/C14/C02/C06/C10 及第二轮复验检出的 C13 休眠期并发 `pausePartition` 永久暂停）均已闭环，3 轮 72/72 真实嵌入式 KRaft Broker 回归与 6 模块 428/428 全量回归零失败、零跳过，无正常消息丢失、无依据位点推进、健康消息误隔离、永久暂停或跨主题回归。

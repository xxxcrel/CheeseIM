# infra-queue/ARCH.md — 队列运行时基础设施事实快照

> Kafka/Chronicle 驱动、监听器装配与 Kafka DLT 实现。队列业务契约仍归 `common-core` 所有，核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)。

## 1. 模块边界

- `common-core.queue` 只保留 `QueueAdapter`、消息/订阅模型、handler、生产者接口、监听注解和 DLT port；
- 本模块实现 Chronicle 单机队列、Kafka 集群队列、`@QueueListener` 注册、topic 契约校验和 Kafka DLT 操作；
- feature 只允许 import `com.cheeseocean.im.common.core.queue.*`，不得 import `com.cheeseocean.im.infra.queue.*`；
- 本模块是 library，不是独立服务，不增加 RPC 或网络跳数。

## 2. 装配契约

- Spring Boot 通过 `AutoConfiguration.imports` 加载三个自动配置，不依赖 feature 扩大 component scan；
- `cheeseim.queue.type=chronicle`（默认）只创建 Chronicle adapter，不创建 Kafka producer/admin；
- `cheeseim.queue.type=kafka` 创建 byte[] Kafka producer、Kafka adapter，并校验主 topic 与 DLT 契约；
- `QueueAdapter`、监听后处理器和 DLT port 均允许调用方提供自定义 Bean 覆盖默认实现；
- DLT 实现只有在存在 `DltRedriveAuditStore` 时装配，普通业务进程不会获得运维操作端口。
- listener runtime 持有每个 `Subscription`，Spring context 关闭时逆序 unsubscribe；Chronicle poller 先等待
  当前 handler 结束，30 秒后才强制中断，避免正常滚动发布遗留非 daemon 线程或无条件打断处理中批次。

## 3. 性能与可靠性不变量

- Kafka 与 Chronicle 的 `Message` 类型解码统一使用 `QueueMessageMapper`，历史事件由 `ProtoHistoryEventMapper` 解码为领域事件，内部载荷为 `ProtoQueueMessage` 与 `ProtoQueueHistoryEvent`。

- 同会话消息 key 必须稳定映射到同一 Kafka partition；
- 消费确认必须发生在 handler 成功之后，失败按统一 consumer policy 重试并进入 DLT；
- Kafka 与 Chronicle 使用相同 payload 语义：protobuf/byte[] 不经过对象 JSON 二次编码；
- Kafka 发布模式由 `cheeseim.queue.kafka.transactional-send` 控制：默认构造器为 `true`（建立本地 producer 事务并等待提交），集群配置 `application-cluster.yml` 默认置 `false`（幂等 producer + `acks=all` 直发，支持 `sendAsync` 返回非阻塞 broker ACK `CompletableFuture`）；两种模式均不声明消费 offset 与下游写入原子提交；
- 业务消费与 DLT 运维查询强制 `read_committed`，默认启用 `CooperativeStickyAssignor`（避免滚动扩缩容 Stop-The-World rebalance）与 `session.timeout.ms=30000` / `max.poll.interval.ms=300000`；不可将未提交/已 abort 的事件当作有效输入；
- KafkaTemplate 仅保留字节级模板（`ByteArraySerializer`），业务不得绕过 `QueueAdapter` port；
- batch listener 默认按 `groupByKey=true` 保留同 key 分组顺序；声明 `groupByKey=false` 的批监听器（`IngressEventListener`、`HistoryEventListener`、`DeliveryEventListener`）整批接收后在业务内部按需分桶保序；`QueueListenerBeanPostProcessor` 仅接受直接抛出且未越界的 `BatchMessageProcessingException`（不解包外层 cause 链、不猜测分组首条），`groupByKey=true` 仅在全局前序 `[0, candidateIdx)` 均有处理依据时才映射为原始下标，分组交错导致前序未完成时抛出 `BatchFailureMappingException`；
- Kafka 批消费按原始记录顺序解码，遇首个确定性载荷错误（Protobuf/JSON 语法错误、空载荷或非法枚举值）即截断解码：先执行健康前缀业务处理，前缀成功后以绑定原 `ConsumerRecord` 的 `BatchListenerFailedException` 交由统一 `VerifiedDeadLetterPublishingRecoverer` 隔离，不再存在前置直发 DLT 旁路与独立索引表；非确定性解码异常按系统错误处理；
- Kafka 批消费仅对直接抛出且位于前缀业务批次边界内的 `BatchMessageProcessingException` 映射为绑定原 `ConsumerRecord` 的 `BatchListenerFailedException`；禁止负索引归零、越界索引截断以及原生 `BatchListenerFailedException`（含 cause 链）绕过映射；非 `INGRESS` 单条批次直接抛出明确 `NonRetryableQueueFailure`（如 `OFFLINE_PUSH` 终态失败）定位至唯一记录保留 0 退避直达 DLT，多条无索引批次不触发 0 退避以免误隔离健康记录；
- 确定性坏记录与反序列化坏字节仅在 `<topic>.DLT` 同分区发布获得 broker ACK 确认（`VerifiedDeadLetterPublishingRecoverer`，关闭 `verifyPartition` 防止分区降级为 `null`，并校验目标 topic/partition 与原记录身份头）后才提交并越过；
- `INGRESS` 批消费容器装配 `IngressBatchErrorHandler`（`isAckAfterHandle=false`）：无索引系统异常、映射异常、DLT 发布失败及可重试单条耗尽均执行有界重试，耗尽后逐分区安全回拨仍合法持有的受影响分区并调用 `container.pausePartition(tp)` 执行分区级暂停（不连坐同容器健康分区），通过 `ImMetrics.ingressPartitionPaused` 上报低基数暂停计数与分区水位并抛出携带 `topic`、`group`、`partition` 与恢复位点的 `IngressBatchConsumptionPausedException`（`QueueListenerControl.list` 可见且支持 `resume` 恢复）；重平衡撤销/重分配分区时立即终止旧批次重试且绝不提交或回拨已失去所有权的分区，仍持有分区回拨失败时停止受影响子容器强制重载位点；重试休眠结束时精确恢复非外部暂停的当前已分配分区（含重平衡新分配分区），不破坏控制面暂停或运维单分区暂停；其余 topic 批监听与单条监听保留原有 `DefaultErrorHandler` 恢复策略；
- cluster 环境的 topic 分区、副本、minISR、retention 必须通过启动校验；业务 Pod 是否拥有 DDL 权限由配置独立控制；
- Chronicle 支持按 `cheeseim.queue.chronicle.partitions` 本地分片路由（同 key 固定分片保序、跨分片按 `concurrency` 并行消费）与写入事件唤醒，消费失败按渐进退避（`min(base * attempt, base * 4)`，`common.yml` 默认 `max-attempts=5`）重试后进入 DLT，确保退避总跨度覆盖下游直推熔断恢复窗口；仅用于 all-in-one/本地单机，不是多副本生产后端。

## 4. 依赖方向

```text
feature ──compile──> common-core queue port
   └─────runtime──> infra-queue ──> common-core/common-api
                                  ├── Kafka
                                  └── Chronicle
```

根构建的 `verifyQueueArchitectureBoundary` 阻止 common-core 反向依赖驱动、feature import 实现包，
以及 infra-queue 反向依赖业务模块。

## 5. 改动检查

- [ ] 新增后端必须实现相同的 ACK、重试、DLT、key 顺序和 batch 语义；
- [ ] 不得在 feature 直接注入 `KafkaTemplate` 或 Chronicle API；
- [ ] 调整 topic 契约需同步 `distro/create-im-topics.sh`、cluster 配置、DLT runbook 和容量模型；
- [ ] 自动配置变更需验证 Chronicle/Kafka 两种 context 以及 all-in-one 单 Bean 装配；
- [ ] 大幅调整 consumer 并发前需确认 partition 数、下游 Mongo/Redis 容量与 rebalance 时间。

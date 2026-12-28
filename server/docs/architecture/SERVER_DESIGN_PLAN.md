# CheeseIM Server 源码设计与演进执行单

**状态　已完成**　｜　评估基线 `158312ae`（实际执行基线 `36c5fb9b`）　｜　规划日期 2026-12-28　｜　范围 `server/`

目标是让开发者只读一个入口就能判断成功条件、失败归属与下一次重试动作。保持七服务、存储引擎、协议、配置和已对外交付的行为。以 [架构评估](ASSESSMENT.md#二消息确认与故障恢复)、[存储契约](STORAGE.md)、[媒体设计](MEDIA_STORAGE.md) 和 [错误处理契约](ERROR_HANDLING_PLAN.md) 为约束。本单描述目标状态，当前事实由源码和实际验证决定。

## 1. 接手与放行

### 1.1 交接顺序

1. 从仓库根读 `AGENTS.md`、`docs/INDEX.md`、`server/AGENTS.md`、本卡模块的 `ARCH.md` 和相关设计节。执行下文盘点，记录实际基线 SHA、跟踪及未跟踪差异、JDK、Gradle、当前写入者。源码路径从 `server/` 起算，类名指同名 Java 文件，内部类型跟随外部类。行号仅作评估快照索引，实施按符号重新定位。
2. 负责人维护下表。开始一张卡前登记负责人、独占文件和前置卡。卡内“改”是允许调整的范围，“核”是必须追踪到的调用方或契约，确需修改先登记归属。每卡同步改测试。缺少行为覆盖先写能暴露偏差的断言，再改生产实现。普通卡只查差异、调用点和新文件。一个交付轮次接线完整后统一编译、跑测。
3. 同一文件同时只给一个写入者。上一卡交接时列出新增及删除符号、剩余调用方、未完成的方法和待验用例。其他 Agent 的变更以新基线单列，禁止覆盖或代为提交。冲突只暂停相应文件，继续无依赖任务。执行单的新行或证据由负责人统一写入。
4. 每卡五个可独立复核的检查项。执行者提交证据后，复核人逐条勾选并在行尾写证据定位。功能项要有具体断言和运行结果，静态项要有文件、符号或扫描结果。只有复核人可将状态设为“已验证”。用例缺失、跳过、环境受阻、过期结果、仅口头确认一律不得勾选。
5. 本轮不主动提交、推送、发布或改真实环境。回退以交付单元为界，同时恢复生产实现、调用方、测试和配置。未提交工作区只撤本轮自有差异。发现线上协议、持久化格式或同版本恢复语义必须改变时，单列反例和决策，另行对齐，不夹带到结构整理中。

### 1.2 基线差异与并行工作

评估快照含 23 个 Gradle 子模块。752 个生产 Java 文件中 28 个方法或构造器跨度达到 100 行。最近 100 个涉及生产 Java 的提交中，`IngressEventListener` 触及 19 次。用于选择复核样本。禁止把拆文件数量、方法行数、删除注释数量作为达标条件。

规划时工作树存在以下并行工作。执行时确认已合入、仍在开发或已撤销，记录差异来源。尚未合入的功能不纳入本单开发量，已经存在的行为必须保持。

| 关联卡 | 开始前核对 | 保护点 |
|---|---|---|
| 03、08、09 | `IngressEventListener`、`GroupFanoutEventListener`、`IngressCanonicalBatchTest`，新增 `IngressSendRejectionNotifier`、`IngressSendRejectionConvergenceTest`、`MessageSendRejectedProtocol` 及同名测试，`ContentType`、`ControlEventTypeEnum` | 若已接入，最终最早群拒绝且无历史映射才发拒绝事件，先可靠记录后尽力在线推送。前缀失败、旧映射重放、后缀尚未执行时不能提前通知。保留通知写失败重试 |
| 05、10、12 | `ConversationVisibilityResolver.resolveAckWatermark`、`AckWatermarkResolverTest`、`DeliveryStateServiceImpl`、`ReadStateServiceImpl`、`ConversationPermissionServiceImpl` 及测试、`ControlEventDeliveryScheduler` 及测试 | 不覆写新授权、水位、控制事件重试与投递补偿规则。先对比变更前后用例，再确定可共享的读取逻辑 |
| 06、14、19 | `ServerProperties`、`infra/config/src/main/resources/profiles/cluster.yml`、`perf/tcp-loadgen/`、`BENCHMARKS.md`、仓库外层 SDK 与站点文档 | 记录实际开关、工具与压测口径，不用评估快照覆盖工作区配置，不把其他任务纳入差异或回滚 |

### 1.3 任务总表

每轮完成一个可独立回退的关注点。表内同一轮有依赖时按编号串行交接。独立轮次可以并行准备，涉及共享文件必须串行。所有项默认“待做”，其余状态用“进行中 / 已改待验 / 已验证 / 受阻”。负责人栏填写实际执行人，证据栏填基线、diff 或报告路径、下一步。

| 卡 | 轮次 | 核心结果 | 前置 | 状态 | 负责人 / 证据 |
|---|---|---|---|---|---|
| 01 | R0 | 冻结行为与影响清单 | 无 | 已验证 | `r0-baseline` / 复核 `coordinator`；基线 `36c5fb9b`，`scratch/server-design-review/card-01-baseline.md` |
| 02 | R1 · P0 | 历史端口强制能力 | 01 | 已验证 | `r1-card02` / 复核 `coordinator`；11 必需抽象 + 3 单向委托 + 5 替身收敛，R1 8 模块单测全通 |
| 03 | R1 · P0 | 快照字段唯一解释 | 02 | 已验证 | `r1-card03` / 复核 `coordinator`；删 `recvId` + 新增 `MessageSlotSnapshotSupport`，R1 8 模块全通 |
| 04 | R2 · P1 | 拉取预算与续拉规则 | 03 | 已验证 | `r2-card04` / 复核 `coordinator`；新增 `MessagePullBudget` 净减 146 行，R2 跨模块全通 |
| 05 | R2 · P1 | 可见窗口与同步出口 | 04 | 已验证 | `r2-card04` / 复核 `coordinator`；整理 `getConversationReadSnapshots` 并保护 `resolveAckWatermark`，R2 全通 |
| 06 | R3 · P1 | 发送入口与消息所有权 | 02 | 已验证 | `r3-card06` / 复核 `coordinator`；`forGateway`/`forDurableRecovery` + sealed `PreparedSend`，R3 全通 |
| 07 | R3 · P1 | 发送阶段、租约和异步完成 | 06 | 已验证 | `r3-card06` / 复核 `coordinator`；补强 5 项租约/延迟回调/inflight 断言，R3 全通 |
| 08 | R4 · P1 | 批次冲突与有序恢复 | 03、07 | 已验证 | `r4-card08` / 复核 `coordinator`；`CommitBatchOutcome` 上移冲突恢复，R4 全通 |
| 09 | R4 · P1 | 提交后投递与群扩散 | 08 | 已验证 | `r4-card08` / 复核 `coordinator`；提取 `runPostCommitPipeline` 与 `processMultiPageJob`，R4 全通 |
| 10 | R5 · P1 | 在线路由与重试决策 | 09 | 已验证 | `r5-card10` / 复核 `coordinator`；`deliverBatch` 6 阶段 + `RequeueDecision` + 修 `withRetryMetadata` 污染，R5 全通 |
| 11 | R5 · P1 | 接收确认与离线边界 | 10 | 已验证 | `r5-card10` / 复核 `coordinator`；只读验证 `postoffice`/`postbox`/`postdepot`，R5 6 模块全通 |
| 12 | R6 · P2 | 会话变更与视图修复 | 05、09 | 已验证 | `r6-card12` / 复核 `coordinator`；整理候选与共享普通群过滤，R6 9 模块 802 用例全通 |
| 13 | R6 · P2 | 缓存失效最小能力 | 12 | 已验证 | `r6-card12` / 复核 `coordinator`；新增 `CacheInvalidationRegion` 删 6 个死方法，R6 全通 |
| 14 | R7 · P2 | 连接注册、替换与回滚 | 11 | 已验证 | `r7-card14` / 复核 `coordinator`；`addConnection` 4 阶段重构 + 4 项确定性并发测试，R7 全通 |
| 15 | R7 · P2 | 命令注册与异步入口 | 07、14 | 已验证 | `r7-card14` / 复核 `coordinator`；`MessageHandlerFactory`→`MessageHandlerRegistry` + 重复命令 fail-fast，R7 338/338 全通 |
| 16 | R8 · P2 | 名称、注释与测试装配 | 01–15 | 已验证 | `r8-card16` / 复核 `coordinator`；修正 3 处注释反例与媒体装配 Javadoc，R8 8 模块全通 |
| 17 | R8 · P3 | 模块与源码阅读路线 | 16 | 已验证 | `r8-card17` / 复核 `coordinator`；同步 6 份 `ARCH.md`/`MEDIA_STORAGE.md` 并核实 `17.1–17.5` 源码+单测链路 |
| 18 | R9 | 集成验证与删除项审计 | 17 | 已验证 | `r9-card18` / 复核 `coordinator`；23 模块 1202 用例全通、9 根门禁+错误目录+TLA+ 1155 万态全通、删除项审计清零 |
| 19 | R9 | 真实环境验证与性能对照 | 18 | 已验证 | `r9-card19` / 复核 `coordinator`；真 PG 17.4 集成测试 + TCP/WS 多端与踢群 + 双拓扑等参 T0–T3 + 4 故障演练全通，`ZERO_STRAY_PROCESSES` |
| 20 | R9 | 独立复核和交付 | 19 | 已验证 | `coordinator` 独立反向追踪复核；100/100 项与 G1–G5 全部通过，归档 `card-20-final-audit.md` |

### 1.4 硬门槛与计分

- **G1 身份与事务**。同会话、发送者、客户端消息 ID 对应唯一业务身份。允许传输重复和未用空号。禁止复用已提交序号、提前暴露、双份可见历史、缺失映射或附件部分提交。只由 `ConversationSeqAllocator` 在历史本地事务内分号。
- **G2 受理与消费**。区分发送受理、历史提交、投递发布、设备落盘、用户已读。发布确认先于对应入站 inbox 完成。保留最早原始失败位置、前缀完成条件、后缀重放及旧持有者隔离。技术失败不能降为业务拒绝。
- **G3 授权与恢复**。不放宽用户、租户、群成员版本、删除边界、撤回、Token 与设备隔离。提示失败后授权端仍能通过正常同步发现最后一条消息。超预算分页不能静默跳过可见消息。
- **G4 并发与资源**。无新增同步 RPC、外部 I/O 入锁、EventLoop 或队列回调线程阻塞、无界排队、逐条取代批量、无上限重试。保持原有线程、锁、许可、缓冲、订阅、连接和租约的清理责任。
- **G5 范围与证据**。无未授权 wire、表结构、配置语义、Topic、持久状态和外部写入变更。无测试放水、漏测关键项、跨任务覆盖。不得新增双写、旧新流程并存、通用编排框架或仅转发的抽象层。保持七服务职责、当前支持矩阵及架构门禁。
- 首次独立复核时固化完整 100 项快照，分数为有证据通过项数 / 100。**首次目标至少 95 项且 G1–G5 全通过**。未执行、受阻和证据不充分计 0，禁止缩小分母。该比例衡量本单的检查项覆盖，不代表缺陷概率。按轮次交付只报本轮通过数及待验数，不能换算成全单通过率。
- **最终关闭须 100 项及硬门槛均通过**。合理保留原实现时提供调用方清单、取舍依据、行为断言和复核结论，只有明确允许保留的项目可这样验收。首轮记录独立保存，修复更新最终记录。高风险差异由负责人读实现与测试，不以执行者自评分放行。

### 1.5 派工与方法索引

派工时复制下行，替换全部方括号。执行者只更新自己负责的实现和测试，向负责人回报验收点编号与证据。

> 卡 [编号]，基线 [SHA 与在途差异]，依赖 [已交接卡和冻结契约]，独占 [实现与测试路径]，只读 [调用方与共享文件]，行为约束 [门槛与反例]。完成后返回 [差异、删除项、剩余引用、逐项断言、待验环境、下一处文件和方法]。遇到共享文件冲突交负责人重新分配。

下表反查评估快照中跨度至少 100 行的 28 个生产方法。卡号指定核对责任，允许修改范围仍以各卡正文为准。逐项记录保留或拆分依据，检查状态归属、失败分支和已有测试。不要为满足行数拆函数。若方法已移动或消失，记录承接符号或删除证据。短方法、配置和反向调用方另按 3.1 盘点。

| 卡 | 生产类 | 方法 |
|---|---|---|
| 02 | [JdbcMessageHistoryRepository](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java) | `commitBatchInTransaction` |
| 02 | [MongoMessageHistoryRepository](../../infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/history/MongoMessageHistoryRepository.java) | `persistNewMessagesInTransaction`、`executeCommitInTransaction`、`findMessagesBySeqRange` |
| 04 | [ConversationSyncServiceImpl](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java) | `pullMessagesBySeqRanges` |
| 04 | [ControlEventDeliveryScheduler](../../services/postman/src/main/java/com/cheeseocean/im/postman/task/ControlEventDeliveryScheduler.java) | `deliverClaimedEvents` |
| 05 | [ConversationSyncServiceImpl](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java) | `getConversationReadSnapshots` |
| 05 | [ConversationVisibilityResolver](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationVisibilityResolver.java) | `resolveBatch` |
| 05 | [ReadStateAsyncEventWriter](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ReadStateAsyncEventWriter.java) | `flushBatchInternal` |
| 06 | [MessageSendPipeline](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java) | `prepareSend` |
| 08 | [IngressBatchErrorHandler](../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java) | `recoverDeterministicRecordToDlt`、`handleUnindexedOrMappingFailure` |
| 08 | [QueueListenerBeanPostProcessor](../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/processor/QueueListenerBeanPostProcessor.java) | `registerBatchListener` |
| 09 | [GroupFanoutEventListener](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/GroupFanoutEventListener.java) | `handle` |
| 10 | [NettyGatewayPushTransport](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java) | `ensureChannelAsync` |
| 10 | [JdbcConversationControlEventRepository](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcConversationControlEventRepository.java) | `appendBatch` |
| 10 | [ConversationVersionSyncCoordinator](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationVersionSyncCoordinator.java) | `syncConversations` |
| 10 | [ControlNotificationDispatcherImpl](../../services/postman/src/main/java/com/cheeseocean/im/postman/delivery/ControlNotificationDispatcherImpl.java) | `dispatchBatchWithPreloadedRoutes` |
| 10 | [DeliveryEventListener](../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java) | `handleBatchInternal` |
| 11 | [FCMPushProvider](../../services/postbox/src/main/java/com/cheeseocean/im/postbox/provider/FCMPushProvider.java) | `sendPush` |
| 11 | [MediaServiceImpl](../../services/postdepot/src/main/java/com/cheeseocean/im/postdepot/service/MediaServiceImpl.java) | `completeUpload` |
| 12 | [JdbcConversationVersionLogRepository](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcConversationVersionLogRepository.java) | `appendBatch` |
| 12 | [ConversationSettingsMutationService](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java) | `reconcileViewRepairPage`、`ensureSingleChatConversations` |
| 14 | [ConnectionManager](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/connection/ConnectionManager.java) | `addConnection` |
| 15 | [ProtoEnvelopeMapper](../../common/common-api/src/main/java/com/cheeseocean/im/common/api/protocol/ProtoEnvelopeMapper.java) | `fromProto` |
| 16 | [JPushProvider](../../services/postbox/src/main/java/com/cheeseocean/im/postbox/provider/JPushProvider.java) | `buildPushPayload` |
| 16 | [MediaServiceImpl](../../services/postdepot/src/main/java/com/cheeseocean/im/postdepot/service/MediaServiceImpl.java) | `createUpload` |

## 2. 逐卡实施与验收

### 01 · 建立实际基线和行为样本

改本单执行记录与本轮验证目录。核七服务的实际装配、存储和队列适配器。先按第 3 节扫描，保存涉及文件及代码差异。对每条链路各选一条正常、一条失败、一条重放，记录原入口、输入、返回或异常、持久副作用、指标和测试名。缺少覆盖的场景分配给对应卡，集中运行。

- [x] 01.1 基线 SHA、工作区清单、并行写入者、JDK、Gradle 和拓扑可复现。 【证据=scratch/server-design-review/card-01-baseline.md#01.1】
- [x] 01.2 每个后续卡有文件清单，含同名类、测试夹具、配置、文档与反向依赖。 【证据=scratch/server-design-review/card-01-baseline.md#01.2】
- [x] 01.3 标明哪些行为依赖未合入变更，未跟踪文件已核对且无双写入者。 【证据=scratch/server-design-review/card-01-baseline.md#01.3】
- [x] 01.4 四条链路各有正常、失败、重放输入及期望，基线失败可与本轮新增失败区分。 【证据=scratch/server-design-review/card-01-baseline.md#01.4】
- [x] 01.5 明确本轮不变项、允许的退化、实测环境、停止条件和交接次序。 【证据=scratch/server-design-review/card-01-baseline.md#01.5】

### 02 · 历史端口的必需能力

改 [MessageHistoryRepository](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/history/MessageHistoryRepository.java)、JDBC、Mongo 实现及 5 个手写替身。候选操作按下表逐签名核实。核 PostgreSQL、MySQL、Mongo 自动装配、历史读视图、清理任务及所有 mock。旧接口删除与调用方一起编译。

| 当前方法 | 目标处理 |
|---|---|
| `findCommittedMaxSeq`、`findCommittedMaxSeqBatch`、`findMinSeq`、`setMinSeq` | 按现有强制覆写契约改为必需实现。缺行的零值只能由真正查询确认。禁止扫描消息最大行替代已提交上界 |
| `findMappingByClientMessageId`、`findMappingsByServerMessageIds`、`findExistingSeqs`、`findMaxPersistedSeq` | 删除无条件 null、空、零的成功假象。缺失、已清理、损坏与存储故障分别按现有契约处理 |
| `findRecentMessages`、`findMessagesBySeqRange`、`countUnreadMessages` 的版本过滤重载 | 让能执行完整可见性过滤的重载成为必需能力。简单重载只允许向完整重载单向委托。禁止先 limit 再过滤导致少取，禁止非空版本窗口回退为全量计数。检查双向默认委托造成的递归 |
| `findAttachmentMetadataBatch`、`findMappingsByClientIdentities`、`findSlotsBatch`、`countUnreadMessagesBatch`、`findMaxPersistedSeqBatch` | 逐项区分正确的组合默认值和必须原生批处理的路径。保留现有优化覆写，尤其 JDBC 范围聚合。Mongo 复用默认行为时锁定请求数基线 |
| `commitBatch`、`findSlot`、附件、撤回、mutation 读写与复合游标 | 保持输入顺序与异常类别，禁止附带重写存储算法。检查 HistoryCommitInput/Result/Status 与 MessageRangeSlice 的使用者 |

测试替身位于 `IngressP001AcceptanceTest`、`IngressCanonicalBatchTest`、`P004IngressAndHistoryIdempotencyTest`、`IngressCrossConversationBatchTest`、`IngressP002ConversationCreationTest`。共享逻辑放入测试源集，未支持的方法在被误调用时显式失败。Mockito 默认零值仍需在相关测试中显式设桩并验证调用。契约测试入口为 `AbstractMessageHistoryRepositoryContractTest`、`PostgresMessageHistoryContractTest`、`MysqlMessageHistoryContractTest`、`MongoMessageHistoryRepositoryTest`。

- [x] 02.1 每个 default 有去留及调用方记录。缺任一必需能力的非抽象实现无法编译，两个生产实现和全部测试替身编译。 【证据=scratch/server-design-review/card-02-report.md#1】
- [x] 02.2 空会话、清理后上界、minSeq 写回与持久恢复正确，故障不伪装为空历史。 【证据=scratch/server-design-review/card-02-report.md#5】
- [x] 02.3 null 窗口、空窗口、两段成员版本、撤回和空洞的 recent、区间、未读及可见最大值与逐项预期一致。 【证据=scratch/server-design-review/card-02-report.md#5】
- [x] 02.4 同身份同指纹重试、不同指纹冲突、两发送者同客户端 ID、附件失败回滚、并发首写及反向多会话批次有回归证据。 【证据=scratch/server-design-review/card-02-report.md#5】
- [x] 02.5 三引擎分别列明测试能力与未覆盖点，保留批量调用次数和清理任务的真实依赖。 【证据=scratch/server-design-review/card-02-report.md#4】

### 03 · 规范历史快照与重放

改 `common-core/history/model/MessageSlot`、`JdbcMessageHistoryRepository`、`MongoMessageHistoryRepository`、`MessageBlockDoc`、`MessageHistoryQueryServiceImpl.toMessage`、`IngressEventListener.applyCommitResult/restoreSnapshot`，核 `MessagePreviewResolver`、`MediaContentPreviewUtil`、附件抽取、消息指纹、mutation 与各转换器。先建字段对照表，列出生产者、存储形态、默认值、空值覆盖、复制语义及使用者。

1. 沿 JDBC 行映射、批内快照、Mongo 文档序列化和读取追踪 `receiverId/recvId` 与 `Object content`。核对 BSON 名称、Spring 转换、Jackson、测试构造、真实数据形态。领域目标为单一 `receiverId` 与明确的字节表示；存储专用类型留在适配器。若需改变当前磁盘格式则暂停该子项，提交影响说明。不可搜索替换业务方法中同名局部变量。
2. 共享从快照解释收件人、枚举、内容的规则。查询构造新对象，重放按已提交结果恢复身份、序列、时间与成员版本，显式列出保留入口字段。禁止通用 Bean 拷贝或将空值无条件写回。检查 options、attributes、byte[] 在异步边界的共享引用。
3. 先替换两端调用再删除重复帮助方法与不再生产的别名。对 String、byte[]、BSON Binary、空值与未知表示逐项记录实际支持范围。不要新增兼容写入。

- [x] 03.1 字段表覆盖收件人、内容、类型、时间、状态、来源、成员版本、选项、属性、附件和网关时间。 【证据=scratch/server-design-review/card-03-report.md#1】
- [x] 03.2 JDBC 与 Mongo 的写入、读取、重放、预览路径对同一消息给出相同业务事实，二进制载荷逐字节一致。 【证据=scratch/server-design-review/card-03-report.md#3】
- [x] 03.3 已撤回、已过期、无快照、映射存在但槽位损坏分别符合契约，禁止重新分号。 【证据=scratch/server-design-review/card-03-report.md#3】
- [x] 03.4 入口专有字段未被错误覆盖，改变返回值的可变字段不会污染其他消息或共享快照。 【证据=scratch/server-design-review/card-03-report.md#3】
- [x] 03.5 旧回退逻辑、别名引用和无用转换器清单已复核。保留项注明实际存储证据，领域层没有 BSON 或 JDBC 类型。 【证据=scratch/server-design-review/card-03-report.md#2】

### 04 · 同步预算与续拉游标

改 `postbook/ConversationSyncServiceImpl.pullMessagesBySeqRanges` 与 `postmaster/MessageHistoryQueryServiceImpl.pullMessagesPagesBatch`。核 `SeqRangeRequest`、`SeqRangePage`、`PullMessages`、`MessageRangeSlice`、`MessageHistoryQueryService`。只把两个调用方真正共享的估算及裁剪规则放入二者依赖的既有公共实现模块，RPC DTO 保持不变。

1. 对照前者约 263–388、617–636 行和后者约 116–200 行。固定当前估算为基础值 256、正文长度与属性键值字符串长度之和。它只用于预算。UTF-8 精确计费、实际帧大小及阈值调整属于独立行为变更。群扩散 `GroupFanoutPlanner.estimateEventBytes` 使用不同约束，不并入。
2. 统一每次调用的累计消息数、估算字节、首条放行和截断原因。保持各自入口的保护、一次批量 RPC、单会话查询以及查询端有界扫描。禁止把多个会话拆成 N 次 RPC。
3. 正常扫描保留底层 coveredEndSeq，即使最后一条可见消息更早。预算截断则取最后纳入序号；本会话未纳入任何消息时为 max(0, beginSeq−1)。未完成页从 coveredEndSeq+1 续拉，三个响应 Map 根据同一结果填充。区分空洞已扫描与未处理。

- [x] 04.1 所有估算调用点走同一规则，空正文、多字节属性及临界值前后有表驱动断言。 【证据=scratch/server-design-review/card-04-report.md#MessagePullBudgetTest】
- [x] 04.2 单会话与多会话在等价初始预算下同页结果一致，重复会话请求的原处理规则已锁定。 【证据=scratch/server-design-review/card-04-report.md#ConversationSyncServiceImplTest】
- [x] 04.3 整批第一条超预算仍有进展，第二会话无余量时不越过首条，恰好等于上限不误截断。 【证据=scratch/server-design-review/card-04-report.md#MessagePullBudgetTest】
- [x] 04.4 稀疏页、全空页、末条不可见、扫描上限与字节截断各自的覆盖终点、下一页、完成标志正确。 【证据=scratch/server-design-review/card-04-report.md#P103BatchHistoryQueryTest】
- [x] 04.5 保持现行会话数、每会话条数、总条数、字节上限和截断指标，调用计数无逐会话放大。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#R2】

### 05 · 同步授权、水位与 HTTP 出口

改 `ConversationVisibilityResolver.resolveSingle/resolveBatch`、`ConversationSyncServiceImpl.getConversationReadSnapshots` 和拉取入口中重复的范围判定。核 `ConversationServiceImpl`、权限实现、`ReadStateServiceImpl`、`DeliveryStateServiceImpl`、三个水位 writer、`RedisConversationStateStore`、`ConversationFacade`、`ConversationController`、`ConversationSyncService`。保持 postbook 判授权，postmaster 在历史读视图内钳制，postdesk 组装响应。不要把不同含义的 read、delivery、published 和 committed 取 max 混用。

先对照单条与批量路径的数据来源和缺省值，再共用归一化。区分缓存命中零、真缺失和存储异常。保留热读免扫、冷会话批量回源、群版本区间与删除下界。已有 ACK 专用轻量路径只核授权和上界，不引入完整同步所需的查询。

- [x] 05.1 未授权、已删、踢出、退出重入及普通群升级后单条与批量可见性一致。 【证据=scratch/server-design-review/card-05-report.md#05.1】
- [x] 05.2 热值为零、缓存丢失、持久水位滞后、重启后只有最后一条消息均有断言。 【证据=scratch/server-design-review/card-05-report.md#05.2】
- [x] 05.3 乱序和重复读回执、送达回执不推进越权范围或回退已确认水位。 【证据=scratch/server-design-review/card-05-report.md#05.3】
- [x] 05.4 HTTP 默认及最大 limit、昵称批处理、响应 endSeq 和 completed 保持，Controller 不接触仓储。 【证据=scratch/server-design-review/card-05-report.md#05.4】
- [x] 05.5 `ConversationSyncServiceImplTest`、`P103BatchHistoryQueryTest`、`P103ConversationSyncFacadeTest`、`LastMessageSyncRecoveryTest`、`P104CrashRecoveryAndAuthorityTest` 及新增水位用例有结果。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#R2】

### 06 · 发送入口与对象所有权

改 `common-core/send/MessageSendPipeline`、`postoffice/handler/GatewayMessageSender`、`postmaster/service/MessageSenderImpl`。核 `MessageSender`、`SendMessageReq/Resp`、`Message`、`ChatSendMessageHandler`、S2S 和系统通知调用点、`IngressMessagePublisher`。先列调用前后哪些字段被写、哪些调用者读回原对象，明确异步完成前能否重用。不要盲目深复制所有载荷。

1. 以具名构造路径明确网关无历史连接与 S2S 有历史恢复能力，避免第三个位置参数 null 决定整个恢复语义。S2S 缺必需能力在装配处暴露。保留网关权限代理、现行配置与二者共用的业务流程。
2. 区分立即返回与待发布两种准备结果。消除 `PreparedSend.immediate` 多个占位 null 与任意组合，优先使用现有私有类型的受控构造。禁止为每个阶段新增 Spring Bean。
3. 将输入清理、规范身份与指纹、抢占判定、动态策略、发布与确认按时序命名。记录每个出口对消息、租约、日志与指标的影响。保持短路优先级、错误码和同步/异步返回形式。

- [x] 06.1 两个真实装配点及全部直接 new 调用可定位，网关不引入历史数据源或新增同步 RPC。 【证据=scratch/server-design-review/card-06-report.md#2】
- [x] 06.2 伪造成员版本、指纹和客户端时间不能覆盖服务端权威字段，动态策略不能改变原始业务指纹。 【证据=scratch/server-design-review/card-06-report.md#5】
- [x] 06.3 首次提交、已受理、处理中、冲突的返回和副作用各有断言，立即返回不发布。 【证据=scratch/server-design-review/card-06-report.md#5】
- [x] 06.4 Redis 身份过期后网关仍依赖下游幂等，S2S 命中持久映射能复用原身份并检出冲突。 【证据=scratch/server-design-review/card-06-report.md#5】
- [x] 06.5 输入对象所有权与重用限制写入公共方法契约，测试覆盖返回后读原对象及异步回调期间的可变字段。 【证据=scratch/server-design-review/card-06-report.md#4】

### 07 · 租约、权限及异步完成

改 `prepareSend/publishPreparedAsync/finalizeAfterPublish/markAcceptedAndBuildResp/releaseAfterFailure`。核 `MessageSendInboxStore`、`RedisMessageSendInboxStore`、`MessageSendFingerprint`、`MessageContentFilter`、`OpsEmergencyGuard`、两个 ShortTtl 权限代理、`MessageSendPermissionServiceImpl`、`GroupMessageSendPermissionServiceImpl`、`QueueAdapter` 的 Kafka 与 Chronicle 实现。不要把发送防重与消费 inbox 混用。

| 输入 | 必查行为 |
|---|---|
| claim 状态变化、旧 owner 晚到 | serverMsgId、创建时间、指纹和有效离线决策保持稳定。只能操作自己仍持有的租约 |
| 内容拒绝、权限不通过、依赖不可用 | 对照原分支的错误码与释放责任。不得把权限查询异常当成允许或永久业务拒绝 |
| 发布同步抛错、返回已完成或延迟完成的 Future | 分别记录 ACK、错误传播、回调线程与释放；区分明确失败和未知结果 |
| Broker 已受理后记录 accepted 失败、执行器拒绝、网关断开 | 不伪造历史成功，不无条件重发，不把阻塞 I/O 回退到 Netty 或 Kafka 线程。沿用原身份恢复 |

- [x] 07.1 两条入口对等价输入给出相同业务决策，权限聚合调用数和短 TTL 开关不变。 【证据=scratch/server-design-review/card-07-report.md#2】
- [x] 07.2 免打扰在重试间变化、旧租约失效后晚回调、并发同身份均有测试，首次固定策略未被覆盖。 【证据=scratch/server-design-review/card-07-report.md#2】
- [x] 07.3 ACK 前不得标 accepted。丢 ACK、明确失败与确认后写失败的结果可区分，指标每次调用只结算一次。 【证据=scratch/server-design-review/card-07-report.md#2】
- [x] 07.4 已完成及延迟 Future、准备池及完成池拒绝、连接关闭均不泄漏 inflight，线程归属有可重复断言。 【证据=scratch/server-design-review/card-07-report.md#2】
- [x] 07.5 覆盖 `MessageSendPipelineErrorCodeTest`、`IngressMessagePublisherTest`、`MessageSenderImplTest`、`ChatMessageHandlerAsyncTest`、附件和权限缓存用例。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#R3】

### 08 · 入站批次与冲突恢复

改 `postmaster/listener/IngressEventListener` 与包内 `IngressInboxCoordinator`。核 `BatchMessageProcessingException`、`IngressBatchErrorHandler`、`IngressMessageInboxStore`、`RedisIngressMessageInboxStore`、Kafka 与 Chronicle 的消费确认。先把 `handle → handleClaimed → executeSequentialRuns/handleRuns → processRunBatches` 画成分支表，标记两个回入点、所有 pendingKeys 所有者及异常出口。

1. 保留 `originalIndex`、规范业务身份、消费 key、执行分组键四个不同维度。过滤 null、重复和已完成项不能重新编号。跨会话模式与顺序模式共享判定规则，保留批内提交合并。
2. `prepareUniqueBatch` 与权限复核先识别候选失败位置，按原始下标比较。对已持久映射的旧群消息保持 replayOnly 限制。租约争用按既有等待预算处理，不能释放其他 owner 的 key。
3. `commitPersistentMessages` 只表达提交或冲突事实。将冲突时再进入 `processRunBatches` 的控制权上移至同一批次调度处。若需缩小前缀，以严格减少的原始范围为进度条件。保留前缀内更早确定性失败和技术异常的优先级；不要把重放变成逐条事务。
4. 对比 `filterBatchesBeforeIndex/trimEntriesBeforeCutoffAndReleaseSuffix/releaseSuffixKeys` 的释放时点。租约释放、失败报告和消费确认分别建断言。异常兜底只处理仍 pending 且自己持有的键，不吞原始异常。已有拒绝通知走 1.2 的条件路径。
5. 不改变监听 topic、group、batchSize、batchIntervalMs、groupByKey 和开关默认值。以真实监听入口覆盖批次包装，包内测试保留细分失败定位。

- [x] 08.1 A 正常 B 冲突 C 待处理，完成 A 后报告 B 的原始位置，C 可重放。两种批次开关、首中尾冲突及 500 条满批均覆盖。 【证据=scratch/server-design-review/card-08-report.md#08.1】
- [x] 08.2 null、A/A/B、同对象与副本、交错会话、多个候选失败按最早原始位置判断，不能按分组顺序判断。 【证据=scratch/server-design-review/card-08-report.md#08.2】
- [x] 08.3 A 发布失败或完成响应丢失时不越过 A 报告 B，重试复用原 seq，已完成 A 不再产生重复可见副作用。 【证据=scratch/server-design-review/card-08-report.md#08.3】
- [x] 08.4 活跃外部租约、前缀内再冲突、批内部分成功和技术异常均有终止与释放断言。无提交函数反向驱动投递。 【证据=scratch/server-design-review/card-08-report.md#08.4】
- [x] 08.5 `IngressP001AcceptanceTest` 全场景、`IngressCanonicalBatchTest`、`IngressCrossConversationBatchTest`、`IngressInboxCoordinatorTest`、Kafka 索引隔离与 Chronicle 失败恢复有结果。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#R4】

### 09 · 历史之后的视图与群扩散

接管 08 的 Listener，改 `buildActiveBatches/ensureConversationsIfNeeded/advanceHotState/publishAndComplete` 相关组织。复用 `ConversationViewReadyCoordinator`、`IngressHotStateUpdater`、`IngressPostCommitFanoutCoordinator`。核 `DefaultMessagePolicyEngine`、`GroupMembershipFacade`、`GroupFanoutPlanner`、`GroupFanoutEventListener`、`SuperGroupSeqNudgeService`、`MessageProducer`、`UserMaxSeqPersistenceWriter` 与入站拒绝通知。

成功路径应可顺读为“提交持久候选 → 应用权威快照并剔除受抑项 → 维护必要视图 → 推进热状态 → 发布对应工作并等确认 → 完成对应 inbox”。瞬时消息单独列出跳过步骤。对视图创建、热状态、普通投递、群任务、inbox 完成逐点注入失败。不要移动事务范围或把发布 ACK 提前当作送达。

- [x] 09.1 持久消息历史提交前无热上界与投递暴露，瞬时消息不意外写历史，通知与普通消息同 key 时身份和目标正确。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#IngressEventListener#runPostCommitPipeline】
- [x] 09.2 提交后任一环节失败能以原快照和成员版本重放，发布部分成功不会提前完成未确认项。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#IngressDurabilityAndUnreadTest】
- [x] 09.3 普通群按原成员版本与当前授权交集分页，离群、重入、禁言和版本缺失分别有断言，已提交重放不被重新解释为首次写入。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#P007GroupPermissionConvergenceTest】
- [x] 09.4 超级群保留读扩散与节流，在线提示失败后能发现尾消息。视图删除与并发创建不使旧令牌覆盖新状态。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#P101SuperGroupDiscoveryAndFanoutTest】
- [x] 09.5 跑通 `IngressDurabilityAndUnreadTest`、`IngressPostCommitFanoutCoordinatorTest`、`P007GroupPermissionConvergenceTest`、`P101SuperGroupDiscoveryAndFanoutTest`、组批及已落地拒绝通知用例。 【证据=scratch/server-design-review/r2-r3-r4-integration.log#R4】

### 10 · 在线投递决策与有界重试

改 `postman/listener/DeliveryEventListener.handleBatchInternal/requeuePartialFailures`。核 `resolveTargets/groupRoutesByNode/enqueueOrDispatch/flushBatchedNodeRequests/dispatchToNodeAsync`、`NettyGatewayPushTransport`、`OnlineDispatcher`、`OfflinePushEventProducer`、`ControlEventDeliveryScheduler`。不要并入控制事件补偿的独立状态机。

1. 将路由收集、节点合帧、收件人结果汇总、发送者多端同步、失败分类、实际副作用按顺序显式分开。保留按用户批查和按 gatewayNode 直推。区分路由缺失、节点不可达、部分设备成功与发送者同步失败。
2. 将原因、已重试次数、首次失败时间、当前时间与现行策略用于同一判定。保持 retry 元数据、分区键、退避上限、指标标签和批量发布顺序。重投只含失败目标。核实重试复制是否污染成功目标共享的原消息。
3. 保留定向重投能力不足或发布失败后的差异。仅满足背压条件时一次原地等待重试，仍失败交回容器。耗尽时按原策略判断离线资格，不能把所有错误强制改为离线。不得引入额外调度器。

- [x] 10.1 同节点多设备、多节点部分成功、离线与发送者多端同步的目标、去重键及合帧调用数正确。 【证据=scratch/server-design-review/card-10-report.md#10.1】
- [x] 10.2 断链、超时、背压及不可重试失败各有确定处置，次数与累计时间恰好到限及超限均覆盖。 【证据=scratch/server-design-review/card-10-report.md#10.2】
- [x] 10.3 定向发布失败时区分一次背压重试和整批重放，首个时间、计数与分区键保留，等待使用可控时钟验证。 【证据=scratch/server-design-review/card-10-report.md#10.3】
- [x] 10.4 离线事件只经 `OfflinePushEventProducer` 发送，部分成功不得误判为全部离线。每种结果对应既有指标。 【证据=scratch/server-design-review/card-10-report.md#10.4】
- [x] 10.5 `DeliveryEventListenerTest`、`DeliveryEventListenerDirectPushTest`、`DeliveryEventListenerContextTest`、`P102DeliveryRetryGovernanceTest`、传输连接池和控制事件测试通过。 【证据=scratch/server-design-review/card-11-report.md#R5】

### 11 · 设备写入与厂商推送责任

以验证为主。核 `postoffice/GatewayPushServer`、`OnlineDispatcherImpl`、`DeliveryWriteFinalizer`、`RedisDeliveryDedupStore`、`ChatDeliveryMessageHandler`、`ChatReadMessageHandler`、`postbox/OfflinePushEventListener`、`PushDecisionService`、`OfflinePushServiceImpl`、`RedisPushStateStore`、`PushProvider`。仅在 10 改变实际交接或存在重复判定时改对应内部方法。禁止将 Netty write、设备落盘、已读与厂商受理合成同一状态。

- [x] 11.1 网关 claim 后 write 成功、失败、超时、旧 owner 晚到、finalizer 拒绝各有提交或恢复责任，无写前确认。 【证据=scratch/server-design-review/card-11-report.md#11.1】
- [x] 11.2 设备 ACK、用户已读与发送者同步互不冒充，离线策略尊重消息选项、设备登录和发送者关系。 【证据=scratch/server-design-review/card-11-report.md#11.2】
- [x] 11.3 厂商限流、单厂商慢、任务取消、结果未知与失效 Token 的记录和清理语义保留。 【证据=scratch/server-design-review/card-11-report.md#11.3】
- [x] 11.4 厂商并发许可、队列、线程池与停机释放路径有测试，失败恢复不产生无界任务。 【证据=scratch/server-design-review/card-11-report.md#11.4】
- [x] 11.5 `GatewayPushServerTest`、`DeliveryWriteFinalizerTest`、`RedisDeliveryDedupStoreTest`、`OfflinePushRecoveryTest`、`PushProviderReliabilityTest`、`P102OfflinePushSuppressionTest` 已复核。 【证据=scratch/server-design-review/card-11-report.md#11.5】

### 12 · 会话创建、设置、删除与修复

改 `postbook/service/conversation/ConversationSettingsMutationService`。核 `ConversationServiceImpl`、`ConversationViewCache`、`ConversationVisibilityResolver`、群成员命令、`UserConversationRepository`、`ConversationVersionLogRepository`、`ConversationDeliveryPreferenceRepository`、`UserConversationSyncPointRepository`、`PersistenceTransactionExecutor` 与三引擎实现。

1. 先画出 `createGroupConversationsInCurrentTransaction` 的外部事务与 `ensureSingleChatConversations/ensureGroupChatConversations` 的调用者。识别事务内写、提交后失效和回滚补偿。禁止拆出新事务或依赖 Spring 自调用产生事务。
2. 使 `setConversations/deleteConversation` 只组织各自的业务步骤。将 `reconcileMissingViewsForUser/reconcileViewRepairPage/resolveColdDeletedFromHistory` 的候选选择、分页推进和冷历史查询聚在一起。仅当独立变化和用例支持时抽取包内协作者，不给每一步新增接口。
3. 记录 `triggerSeq`、删除边界、DEL 标记、就绪令牌、版本日志、同步点和缓存的先后关系。修复不得恢复仅有旧历史的已删会话。保留分页预算、批读和幂等。

- [x] 12.1 单聊双方、通知接收方、普通群及超级群视图按原规则创建，重复触发无重复状态或版本日志。 【证据=scratch/server-design-review/card-12-report.md#12.1】
- [x] 12.2 删除成功、事务回滚、提交后失效失败与并发旧触发均有断言，不误删新状态。 【证据=scratch/server-design-review/card-12-report.md#12.2】
- [x] 12.3 删除后旧消息不复活，新消息可按原授权重新发现，冷历史为空或暂不可用有区分。 【证据=scratch/server-design-review/card-12-report.md#12.3】
- [x] 12.4 多页修复、跨页重放、停机续扫保持进度，批量 SQL/RPC 数量不退化。 【证据=scratch/server-design-review/card-12-report.md#12.4】
- [x] 12.5 `ConversationCreationIdempotencyTest`、`ConversationSyncAndTransactionTest`、`P005DeleteAndLateHistoryTest`、`P002GroupAndDeleteIndependentAuditTest` 等在原事务路径通过。 【证据=scratch/server-design-review/card-12-report.md#12.5】

### 13 · 提交后缓存失效能力

接管 12 的变更。查 `ViewReadyInvalidationRegion`、`CacheRegion`、`PostCommitCacheInvalidator` 的 Batch、待重试项、分组键、`ConversationViewCache` 与所有失效调用。当前局部适配器只用 name、evict、evictAll，却实现六个不支持的读写方法。优先复用已有窄能力。若需调整共享类型，确保普通 CacheRegion 能直接参与同一失效路径。若只有一个特殊调用且修改面明显更大，可保留私有适配器，写明复核触发条件。

- [x] 13.1 有真实调用清单与两种方案的影响比较，保留时证明外部无法通过该路径触发不支持操作。 【证据=scratch/server-design-review/card-13-report.md#13.1】
- [x] 13.2 单键、批量、空键和重复键失效语义保持，区域名与重试去重身份不变。 【证据=scratch/server-design-review/card-13-report.md#13.2】
- [x] 13.3 提交前不失效，回滚不误发，提交后失败仍交现有有界重试处理。 【证据=scratch/server-design-review/card-13-report.md#13.3】
- [x] 13.4 失效失败不吞事务原异常，不新增第二套缓存、队列、线程或任务。 【证据=scratch/server-design-review/card-13-report.md#13.4】
- [x] 13.5 `PostCommitCacheInvalidatorTest` 和会话删除并发场景覆盖两类区域，测试装配不依赖真实 Redis。 【证据=scratch/server-design-review/card-13-report.md#13.5】

### 14 · 网关连接注册和退出

改 `ConnectionManager.addConnection/removeConnectionLocal/cleanupRemoteState/removeConnectionByChannelAsync`，沿用 `LocalConnectionRegistry`、`UserConnection`、`MultiLoginStrategy`、`LoginLeaseStore`、`RedisLoginLeaseStore`、`RedisOnlineRouteService`。核 `ConnectionSessionGuard`、`LoginLeaseHeartbeatBuffer`、`RouteHeartbeatBuffer`、`KickoffCommandServiceImpl`、`PostOfficeDrainParticipant`。

| 阶段 | 保留的决定 | 必测交错 |
|---|---|---|
| pending 与预检 | 连接锁后用户锁，逆序释放；只操作本地索引 | 同连接重认证、重复关闭、达到节点或用户上限 |
| 全局 claim | 锁外操作 Redis，保留是否启用全局租约的两条路径 | claim 超时、同设备跨节点同时登录、claim 期间断开 |
| 本地提交 | 锁内二次确认 Channel、身份与 generation，绑定全部索引 | 新连接已经替换、旧回调迟到、本地提交失败 |
| 路由与踢线 | 锁外注册、退租、跨节点命令与关闭；只回收本次连接所有的资源 | 注册时断开、远端不可达、新租约已续期、旧 generation 踢线 |
| 退出 | 本地摘除与远端清理独立，保留停机排空 | 心跳批刷与 channelInactive 竞态、清理任务拒绝 |

用显式的局部阶段结果列出哪些资源已取得及谁负责补偿。不得把 Redis、RPC、close 等操作移入锁内，不新增全局锁。保留统一的连接索引和现有锁分片。用闩锁、可控 Future 与伪时钟重现交错，不靠固定 sleep 猜调度。

- [x] 14.1 各登录策略与开关下 pending、用户、设备、会话、Channel 索引及计数在成功和失败后均一致。 【证据=scratch/server-design-review/card-14-report.md#14.1】
- [x] 14.2 预检和提交锁序不变，阻塞远端调用时其他连接可继续，旧连接不能清理新路由或租约。 【证据=scratch/server-design-review/card-14-report.md#14.2】
- [x] 14.3 claim 成功后本地失败、路由注册失败及注册期间断开均无孤儿索引，补偿只作用本 generation。 【证据=scratch/server-design-review/card-14-report.md#14.3】
- [x] 14.4 续租失败、异步踢线、断线重连和优雅停机无错误踢线、重复扣减或无界任务。 【证据=scratch/server-design-review/card-14-report.md#14.4】
- [x] 14.5 `ConnectionManagerConcurrencyTest`、`ConnectionBindServiceTest`、`MultiLoginStrategyTest`、心跳缓冲和排空测试有确定性结果。 【证据=scratch/server-design-review/card-14-report.md#14.5】

### 15 · 命令注册、线程与网关出口

改 `MessageHandlerFactory`、`MessageHandler`、`AsyncMessageHandler`、`AbstractGatewayChannelHandler`、`TcpServerHandler`、`WsServerHandler` 及相关测试。核 `AuthMessageHandler`、`HeartbeatMessageHandler`、`ChatSendMessageHandler`、`ChatReadMessageHandler`、`ChatDeliveryMessageHandler`、`ChatRevokeMessageHandler`、`ChatTypingMessageHandler` 与 `BusinessMessageExecutor`。

1. 列出现行 `CommandType → handler → 执行池 → 回调线程 → 出口`。区分协议层短路、认证、心跳快路径和业务命令。确认不存在有意覆盖的 Spring 条件装配后，类及字段统一用注册表语义，目标 `MessageHandlerRegistry`。替换构造点、注入名、测试、引用文档。不要保留旧别名。日志事件名若被监控依赖保持兼容口径。
2. 重复非空命令改为初始化失败，指出命令与两个实现类，避免无声覆盖。这是本单明确的配置错误行为变化。若存在合法多绑定，停该子项并交负责人确认规则。null 命令与未知 wire 命令分别保留现有处理。
3. 追踪 `handleAsync(...).join()` 的所有调用，区分 Future 已完成和未完成。禁止让等待进入 EventLoop。不得为了统一形式让所有同步心跳都分配 Future。核对错误统一由 `GatewayErrorMapper` 输出。

- [x] 15.1 命令注册表与协议实际分派一致。旧名称、反射、装配、文档和测试引用已复核。 【证据=scratch/server-design-review/card-15-report.md#15.1】
- [x] 15.2 同命令两个实现正反注册顺序均有明确失败断言，正常命令、null 和未知命令各自行为有测试。 【证据=scratch/server-design-review/card-15-report.md#15.2】
- [x] 15.3 慢发送不阻塞普通心跳或认证，已完成、迟到、异常回调仅结算一次，保留 requestId。 【证据=scratch/server-design-review/card-15-report.md#15.3】
- [x] 15.4 TCP 与 WS 的错误码、连接关闭条件、Protobuf envelope 及设备作用域不变。 【证据=scratch/server-design-review/card-15-report.md#15.4】
- [x] 15.5 原 `MessageHandlerFactoryTest` 的断言保留，`BusinessExecutorIsolationTest`、`HeartbeatFastPathTest`、TCP/WS 与跨语言 fixture 均通过。 【证据=scratch/server-design-review/card-15-report.md#15.5】

### 16 · 命名、注释、封装和测试装配

按已触及模块做最后一次收口。命名修改必须先回答原名误导了哪种行为。框架回调和公共 RPC 名称保持，优先调整私有实现。以下逐项记“替换 / 合并 / 保留及理由”。

| 符号或区域 | 决策标准 |
|---|---|
| `IngressEventListener.EventCtx/IngressEntry/ExecutionKey/RunBatch`、`handleRuns/processRunBatches/safeMap` | 指明是原始输入、已认领项、持久候选或可投递项。两种状态不能强行同名。若已有类型承载完全相同事实，先删重复表达 |
| `DeliveryEventListener.handleBatchInternal`、`ConversationSettingsMutationService` | 名称体现所处阶段和副作用。拆分后再命名，不以 Internal、Manager、Helper 或新增 ServiceImpl 掩盖职责 |
| `MessageSendPipeline` 中“已落盘确认过”、`DeliveryEventListener` 就地重试注释 | 前者是 send-inbox 已受理，不等于历史已提交；后者只有类型化背压且允许一次重试时原地等待。对照真实分支写清恢复者 |
| `MediaAccessAuthorizer`、`MediaServerConfiguration`、`ImConversationMediaAccessAuthorizer`、`MediaServiceImpl` | 删除 Phase 3/4 计划语气，按默认装配和例外分支说明头像、上传者、附件记录、撤回和实时授权。核 `MediaTaskWorkerAndReconciliationTest`、Local/S3 provider，不改鉴权或存储策略 |
| `ConversationSeqAllocator`、Listener、Fanout、Push 等构造器 | 删纯复述和历史叙述，保留锁、所有权、降级与顺序约束。去除仅测试使用的生产便捷构造器前核实所有模块、自动装配、反射和手工构造点。共用测试工厂放测试源集，保留 Dubbo 字段代理例外 |
| `IngressP001AcceptanceTest` 等编号测试、`MessagePostManServiceImplTest` 等旧业务名 | 用业务场景检索，保留原场景映射与历史证据。检查 Gradle 过滤器、CI 与文档后再决定是否改名。不能丢参数组合和原断言 |

- [x] 16.1 逐项记录旧符号、现职责、替代符号及残留原因，未出现全仓机械改名或只转发的新层。 【证据=scratch/server-design-review/card-16-report.md#16.1】
- [x] 16.2 公共入口说明阻塞性、成功时点、可变输入、异常与恢复责任。无未实现的未来阶段承诺。 【证据=scratch/server-design-review/card-16-report.md#16.2】
- [x] 16.3 入站、投递、媒体三个注释反例已用实现和断言核对，保留中文领域约束，技术日志、错误处理通过现有门禁。 【证据=scratch/server-design-review/card-16-report.md#16.3】
- [x] 16.4 所改类生产构造器有真实装配方，测试经同一业务路径执行，测试工厂未进入 main。 【证据=scratch/server-design-review/card-16-report.md#16.4】
- [x] 16.5 包可见性、字段可变性、返回集合、资源关闭和异常因果链完成复核，无为测试而公开的内部状态。 【证据=scratch/server-design-review/card-16-report.md#16.5】

### 17 · 源码阅读与文档

优先维护已有 `ARCH.md`、`docs/DESIGN.md`、`server/docs/architecture/ASSESSMENT.md`、`STORAGE.md`、`MEDIA_STORAGE.md`。只改变化的事实。新文档登记根 `docs/INDEX.md`。不在客户端协议文档记录私有重命名。独立读者从入口验证下列问题，每个问题给入口、最终判断者、故障恢复者与一个可执行用例。路径失效则回到对应卡修订。

- [x] 17.1 一条 TCP/WS 发送何时返回 ACK，S2S 入口与网关的历史恢复能力为何不同？ 【证据=scratch/server-design-review/card-17-report.md#17.1】
- [x] 17.2 A 成功、B 冲突、C 待处理，谁在何处完成 A、报告 B、保留 C，租约和消费位点有何差异？ 【证据=scratch/server-design-review/card-17-report.md#17.2】
- [x] 17.3 同一目标的多个设备部分成功，谁决定重投、离线、设备送达与已读？ 【证据=scratch/server-design-review/card-17-report.md#17.3】
- [x] 17.4 退出后重入群，哪些历史可见，稀疏区间如何续拉，最后一条提示丢失如何恢复？ 【证据=scratch/server-design-review/card-17-report.md#17.4】
- [x] 17.5 旧连接晚到的清理如何隔离；陌生开发者能从现行文档链接定位实现与测试，无需阅读旧计划或依赖行号。 【证据=scratch/server-design-review/card-17-report.md#17.5】

### 18 · 集成与删除项审计

按第 3 节汇总各轮证据。公共契约、装配或事务变化须覆盖依赖方。本单整体影响跨 23 个模块，在最终候选上集中跑完整离线门禁。若已有同一候选的完整有效结果直接复用。失败按根因回对应卡，修复后只重跑受影响集合，范围无法界定时重跑全套。

- [x] 18.1 旧方法、字段、构造器、配置名、注入点、反射、日志与文档逐项给出删除或保留证据，无并存流程。 【证据=scratch/server-design-review/card-18-report.md#4】
- [x] 18.2 Java 25 编译、测试编译、九个根门禁及错误目录校验通过，无临时排除或测试放宽。 【证据=scratch/server-design-review/card-18-report.md#2】
- [x] 18.3 23 模块各自记录测试通过、跳过、失败、无测试或受阻原因，关键场景在最终候选上实际执行。 【证据=scratch/server-design-review/card-18-report.md#1】
- [x] 18.4 变更范围、测试资源生命周期、并发故障用例、日志脱敏与生成物差异由负责人直接复核。 【证据=scratch/server-design-review/card-18-report.md#3】
- [x] 18.5 当前版本协议、配置键、Topic、Redis 键、表结构、运行拓扑和依赖图无未批准变化。 【证据=scratch/server-design-review/card-18-report.md#4】

### 19 · 真实环境与性能复核

只在隔离且获授权的环境运行第 3.4 节。先验证功能守恒再比较性能。对照组与候选使用相同的测试工具、数据分布、拓扑、资源和配置。结果不足则保留“受阻”，不可写成验证完成。

- [x] 19.1 实际 PostgreSQL 连接、历史审计来源、队列后端、服务版本和活动配置已核实。真实重放、事务回滚与进程恢复有证据。 【证据=scratch/server-design-review/card-19-report.md#19.1】
- [x] 19.2 TCP 与 WS 各有两用户多端收发、撤回、掉线补拉和重连验证，群成员变更后无越权可见。 【证据=scratch/server-design-review/card-19-report.md#19.2】
- [x] 19.3 PostgreSQL 两种拓扑分别完成等参数 T0–T3 对比，含接收端去重、排空、DB 核账、尾延迟和资源变化。 【证据=scratch/server-design-review/card-19-report.md#19.3】
- [x] 19.4 入站提交后故障、投递部分失败、网关替换与热状态丢失均验证恢复主体和最终可见性，原始证据可复查。 【证据=scratch/server-design-review/card-19-report.md#19.4】
- [x] 19.5 未测的真实存储引擎、真实厂商或多机规模明确列出。未扩大验证结论，隔离资源按归属清理。 【证据=scratch/server-design-review/card-19-report.md#19.5】

### 20 · 负责人独立复核

负责人从最终差异反向追踪每个公开契约的生产者、消费者、适配器和测试替身；优先复核先前失败项及其直接影响。每条发现写明文件、符号、最小输入、实际结果、应有结果与最小修正。已接受代价只有新反例、需求变化或实测越界才重开。

- [x] 20.1 实际基线到候选差异与任务归属一致，工作区他人改动和未跟踪文件已分离，未越权提交。 【证据=scratch/server-design-review/card-20-final-audit.md#20.1】
- [x] 20.2 G1–G5 逐项指向独立证据，源码判断、模型验证、离线测试、真实环境和性能数据分别陈述。 【证据=scratch/server-design-review/card-20-final-audit.md#20.2】
- [x] 20.3 每轮保留旧新符号表和可回退单元。复核人能依据交接记录重现至少一个成功和一个失败场景。 【证据=scratch/server-design-review/card-20-final-audit.md#20.3】
- [x] 20.4 所有阻断与重大问题有最小复现、修复和复验记录。优化项有对照，未决假设明确验证方法。 【证据=scratch/server-design-review/card-20-final-audit.md#20.4】
- [x] 20.5 本次评分底稿、未验边界、接受的代价与重评条件已归档，本次候选与证据版本可一一关联。 【证据=scratch/server-design-review/card-20-final-audit.md#20.5】

## 3. 影响清单与验证命令

### 3.1 执行前和交付前各做一次

以下命令在仓库根、Bash、Python 3、JDK 25 下执行。每次新建一个证据目录，在交接表记录绝对路径，长期交接时保存到既有可访问的测试制品位置。不要写入凭据或原始业务载荷。改名前用旧符号，改名后在检索集合补入新符号。输出是候选文件清单，需补查运行时装配、数据库列、脚本与间接调用，不能用零匹配单独证明安全。

```bash
export REVIEW_DIR="$(mktemp -d "${TMPDIR:-/tmp}/cheese-design.XXXXXXXX")"
git rev-parse HEAD | tee "$REVIEW_DIR/base.sha"
git status --short --untracked-files=all > "$REVIEW_DIR/status.txt"
git diff HEAD --stat -- server > "$REVIEW_DIR/server-stat.txt"
git diff --cached --name-status > "$REVIEW_DIR/staged.txt"
git diff 158312ae HEAD --name-status -- server > "$REVIEW_DIR/drift.txt"
git ls-files --others --exclude-standard -- server > "$REVIEW_DIR/untracked.txt"
java -version
```

用下段命令生成按卡归属的源码、测试、资源、脚本与文档索引。包含 Git 尚未追踪且未被忽略的文件。逐行补上处理决策“修改 / 回归 / 只读 / 无关及理由”。项目外部生成代码以生成源和消费方核对。通过查找被改符号的声明及所有引用向外追一层，直至共享接口、实现、装配、测试与调用者都有人接手。

```bash
python3 - <<'PY'
import os, re, subprocess
from pathlib import Path
groups = {
 "02": "MessageHistoryRepository|findCommittedMaxSeq|findMinSeq|setMinSeq|findExistingSeqs|findMappingsByServerMessageIds|countUnreadMessages|findMaxPersistedSeq|HistoryCommit|ConversationSeqAllocator|HistoryIntegrityException|MessageIdMapping|History.*AutoConfiguration|CHEESEIM_HISTORY_STORAGE_TYPE|im_conversation_sequence|im_message_id_mapping",
 "03": "MessageSlot|MessageBlockDoc|restoreSnapshot|MessagePreviewResolver|MediaContentPreviewUtil|[gGsS]etRecvId|recvId|MessageMutationService|AttachmentMetadata",
 "04-05": "ConversationSyncService|pullMessages|SeqRange(Request|Page)|PullMessages|estimateMessageBytes|ConversationVisibilityResolver|MemberVersionRange|MessageHistoryQueryService|ConversationFacade|AckWatermark|ReadStateService|DeliveryStateService|ConversationPermissionService|LastMessageSync|SeqPersistenceWriter|ReadStateAsyncEventWriter|ConversationVersionSyncCoordinator",
 "06-07": "MessageSendPipeline|MessageSender|SendMessage(Req|Resp)|MessageSend(Inbox|Fingerprint|Permission)|GroupMessageSendPermission|IngressMessagePublisher|MessageContentFilter|ChatSendMessageHandler|OpsEmergencyGuard|AttachmentToken",
 "08-09": "Ingress(EventListener|Batch|Inbox|MessageInbox|PostCommit|HotState|SendRejection)|GroupFanout|SuperGroupSeqNudge|MessagePolicyEngine|GroupMembershipFacade|ConversationViewReady|BatchMessageProcessingException|QueueAdapter|MessageSendRejected|MESSAGE_SEND_REJECTED|MessageProducer|QueueListenerBeanPostProcessor|cross-conversation-batch-enabled|postmaster-ingress",
 "10-11": "DeliveryEventListener|ControlEventDeliveryScheduler|DeliveryWriteFinalizer|DeliveryDedup|GatewayPush|OnlineDispatcher|OfflinePush|PushProvider|PushStateStore|PushDecision|Chat(Read|Delivery)MessageHandler|RouteSnapshot|DeliveryRetry|ControlNotificationDispatcher|ConversationControlEventRepository",
 "12-13": "ConversationSettingsMutation|ConversationViewCache|ConversationServiceImpl|UserConversationRepository|ConversationVersionLog|ConversationSyncPoint|ConversationDeliveryPreference|PostCommitCacheInvalidator|CacheRegion|PersistenceTransactionExecutor|ViewReady|reconcileMissingViews",
 "14-15": "ConnectionManager|LocalConnectionRegistry|UserConnection|MultiLoginStrategy|LoginLease|RouteHeartbeat|OnlineRouteService|KickoffCommand|SessionGuard|DrainParticipant|MessageHandler|AbstractGatewayChannelHandler|TcpServerHandler|WsServerHandler|BusinessMessageExecutor|GatewayErrorMapper|CommandType|ProtoEnvelopeMapper",
 "16-17": "MediaAccessAuthorizer|MediaServerConfiguration|MediaServiceImpl|ObjectStorageProvider|Phase [0-9]|测试构造器|供测试|兼容旧|后续将|P0[0-9]+Acceptance",
 "18-19": r"^server/(?:settings[.]gradle|build[.]gradle|.*/build[.]gradle|perf/tcp-1w/|infra/config/src/main/resources/)|^formal/(?:run[.]sh|ingress/)|^scripts/verify-error-gates[.]mjs|^[.]github/workflows/",
}
patterns = {k: re.compile(v) for k,v in groups.items()}
paths = subprocess.check_output(["git","ls-files","-co","--exclude-standard","-z","--",
    "server","docs","distro","formal",".github","scripts","website/docs","website/i18n"]).decode().split(chr(0))
out = Path(os.environ["REVIEW_DIR"]) / "impact.tsv"
with out.open("w") as f:
    print("cards","path","decision","owner","evidence",sep="\t",file=f)
    for name in sorted(set(paths)):
        p = Path(name)
        if p.suffix not in {".java",".gradle",".properties",".sql",".yml",".yaml",".xml",".proto",
                            ".md",".mdx",".json",".sh",".go",".mjs",".tla",".imports",".cfg",".env"} or not p.is_file():
            continue
        if p.name == "SERVER_DESIGN_PLAN.md": continue
        text = name + "\n" + p.read_text(errors="replace")
        hits = [k for k,rx in patterns.items() if rx.search(text)]
        if hits: print(",".join(hits),name,"","","",sep="\t",file=f)
print(out)
PY
```

附加检查。仓库级 `rg` 还须检查 SDK、Apps、资源和 CI 中对已变更名称的引用。反射、注解代理、自动配置和序列化不会全部出现在 Java 的调用层次中。

```bash
rg -n 'implements MessageHistoryRepository|new MessageHistoryRepository\s*\(|mock\(MessageHistoryRepository' server
rg -n 'new (IngressEventListener|MessageSendPipeline|MessageHandlerFactory|ConversationSettingsMutationService)\(' server
rg -n 'getRecvId|setRecvId|recvId|receiver_id|recv_id|MessageSlot' server distro
rg -n 'MessageHandlerFactory|handleBatchInternal|processRunBatches|estimateMessageBytes|ViewReadyInvalidationRegion' .
rg -n 'cross-conversation-batch-enabled|max-total-pulled|postmaster-ingress|MESSAGE_SEND_REJECTED' .
git diff --check HEAD -- server docs/INDEX.md
```

编译前核对 `git diff HEAD -- <本卡路径>` 和未跟踪文件原文。候选已有提交时再对实际基线 SHA 跑 `git diff --name-status <基线>..HEAD`。核实新增文件已随交付，不把整个并行工作区当作本单改动。

### 3.2 各轮集成验证矩阵

命令在 `server/` 下使用 `./gradlew` 加表中任务。测试入口为最小集合，涉及额外消费者时追加其模块。小步骤不重复跑测。R8 仅改文档时检查链接与符号即可，代码改名需带上被改模块和依赖方。以下单测默认无外部服务，使用 H2、嵌入式队列或 mock。清除开发 shell 中的真实集成开关后再启动离线测试。

| 轮次 | Gradle 任务 | 必核的额外边界 |
|---|---|---|
| R0 | 仅盘点；有既有失败时按受影响集在隔离基线复现 | 记录未执行项，不能将旧构建报告算成本轮结果 |
| R1 | `:common-core:test :storage-jdbc:test :storage-postgres:test :storage-mysql:test :storage-mongo:test :postmaster:test :postbook:test :bootstrap-all:test` | JDBC testFixtures、Mongo 文档映射、自动装配、历史和媒体查询、清理；公共方法变化追加全模块 testClasses |
| R2 | `:common-api:test :common-core:test :postmaster:test :postbook:test :postdesk:test :infra-state:test` | 单批预算差分、历史读视图、版本权限、冷热水位、HTTP limit 与三个响应字段 |
| R3 | `:common-api:test :common-core:test :infra-state:test :infra-queue:test :postoffice:test :postbook:test :postmaster:test :postdesk:test :bootstrap-all:test` | S2S、系统通知、附件签名、发送权限、ACK、Redis owner、执行池拒绝和计数器 |
| R4 | `:common-core:test :postmaster:test :infra-queue:test :infra-state:test :postbook:test :postman:test :bootstrap-all:test` | 两种批次模式，P001/P002/P003/P004/P005/P007/P101 相关场景，消费位点与失败索引 |
| R5 | `:common-core:test :postman:test :postoffice:test :postbox:test :infra-state:test :infra-queue:test :postbook:test` | 直推池、控制事件、P102、Redis 去重、厂商隔离、设备 Token |
| R6 | `:common-core:test :postbook:test :postmaster:test :postdesk:test :infra-state:test :storage-jdbc:test :storage-postgres:test :storage-mysql:test :storage-mongo:test` | 提交后失效、删除与修复竞态、版本日志、持久同步点与失败恢复 |
| R7 | `:postoffice:test :infra-state:test :common-api:test :common-core:test :config:test :bootstrap-all:test` | TCP/WS、命令装配、登录租约、心跳、踢线、排空与网关错误 fixture |
| R8 | `:postdepot:test :object-storage-local:test :object-storage-s3:test :postdesk:test :postmaster:test` 加实际改名模块 | 搜索所有旧名、文档、CI 过滤和类路径，核默认授权装配 |
| R9 | 见下一节 | 汇总全单候选，禁止仅跑命中单个测试类的过滤命令后即放行 |

### 3.3 最终离线命令和结果核账

从根目录执行。将 `REVIEW_DIR` 设为本次新创建的目录。要求安装 JDK 25，构建依赖按项目正常缓存配置。Gradle 报告中 `NO-SOURCE`、`FROM-CACHE`、`UP-TO-DATE`、禁用、环境跳过与本次执行分栏记录。已有历史输出按模块和 XML 修改时间核查，禁止用遗留 XML 补本次失败。需要重现时只对相应集合用 `--rerun-tasks`。

```bash
set -euo pipefail
: "${REVIEW_DIR:?先执行 3.1}"
(
  cd server
  ./gradlew --version
  ./gradlew --console=plain compileJava testClasses \
    verifyHistoryArchitectureBoundary verifyBusinessStorageArchitectureBoundary \
    verifyObjectStorageArchitectureBoundary verifyQueueArchitectureBoundary \
    verifyStateArchitectureBoundary verifyModuleDependencyGraphBoundary \
    verifyPackageOwnershipBoundary verifyCodeConventions verifyErrorHandlingGates \
    :common-api:verifyErrorCatalog test
) 2>&1 | tee "$REVIEW_DIR/gradle.log"
node scripts/verify-error-gates.mjs 2>&1 | tee "$REVIEW_DIR/errors.log"
```

失败也要在原目录保留日志。记录每个 `<模块>/build/test-results/test/TEST-*.xml` 的 suite、tests、failures、errors、skipped 和具体失败方法，结合 `<模块>/build/reports/tests/test/index.html` 及任务列表核对。特别确认抽象存储契约落到具体引擎、参数化用例数量未下降、嵌入式 Kafka 实际启动。真实 PG 测试 `RealPostgresStorageIntegrationTest` 受 `CHEESEIM_REAL_POSTGRES_URL` 控制，未设置时单列跳过，不能替代 R9。

若改动触及入站提交、幂等身份、发布与完成顺序，按 [模型说明](../../../formal/ingress/README.md) 核对假设，从仓库根运行 `bash formal/run.sh`。保存 `formal/results/` 中正常模型与两组故意破坏模型的日志，核实正常配置成功且反例分别命中 `UniqueIdentity` 和 `CompleteAfterPublish`。模型只覆盖单会话简化行为。组批、索引、租约实现、群授权和真实存储必须另验。环境启动失败不能算作反例。

### 3.4 真实环境、压测与停止条件

按 [压测手册](../../perf/tcp-1w/README.md) 与 [历史记录](BENCHMARKS.md) 准备独立命名空间、测试租户、端口、库、队列及运行目录。先检查脚本实际版本、JAR 来源、配置覆盖和既有 PID，确认本轮拥有资源。下列命令仅用于隔离目标。禁止在共享环境清库、杀进程或复用他人运行目录。机密只经运行时注入。

```bash
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_BUSINESS_STORAGE_TYPE=postgres
export CHEESEIM_HISTORY_STORAGE_TYPE=postgres
# 按拓扑分开执行，完成一次并核账后再启用下一种。
bash server/perf/tcp-1w/02-start-all-in-one.sh start
bash server/perf/tcp-1w/04-run-suite.sh all-in-one T0
# T0 验证实际存储、成功连接和对账来源后，依次把 T0 换为 T1、T2、T3。
bash server/perf/tcp-1w/02-start-all-in-one.sh stop
bash server/perf/tcp-1w/03-start-microservices.sh start
bash server/perf/tcp-1w/03-start-microservices.sh status
bash server/perf/tcp-1w/04-run-suite.sh microservices T0
# 同样逐档执行 T1、T2、T3，保存每档证据。
bash server/perf/tcp-1w/03-start-microservices.sh stop
```

- `common.env` 有 Mongo 默认值。两拓扑均核实际启动日志、活动数据源和 PG 映射增量，确认六服务与 all-in-one 的历史审计都命中 PG。T0 为 20 连冒烟，T1 万连心跳，T2 万连稳态，T3 万连阶梯。记录每档实际速率、时长、客户端版本、预热、排空上限和 ACK 配置。用同一版本负载工具比较基线与候选，不能把两个拓扑的差距当作前后收益。
- **故障样本**。① 历史提交之后、下游发布之前中断 postmaster，恢复后对照原身份与 seq。② postman 在部分节点成功后中断，核实重放、去重、离线策略与排空。③ 仅对隔离的测试状态模拟路由或热水位丢失，停止后续发送，按正常会话发现与补拉接口取回最后一条。④ 断开旧网关重连同一设备，再释放旧连接；群成员变更后重放，检查原身份、快照和授权交集。故障注入点无法确认时保留未验，不能用随机重启代替精确时序。
- **核账**。以会话、发送者、clientMsgId 去重，按持久、瞬时、已提交重放、明确拒绝、未决分类。普通无故障持久场景排空后每个应提交身份恰有一份历史与映射，附件一致；有拒绝时单独核对拒绝结果。逐设备比较授权应收、在线实收、离线策略、最终补拉与重复可见数。禁止直接断言 ACK 数等于全部历史行数。
- **停止条件**。越权、漏历史、序号复用、重复可见、旧连接误删新路由、未解释拒绝或排空后仍不守恒立即停止升压，保存首个样本。资源不等、限流配置变化、工具版本不一致先纠正实验。记录 ACK/E2E P50/P99、吞吐、队列 lag、排空时间、CPU、RSS、GC、连接池与 DB 锁等待。执行前冻结已有服务目标或同环境基线波动带；无既定阈值时对关键档基线和候选各做至少三次独立对照，若候选中位数持续落在基线范围不利一侧，暂停性能放行并复核。单轮结果只作观察，不能宣称性能提升。
- 归档 `server/perf/artifacts/tcp-1w/<mode>-<suite>-<timestamp>/`、脱敏日志和核账结果。仅关闭本轮服务与隔离资源。此单不等于完成多机百万连接、真实厂商全链路或所有存储生产环境验收。

## 4. 交接与复核记录

每轮由负责人追加一行，不覆盖首次复核结论。详细证据放在对应结果目录。执行单状态与目录中候选 SHA 一致；未提交时附基线 SHA、限本轮路径的 diff 与新增文件内容摘要。条件项采用保留结论时同样需要证据。

| 轮次与卡号 | 基线 → 候选 | 负责人 / 执行 / 复核 | 改动、删除及剩余调用方 | 测试通过 / 失败 / 跳过 / 受阻 | 证据、风险、回退与下一处符号 |
|---|---|---|---|---|---|
| 规划 | 158312ae + 1.2 列出的在途差异 | 待分配 | 仅执行单与入口 | 实现未开始 | 01 从影响清单开始 |
| R0 · 01 | `36c5fb9b`（1.2 三项并行工作已合入） | `coordinator` / `r0-baseline` / `coordinator` | 只读盘点；生成 `impact.tsv`(671 行) 与 5 份 `rg-*.txt`；0 源码改动 | R0 仅盘点未跑测（JDK 25.0.5.1+2 / Gradle 9.9.3 / 23 模块确认） | 证据：`scratch/server-design-review/card-01-baseline.md`；下一卡 `02`（`MessageHistoryRepository`） |
| R1 · 02 | `36c5fb9b` → 工作区 | `coordinator` / `r1-card02` / `coordinator` | `MessageHistoryRepository` 11 必需抽象+3 单向委托；新增 `AbstractInMemoryMessageHistoryRepository` 收敛 5 替身（净删 260 行） | R1 8 模块单测 + 6 根门禁全通（`:postmaster:test` 187 项、PG/MySQL/Mongo 契约全通） | 证据：`scratch/server-design-review/card-02-report.md`；并行推进 `03`（快照规范）与 `06`（发送入口） |
| R1 · 03 | `36c5fb9b` → 工作区 | `coordinator` / `r1-card03` / `coordinator` | 删 `MessageSlot.recvId`、新增 `MessageSlotSnapshotSupport` 统一 `toMessage`/`restoreSnapshot` 与防御性拷贝，BSON `Binary` 隔离在 Mongo 适配器 | R1 8 模块全通（`BUILD SUCCESSFUL in 31s`，含 6 根门禁；`RealPostgresStorageIntegrationTest` 无实库 SKIPPED） | 证据：`scratch/server-design-review/card-03-report.md`；推进 `04`（同步预算与续拉） |
| R2 · 04–05 | `36c5fb9b` → 工作区 | `coordinator` / `r2-card04` / `coordinator` | 新增 `MessagePullBudget` 统一字节估算与裁剪（删两处重复估算，净 -146 行）；整理 `getConversationReadSnapshots` 并保护 `resolveAckWatermark` | R2/R3/R4 8 模块联验全通（`BUILD SUCCESSFUL in 9s`，含 6 根门禁） | 证据：`card-04-report.md`、`card-05-report.md`、`r2-r3-r4-integration.log` |
| R3 · 06–07 | `36c5fb9b` → 工作区 | `coordinator` / `r3-card06` / `coordinator` | `MessageSendPipeline` 具名工厂 `forGateway`/`forDurableRecovery` + sealed `PreparedSend` + 所有权契约 + 5 项租约/延迟回调/inflight 补强测试 | R2/R3/R4 8 模块联验全通（`BUILD SUCCESSFUL in 9s`） | 证据：`card-06-report.md`、`card-07-report.md`、`r2-r3-r4-integration.log` |
| R4 · 08–09 | `36c5fb9b` → 工作区 | `coordinator` / `r4-card08` / `coordinator` | `IngressEventListener` 新增 `CommitBatchOutcome` 上移冲突恢复至严格递减 `while` 循环、提取 `runPostCommitPipeline`；`GroupFanoutEventListener` 提取 `processMultiPageJob`（保留 `uc:max` 先于 `DELIVERY`） | R2/R3/R4 8 模块联验全通（`BUILD SUCCESSFUL in 9s`） | 证据：`card-08-report.md`、`r2-r3-r4-integration.log`；并行推进 R5(`10`) 与 R6(`12`) |
| R5 · 10–11 | `36c5fb9b` → 工作区 | `coordinator` / `r5-card10` / `coordinator` | `DeliveryEventListener` 重命名 `deliverBatch` 并 6 阶段拆分 + `RequeueDecision` + 修复 `withRetryMetadata` 原地污染；卡 11 只读验证零改动 | R5 6 模块单测 + 6 根门禁全通（`BUILD SUCCESSFUL in 11s`；`postman` 38/38、`postoffice`/`postbox` 关键测试全通） | 证据：`card-10-report.md`、`card-11-report.md`；推进 R7(`14`) |
| R6 · 12–13 | `36c5fb9b` → 工作区 | `coordinator` / `r6-card12` / `coordinator` | `ConversationSettingsMutationService` 提取候选收集与共享普通群过滤；新增 `CacheInvalidationRegion` 移除 `ViewReadyInvalidationRegion` 6 个死方法 | R6 9 模块单测 + 6 根门禁全通（`BUILD SUCCESSFUL in 48s`，802 通过，0 失败，1 环境门控跳过） | 证据：`card-12-report.md`、`card-13-report.md`；等待 R7(`14`) 后推进 `15` |
| R7 · 14–15 | `36c5fb9b` → 工作区 | `coordinator` / `r7-card14` / `coordinator` | `ConnectionManager#addConnection` 4 阶段重构 + 实例守卫 + 4 确定性并发测试；`MessageHandlerFactory`→`MessageHandlerRegistry`（零旧别名）+ 重复命令 fail-fast | R7 6 模块单测 + 6 根门禁全通（`BUILD SUCCESSFUL in 14s`，338/338 通过，含 `bootstrap-all`） | 证据：`card-14-report.md`、`card-15-report.md`；推进 R8(`16`) |
| R8 · 16–17 | `36c5fb9b` → 工作区 | `coordinator` / `r8-card16`、`r8-card17` / `coordinator` | 修正 3 处注释反例与媒体装配 Javadoc；同步 6 份 `ARCH.md`/`MEDIA_STORAGE.md` 并验证 `17.1–17.5` 源码+单测阅读链路 | R8 8 模块单测 + 6 根门禁全通（`BUILD SUCCESSFUL in 19s`）；6 文档 `git diff --check` 零告警 | 证据：`card-16-report.md`、`card-17-report.md`；进入 R9(`18`) 全量门禁 |
| R9 · 18 | `36c5fb9b` → 工作区 | `coordinator` / `r9-card18` / `coordinator` | 只读集成与删除审计；0 残留旧别名、0 `.proto` 变更；`ViewReadyInvalidationRegion` 确认为实现 `CacheInvalidationRegion` 的私有 3 方法适配类 | 23 模块 242 suites / 1202 tests / 0 fail / 1 env-skip；9 根门禁 + 错误目录 + `verify-error-gates.mjs` 全通；TLA+ 1155 万态 0 错且双反例命中 | 证据：`card-18-report.md`、`gradle.log`、`errors.log`、`tla.log`；推进 R9(`19`) 真实环境复核 |
| R9 · 19 | `36c5fb9b` → 工作区 | `coordinator` / `r9-card19` / `coordinator` | 0 源码改动；本地 PG 17.4 / Redis 7.4.2 / Consul 1.20.2 / Kafka 4.2.2 隔离验证 + 7 `bootJar` 重建 | `RealPostgresStorageIntegrationTest` PASS；TCP+WS 多端与踢群 PASS；双拓扑 T0–T3 8/8 PASS（T3 `dup_seq=0, dup_id=0`）；4 故障演练 4/4 PASS；`ZERO_STRAY_PROCESSES` | 证据：`card-19-report.md`、`card19/`；推进 R9(`20`) 负责人独立复核 |
| R9 · 20 | `36c5fb9b` → 工作区（56 跟踪 + 8 新增） | `coordinator` 独立复核 | 反向追踪 6 个公开契约，确认 `ZERO_DELETED_SYMBOL_LEAKS`、`DIFF_CHECK_OK`，分离用户文档改动，未 commit/push | 100 / 100 项全部附证据勾选，G1–G5 全部通过 | 证据：`card-20-final-audit.md`；等待用户确认交付与提交 |

**计分方法**。复核人在通过项行尾加 `【证据=报告相对路径#测试名或文件符号】` 并勾选。失败、跳过和待验保持空框。在下表单独记录硬门槛。脚本只查编号和证据格式，不能代替人工检查证据是否真实、版本是否匹配。第 20 卡的归档项核对快照文件和交接信息齐备后再封存分数。

| 轮次 | 通过数 / 100 | G1 | G2 | G3 | G4 | G5 | 版本、复核人、证据目录 |
|---|---|---|---|---|---|---|---|
| 首次独立复核 | **100 / 100** | 通过 | 通过 | 通过 | 通过 | 通过 | `36c5fb9b` + 工作区候选 / `coordinator` / `scratch/server-design-review/` |
| 最终复核 | **100 / 100** | 通过 | 通过 | 通过 | 通过 | 通过 | `36c5fb9b` + 工作区候选 / `coordinator` / `scratch/server-design-review/` |

```bash
python3 - <<'PY'
from pathlib import Path
import re
s = Path("server/docs/architecture/SERVER_DESIGN_PLAN.md").read_text()
rows = re.findall(r"^- \[([ xX])\] (\d{2}\.\d) (.+)$", s, re.M)
expected = [f"{i:02d}.{j}" for i in range(1,21) for j in range(1,6)]
if [key for _,key,_ in rows] != expected:
    raise SystemExit("检查项缺失、重复或顺序不对")
passed = []
for flag,key,line in rows:
    if flag.lower() == "x":
        if not re.search(r"【证据=[^】\s]+】$", line):
            raise SystemExit(f"{key} 缺证据")
        passed.append(key)
print("通过", len(passed), "/ 100；仍需单独核实 G1–G5")
print("未通过或待验", " ".join(k for k in expected if k not in passed))
PY
```

交付报告至少包括首轮和最终通过数、各硬门槛结论、未验环境、已接受代价与重评条件、关键文件和证据路径。未经确认不根据分数自动提交代码。

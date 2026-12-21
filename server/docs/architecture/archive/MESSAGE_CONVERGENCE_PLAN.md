# 消息链路收敛执行单 · S3 身份与 S2 历史提交

> 过程记录 · 发送身份与历史事务交付及复测记录。现行设计见[架构评估](../ASSESSMENT.md)。

**本轮目标**　一个版本内完成从发送到补拉的纵向重构。保留七服务、异步受理与批量能力。每个持久身份只由历史事务决定一次 seq 和消息快照。删除独立历史队列、提前绑号和为异步落库缺口维护的状态。开发期无旧版迁移、双写、混部和兼容开关。

**阅读顺序**　先看下表，再读所接任务卡及其上游契约。依据见[实测](../BENCHMARKS.md#pg-contention)、[取舍](CONVERGENCE.md#s23)、[验收标准](MILLION_DAU_REMEDIATION.md#acceptance)和[团队规则](../../../../AGENTS.md#11-ai-开发团队与架构管理)。本单管理本轮代码顺序与交接。原评估中的阶段门槛集中在整轮验收，不逐卡执行。

## 1. 当前交接点

**当前交接点（2026-12-21）**　本节以下 A1–D2、R、T 结果及交付记录均为前一轮历史结果。本轮 R2-01、R2-02、R2-03 均已验证。首次全量任务图包含隔离 PostgreSQL，PG 实测通过；全量 Gradle 因 postbook 测试编译错误和 Mongo 自动配置测试两项 Mockito 断言失败。定向修复后，postbook、storage-mongo 与代码规范门禁全部通过。按首次日志中的其他模块结果，加定向重测覆盖的 postbook/Mongo XML（排除初次陈旧 postbook XML）汇总为 1,035 tests、0 failures、0 errors、0 skipped。没有重跑所有模块；全量任务图仍记录为首次失败，真实 PG 只在首次全量运行中实测。

| 卡 | 依赖 | 写入者与主要范围 | 状态 | 下一个落点或证据 |
| --- | --- | --- | --- | --- |
| A1 身份与路由 | 无 | 开发甲，common-api、common-core/send 与 util | 已验证 | `queue.proto` field 4、`MessageSendFingerprint`（排除动态 `needOfflinePush`）、`ConversationIdUtil.buildIngressPartitionKey`、`MessageSendPipeline`、`NotificationSender`；`:common-api:test`、`:common-core:test` 通过 |
| A2 历史写契约 | 无 | 开发乙，common-core/history 与 sequence | 已验证 | `MessageHistoryRepository.commitBatch`、`HistoryCommitInput/Result/Status`、`HistoryIntegrityException`、`ConversationSeqAllocator` 无状态计算器；`:common-core:test` 通过 |
| B1 关系库 | A1、A2 | 开发甲，storage-jdbc、postgres、mysql 与对应 DDL | 已验证 | PG/MySQL DDL 迁移与 `payload_fingerprint`、`JdbcMessageHistoryRepository.commitBatch`（含 PG `VALUES JOIN`）、`JdbcStorageRetentionCleaner` 安全清理、`History*AutoConfiguration`；`:storage-jdbc:generateJooq`、`:storage-jdbc:test`、`:storage-postgres:test`（45 通过/1 跳过真实 PG）、`:storage-mysql:test`（43 通过）通过 |
| B2 Mongo | A1、A2 | 开发乙，storage-mongo、distro/mongo | 已验证（离线） | `HistoryMongoAutoConfiguration` 事务模板、`MongoMessageHistoryRepository.commitBatch`（含 WriteConflict 重试与无事务快失败）、移除盲目 90 天 TTL；`:storage-mongo:test` 通过；真实副本集多文档事务待实测 |
| C1 入站与投递 | B1、B2 实现就位 | 开发甲，postmaster/listener、service、sender | 已验证 | `IngressEventListener` 切换 `commitBatch` + 冲突前缀回滚 + 重放快照与原版本恢复 + 按 `(groupId, version)` 拆扩散；`GroupFanoutEventListener` 授权交集；删 `HistoryEventProducer/Listener`、`IngressMessageFingerprint`、`ConversationSeqService`；`:postmaster:test` 166/166 通过 |
| C2 查询与可见性 | B1、B2 实现就位 | 开发乙，postmaster/history、postbook | 已验证 | `HistoryQueryService` 切换 `findCommittedMaxSeq` 读视图钳制；`ConversationSyncServiceImpl` 删无过滤回退；删 `BlockHistoryPersistenceService` 与 `postbook` 序列依赖；`:postmaster:test`、`:postbook:test` 通过 |
| D1 删除与装配 | C1、C2 | 开发甲，common、infra-state、infra-queue、postman | 已验证 | 删 `HistoryEvent`/`ProtoQueueHistoryEvent`/`TopicNames.HISTORY`/`bindSequences`/Redis 号段/pending&durableSeq/`HISTORY_GAP_REPAIRED`/`GROUP_POSTMASTER_HISTORY`；全仓符号扫描清零；`:infra-queue:test`、`:infra-state:test`、`:postman:test`、`:bootstrap-all:test` 通过 |
| D2 部署与文档 | C1、C2 | 开发乙，配置、运维、部署及事实文档 | 已验证 | `infra/config`、`ops-center`、`distro/{create-im-topics,test-create-im-topics}.sh`、全仓事实文档与观测同步完成；`:config:test`、`:ops-center:test`、`MOCK_ONLY=1 bash distro/create-im-topics.sh`（4 主 + 4 DLT）通过 |
| R 整体差异复核 | D1、D2 | 架构负责人 | 已验证 | 第 5 节 7 项判退核查通过；`git diff --check` 退出码 0；全仓旧符号残留清零 |
| T 集中验证 | R 阻断项已修正 | 架构负责人代行 Tester | 已验证（离线） | JDK 25 全量 `--rerun-tasks` 127 任务成功，1029 通过 / 1 跳过（`RealPostgresStorageIntegrationTest`） / 0 失败，7 项架构门禁与 `verifyCodeConventions` 全过；真实库与集群容量待独立环境验收 |
| R2-01 postbook 冷缓存进度滞后 | 前轮 R/T | 修正执行者 | 已验证 | `ConversationSyncServiceImplTest.coldPersonalWatermarkShouldDiscoverCommittedTailBeforePull` 定向复测 PASSED；`:postbook:test` 通过 |
| R2-02 入站与存储重放标志 | 前轮 R/T | 修正执行者 | 已验证 | `P004IngressAndHistoryIdempotencyTest` 的 Redis 丢失重放恢复原身份/seq、重放变化和冲突断言 PASSED；`P007GroupPermissionConvergenceTest` 原版本快照与首次群版本拆分/授权交集断言 PASSED（首次全量运行） |
| R2-03 Mongo 历史事务装配 | 前轮 R/T | 修正执行者 | 已验证 | `HistoryMongoAutoConfigurationTest.shouldFailFastWhenMongoDatabaseFactoryIsMissing` 与 `shouldFailFastDuringAssemblyWhenTransactionsAreDisabled` 定向复测 PASSED；`:storage-mongo:test` 通过 |
| T2 集中验证 | R2-01、R2-02、R2-03 | Tester | 已验证（定向修复集） | 首次全量日志 `/tmp/cheeseim-round-verify.log`：JDK 25、`--offline --rerun-tasks --continue`，126/126 actionable tasks；`RealPostgresStorageIntegrationTest` PASSED，7 项架构门禁与 `verifyCodeConventions` PASSED；因上述已修复测试问题 BUILD FAILED。定向日志 `/tmp/cheeseim-round-retest.log`：`:postbook:test :storage-mongo:test verifyCodeConventions` BUILD SUCCESSFUL（48 actionable，9 executed、39 up-to-date）。汇总首次日志非 postbook/Mongo XML + 定向重测 XML 为 1,035 tests、0 failures、0 errors、0 skipped；排除首次陈旧 postbook XML。`git diff --check` 退出码 0。未重跑全量任务图；PG 仅首次运行，私有实例已停止并清理 |

每一行由负责人维护，记录实际执行者、最后完成的符号、剩余调用方、下一步、待验项或失败证据。状态按根规范填写。每列同一时刻最多两个写入者，单人时按表顺序执行。各卡包含同模块相关测试源码。共用测试或文件冲突时先归一位写入者。任务之间允许短暂编译不通，必须写清待接线处，禁止交付半成品。

**直接接手指令**

> 读取根 AGENTS.md、docs/INDEX.md、server/AGENTS.md 及本单。对照 git status、基线与当前 diff 找到首张未完成卡。沿用已经确认的取舍，先改实现与回归用例。交接只报卡号、变更文件与符号、删除项、未完成连接点和待验风险。完成后继续下一张可执行卡。A–D 不逐卡跑测试，不提交、不重置、不增兼容层。全部接线后按 R、T 集中复核验证。有未决问题只暂停受影响的卡。

## 2. 本轮固定的架构决定

| 已知证据 | 代码决定 | 接受的代价和重评条件 |
| --- | --- | --- |
| 100 条批、8 写者独立会话 109,774 条/s，同一热点 12,899 条/s、整批 P99 265 ms | 复用 INGRESS 同键有序消费，跨会话并行。库内按会话排序加行锁 | 热点排队。实际健康分区尾延迟或积压恢复越界再调整批量，禁止另建热点调度器 |
| 热点小批 10 条、8 写者仅 2,891 条/s | 同批聚合身份与分号，保留批量查重、历史与映射多行写 | 不强等满批。合并等待计入端到端延迟，不能将单热点与整系统目标直接比较 |
| 百万行 VALUES JOIN 均值改善 7.5%–19.2%，部分 P99 波动 | PG 候选用现有复合主键与三元组去重，验证实际 jOOQ 参数化查询。保留数据库默认计划 | 若真实适配器无稳定收益，保留 IN 即可，不增加索引、缓存或动态 SQL 选择器 |
| Redis 回拨可重复发号，异步 HISTORY 先清后登记可卡游标 | 一次本地事务确定序号和历史。已提交上界只从历史域获取 | 数据库变慢时由现有 INGRESS 积压。允许重复传输，用户可见身份和未读不能重复 |
| 入口与持久载荷对 attributes 判断不同，重放会覆盖群版本 | 保存首次业务指纹，恢复已提交快照，授权校验与原始成员范围取交集 | 网关缓存丢失可重复受理。已提交结果不因后续权限和推送策略变化而重写 |

**非目标**　不调整七服务拓扑、厂商推送、网关重试、SDK 公开协议、群扩散阈值或通用写入器。不扩展为 S4–S7 全量重构。去掉无过滤回退属于本次查询切换的必要条件。PostgreSQL 首先验收，MySQL、MongoDB 保留等价契约。任何引擎缺少原子能力时标记受阻，不偷偷降级或扩大默认支持范围。

## 3. 目标路径与故障恢复

```text
postoffice  规范身份与发送租约 → INGRESS 确认 → Accepted
postmaster  保留原下标 → claim → 批量鉴权与候选消息准备
            历史库本地事务 [锁会话 → 判身份 → 批量分号 → 历史/映射/附件 → 提交]
            会话视图 → 热水位与未读 → DELIVERY / GROUP_FANOUT 发布确认
            completeBatch → 允许提交 INGRESS 连续完成前缀
postbook    权限区间与删除下界 → postmaster 查询已提交历史 → 返回实际扫描进度
```

| 中断位置 | 恢复动作 | 禁止行为 |
| --- | --- | --- |
| Broker 已确认，受理标记或回包失败 | 客户端沿用身份，入口返回原受理结果或再次入队 | 把受理当成历史可读或设备送达 |
| 分号后、数据库提交前 | 回滚本批，释放本次未完成 claim，重放再判身份 | 发布暂定 seq、缓存可见上界或投递 |
| 提交响应未知 | 按系统失败重放，先查映射和原槽位 | 猜测未提交、换 ID、按坏消息隔离 |
| 提交后，视图或投递未完成 | 恢复原快照，重做幂等副作用，按原授权范围收窄 | 将「已有映射」当作「已完成消费」 |
| 投递确认后、完成标记或位点失败 | 复用已完成标记，必要时允许重复发布，按身份和 seq 去重 | 重复未读、重建已删除视图、扩大收件人 |
| 批内确定性错误 i | 以原始输入位置为准，前缀完成后隔离 i，后缀释放重放 | 按排序后的索引提交，或把前序系统故障转为确定性失败 |

## 4. 开发卡

路径相对 `server/`，`distro/` 相对仓库根。类名是定位锚点。每张卡只做代码和测试源码修改、引用扫描与差异自查，完成即交下一卡。A 阶段先约定指纹字段和存储方法签名，后续依赖按该签名直接实现。

### A1 · 一套身份和分区规则

- [MessageSendPipeline.prepareSend](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L197) 在静态选项归一化后、动态离线策略改写前计算规范身份和指纹。抽取现有会话判定供发布、入站与恢复共用。身份为规范会话、发送人、clientMsgId。保留 deterministicServerMsgId、首次时间与发送租约。审计系统通知的 ID 生成，承诺历史却无稳定身份时在受理前拒绝。
- 由 `MessageSendFingerprint` 唯一规定业务字段。正文、附件引用、静态选项、attributes 参与，网关时间、状态、seq、动态推送结果和服务端群版本不参与。检查动态改写后能否重建首次输入。不能重建时仅在 `queue.proto` 的 `ProtoQueueMessage` 和内部映射传入原始指纹，覆盖同步、异步、重放、DLT。客户端不提供可信指纹。不要改 `message_protocol.proto`。
- [IngressMessagePublisher](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/IngressMessagePublisher.java#L28) 两种发送路径共用持久身份分区。普通单聊双向同键，群按群，个人通知按接收人，群通知按群通知会话。显式通知与 PRIVATE + notification 一致。分开检查 postman 对 `buildQueueKey` 的复用，禁止顺带改错 DELIVERY 重投键。临时消息沿用其既有语义。
- 改 `tryRecoverFromDurableMapping` 与消费端复用同一指纹比较，避免只比正文。无历史仓储的拆分网关不新增同步 RPC。回归落在 `P004MessageIdentityAndIdempotencyTest`、`IngressMessagePublisherTest`。交接给 B、C 的内容为指纹来源、规范键函数和消费端解码位置。

### A2 · 把原子提交收口到历史仓储

- 在 [MessageHistoryRepository](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/history/MessageHistoryRepository.java#L42) 替换接受已分号 HistoryEvent 的写入口。建议签名为 `List<CommittedMessage> commitBatch(List<PendingMessage> inputs)`。名称与现有 JDBC 内部类型冲突时区分命名。只用现有领域值和最小记录，禁止暴露 JDBC、Mongo、Kafka 类型。禁止默认逐条循环或空实现。
- 输入保留原始下标、规范会话、原指纹和未分号消息（含首次候选群版本）。输出按输入关联，带首次写入或重放标记、已提交身份和原快照。相同身份同指纹只分一次号。冲突携带**首个冲突原下标**，整笔回滚。业务拒绝、已撤回、映射缺槽位和技术异常不能一律等同于首次写入。
- `MessageIdMapping` 增加原始指纹，时间、seq 与原群版本优先取既有映射和 `MessageSlot`。映射和槽位不一致时阻止重新分号并报告数据异常。映射已保留而正文按规则过期时返回明确的过期结果，禁止重新发布。未确定可靠的过期判断前不得把缺槽位视为过期。
- [ConversationSeqAllocator](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) 只负责依据事务已锁定的旧上界和新身份数计算每会话区间，检查溢出和无新增的批次。锁与持久化由同一历史适配器负责。禁止再从业务库申请号段，禁止上层拿号后另调写库。读上界、min_seq、诊断保留只读语义。将原号段测试替换为区间、批内重复、顺序、上界溢出断言。

### B1 · PostgreSQL 与 MySQL 共用事务契约

1. 移动 `distro/{postgres,mysql}/schema-business.sql` 的序列表到各自 `schema-history.sql` 与 `schema-history-partitioned.sql`，同步 PG 的表参数、注释、映射指纹、测试 DDL。保留 min_seq。max_seq 改为已提交上界。PG 普通 DDL 是 jOOQ 生成源，不手改生成文件。确认分区表的主键仍含会话键。
2. 从 `JdbcBusinessRepositoryConfiguration` 移除业务写序列的装配。沿 `HistoryPostgresAutoConfiguration`、`HistoryMysqlAutoConfiguration` 核对历史 DSL、连接和事务管理器，尤其是业务与历史 URL 分离时。不能因本机共用连接池就假定事务相同。
3. [JdbcMessageHistoryRepository](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L118) 先在事务外准备静态数据。单物理库事务内按会话升序批量补缺行并锁定，批查去重身份，命中才批取原槽位。锁内复核候选，不用缓存结果替代。按输入顺序分配每个会话的新身份，批量更新上界与写历史、附件、映射，检查影响行数。复用现有 100/200 分块。不可逐条往返、跨事务重试一半或持锁调用远程服务。
4. 在 `findMappingsByClientIdentities` 保留入参去重与结果映射。PG 用参数绑定的 VALUES JOIN，MySQL 用已支持的批查方言。现有 serverMsgId 查询保留给真实查询方，不在新消息路径重复查询两次。重试以整笔事务为单位，复用现有死锁重试预算。多个物理库按原序切成可独立提交的段，失败后复用前段已提交身份。
5. `JdbcStorageRetentionCleaner` 所有清理入口对齐。映射不能早于仍可见历史和承诺重放窗口失效。现有 90 天只是默认值。结合可识别的首次受理时间和重放期限判定，无法证明安全时保留映射并记录增长成本。清理历史不回退序列。
6. 更新 `AbstractMessageHistoryRepositoryContractTest`、`PostgresMessageHistoryContractTest`、`MysqlMessageHistoryContractTest`，从 `AbstractBusinessP2ContractTest` 迁移相关责任。断言分库、并发首次写、反序会话、冲突回滚、批内去重、附件异常与提交未知。真实数据库测试与离线单测分离。

### B2 · Mongo 适配器

- 在 `HistoryMongoAutoConfiguration` 和 `MongoMessageHistoryRepository` 明确历史库 client、session、事务管理器。将序列、历史块、映射、附件放在同一事务内。沿用已有块模型与索引，核查 `ConversationSequenceRepositoryImpl`、映射过期策略和 `distro/mongo/enable-im-sharding.js` 的集合、唯一键及分片键。
- 有序变更序列文档以取得写冲突保护，再在同一事务核对身份，冲突后重新开始整个事务。禁止分步 bulk 成功就宣称原子提交。无事务能力的部署明确标记受阻，交负责人裁决，不用另一套队列兜底。
- 对齐 B1 的可观察结果，增加跨块、并发写同块、回滚、重复提交的断言。嵌入式替身不能证明副本集事务。未验证事务的环境不得标为通过。

### C1 · 在入站完成持久化与重放

1. [IngressEventListener.onMessage](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L212) 保留原始下标、结构校验、批内折叠、claim、最早错误选择和按 owner 释放。用 A1 的规则替换 `IngressMessageFingerprint` 的独立定义。按 `MessageRouteDecision` 区分历史、投递和通知，瞬时消息不分号。回执和不投递路径按实际副作用完成。
2. 对需要鉴权的消息，在事务外批量取得候选权限。**已提交重放不得被今天的发送权限当成新发拒绝。** 复用既有映射预查或对拒绝候选批查已提交身份，把首次发送的拒绝与恢复已提交事实分开。授权未知时不扩大发送范围。正常首次写不新增逐条查库。事务内再次核准真实身份，以提交结果为准。
3. 在 `handleClaimed/handleRuns` 用 A2 取代 `bindStableSeqsAcrossRuns`、`collectMissingForSeq`、`addHistoryEvent`、HISTORY 发布与 `registerPendingHistoryCommitments`。合并重复的 `reconcilePersistedIdentities` 与跳过窗口逻辑。事务失败没有发布资格。确定性冲突整批回滚后重做健康前缀，后缀不提前完成。原 `BatchMessageProcessingException` 下标与 P0-01 保持一致。
4. 只从已提交结果构建视图、未读与投递。首次群版本随历史槽位落库。恢复时不得调用 `stampGroupMembershipVersions` 覆盖旧版本。检查 `collectGroupFanoutJobs`、`buildGroupFanoutEvent`、`GroupFanoutEventListener` 与 `GroupFanoutPlanner`。按群和原版本拆批，取消息原成员范围与现行授权交集。会话最大 seq 与该条版本成对推进。重组批次可能改变 `groupFanoutJobId`，不能只靠批次 ID 防重。
5. 沿用 `ensureConversationsIfNeeded` 的删除与重建保护，先视图后热状态。对新写和已提交重放均补齐缺失副作用。未读根据实际可见 seq 幂等推进，不能按整批大小累加，也不能因是重放就一概跳过。保持超级群提示、普通群扩散、直投和关闭投递语义。等待必要发布 ACK 后才完成 inbox。释放失败不能掩盖首个错误。
6. 直接更新 `IngressP001AcceptanceTest`、`IngressP002ConversationCreationTest`、`IngressCrossConversationBatchTest`、`IngressDurabilityAndUnreadTest`、`P004IngressAndHistoryIdempotencyTest`。断言最终可见结果、失败位置与副作用顺序，删除仅用于验证 HISTORY 调用次数的断言。

### C2 · 已提交历史与授权同步

- [HistoryQueryService](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L258) 去掉 durableSeq、minPending 与缺失缓存猜测。已提交上界和查询页来自同一可靠读视图，不能用快缓存上界跨过慢副本。不得因为最高已提交序号较大而把截断页标为完成。区分上界、最后可见消息和真实扫描终点，空权限集拒绝，空可见页按实际覆盖范围推进。
- [ConversationSyncServiceImpl](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java#L355) 删除过滤查询为空时的无过滤回退。空响应或依赖失败按可重试失败处理，不推进游标。与 `ConversationVisibilityResolver`、`ReadStateServiceImpl`、`DeliveryStateServiceImpl` 一起核对成员区间、max(minSeq, deletedSeq)、撤回、读点、送达与未读。缓存全失或最后一条提示丢失仍能通过已有同步发现。
- 检查 `ConversationSequenceRepository` 每个引用。上述服务有仅作构造参数的引用，随测试调用方清掉。实际诊断读取见 `PostBookDiagnosticsProvider`、`PostMasterDiagnosticsProvider`。由持有历史存储的模块报告上界，postbook 无此数据源时标明诊断不可用或复用现有查询能力。禁止为无效形参把整个历史库装进 postbook。
- 把 `P005HistoryGapRecoveryTest`、`P005DeleteAndLateHistoryTest` 改为提交前不可见、提交后可发现、无迟到低号、删后不复活、越权不回退。保留 `P003SuperGroupHistoryAndIngressTest` 对读扩散的约束。将 `BlockHistoryPersistenceService` 内仍承担的转换、校验移至明确的所有者后删除旧写入口。

### D1 · 移除重复机制

| 删除目标 | 直接修改面 | 保留项 |
| --- | --- | --- |
| HISTORY 生产消费 | C1 删除 HistoryEventProducer、HistoryEventListener。D1 清理 HistoryEvent、ProtoHistoryEventMapper、queue.proto 中 ProtoQueueHistoryEvent、TopicNames、KafkaTopicConfiguration 与专属 DLT 注册 | ProtoQueueMessage、QueueMessageMapper、gatewayRecvAtMs、其他 topic 与 DLT、通用隔离审计 |
| 消费提前绑号 | IngressMessageInboxStore、RedisIngressMessageInboxStore 的 bindSequences、SequenceBinding、assignedSeq 及对应 Lua、序列化字段 | claim、租约、owner 校验、完成、释放、发送端受理结果 |
| Redis 号段 | RedisConversationSeqCacheStore、专属状态与参数、ConversationSeqAllocatorConfigurer 及自动装配注册。C1 清掉无职责的 ConversationSeqService 包装 | 唯一分号入口、事务内上界、历史读取和诊断、其他 Redis 路由与状态 |
| pending 与独立 durableSeq | ConversationStateStore、RedisConversationStateStore、RedisKeys、脚本、依赖注入与测试替身 | 已发布进度、成员版本、读点、送达、会话视图保护 |
| 缺口修复事件 | ControlEventTypeEnum、ControlEventDeliveryScheduler 及真实引用方中仅 HISTORY_GAP_REPAIRED 分支 | 其他控制事件及其稳定 code，禁止重排或复用已删除的值 |

只删除不再承担职责的实现。删除后扫描生产代码和测试代码，区分合法的 history 存储、运维历史与废弃的 HISTORY topic。不得批量删除所有含 history 的名称。

### D2 · 部署和观测同步

- 核对 `infra/config/src/main/resources/{modules/postmaster.yml,application-all.yml,profiles/cluster.yml,shared/kafka-topics.yml}`、`distro/helm/cheeseim/`、Kafka 建 topic 脚本与集群启动校验。删除历史 topic、DLT、并发、分区、批次参数及号段专属参数。保留历史数据源、其他主题的生产与消费确认。只改仓库声明，不连接外部环境删资源。
- 检查 `KafkaQueueConfiguration`、`KafkaDltOperations`、`KafkaQueueLagService`、`DltOpsCli`、告警、Grafana 和压测脚本。历史队列 lag 从运行清单移除，沿用 INGRESS lag、提交耗时、历史可读、设备对账和隔离指标。生产统计不能用 Broker ACK 替代历史可读。
- 切换代码时同步两级 AGENTS、postmaster 与存储 ARCH、ASSESSMENT 拓扑和能力矩阵、STORAGE、观测与部署说明、docs/INDEX。历史压测数字和原验收结论保留版本标识。只有真实变更客户端契约才走独立协议对齐流程。

## 5. 直接审查代码差异

每卡由开发对自己的路径做静态自查。整轮由一位负责人统一审查，不逐卡派 Reviewer。基线仅供定位，先确认祖先关系和用户已有修改。未跟踪的新文件需单独打开，不能靠 diff 覆盖。仓库根目录示例：

```bash
rtk git status --short
rtk git merge-base --is-ancestor 23d834d7 HEAD
rtk git diff --stat 23d834d7 -- server distro docs AGENTS.md
rtk git diff --check 23d834d7 -- server distro docs AGENTS.md
rtk git diff --function-context 23d834d7 -- server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java
rtk git ls-files --others --exclude-standard
rtk rg -n 'bindSequences|assignedSeq|registerPendingHistory|getMinPendingHistory|ConversationDurableSeq|HISTORY_GAP_REPAIRED|ProtoQueueHistoryEvent|TopicNames\.HISTORY|RedisConversationSeqCacheStore|ConversationSeqAllocatorConfigurer' server distro
```

若基线不在当前分支，先记录实际分叉点。逐条核对下表，在任务行记录文件与方法。审查结论只代表静态证据。

| 审查问题 | 可直接判退的证据 |
| --- | --- |
| 哪个连接拥有分号和写入？ | 业务 DSL 更新序列，历史 DSL 另开事务，或只在外层标注事务却未绑定同一管理器 |
| 批处理是否退化？ | 在消息循环中逐条查映射、分号、等待 RPC、提交，或持数据库锁等待下游 |
| 重放究竟恢复什么？ | 仅恢复 ID 与 seq，重盖当前成员版本，或命中历史立即完成消费 |
| 授权和进度能否证明？ | 过滤失败走无过滤查询，空页盲目推进上界，删后重建，慢副本尾部被跳过 |
| 原始失败位置是否保留？ | 排序或缩批后按新位置隔离，发布失败仍提交位点，数据库超时当作冲突 |
| 代码是否真正减少？ | 保留两套分号、双写、旧 topic 或无消费者修复事件，新增无证据的后台任务 |
| 测试是否仍有约束力？ | 删除旧断言后没有等价用户结果断言，以 mock 回值直接证明实现成功 |

## 6. 一轮集中验证

**执行时点**　A1–D2 完成、R 阻断项已处理后才执行。一个 Tester 汇总任务，按同一份 diff 跑一轮。之前的 H2、PG 微基准和旧版本测试不计入本次通过数。

**离线**　在仓库根执行下列命令。使用 JDK 25，Gradle 缓存齐备时可追加 `--offline`。代码生成、编译、测试和门禁使用同一 Gradle 任务图。明确记录失败、跳过及没有运行的任务。

```bash
cd server
rtk ./gradlew --no-configuration-cache --no-build-cache --rerun-tasks --continue \
  --offline \
  :common-api:generateProto :storage-jdbc:generateJooq compileJava test \
  verifyModuleDependencyGraphBoundary verifyPackageOwnershipBoundary \
  verifyBusinessStorageArchitectureBoundary verifyHistoryArchitectureBoundary \
  verifyQueueArchitectureBoundary verifyStateArchitectureBoundary \
  verifyObjectStorageArchitectureBoundary verifyCodeConventions
```

**本轮执行计划**　本轮 R2 修改接线后，先在 `server/` 使用 JDK 25 执行上述离线全量命令；再单独运行 `:storage-postgres:test --tests com.cheeseocean.im.storage.postgres.RealPostgresStorageIntegrationTest --offline --no-configuration-cache --no-build-cache --rerun-tasks`，由该 Gradle 进程继承 `CHEESEIM_REAL_POSTGRES_URL`、`CHEESEIM_REAL_POSTGRES_USERNAME`、`CHEESEIM_REAL_POSTGRES_PASSWORD`。真实 PG 使用 `/tmp` 下私有临时数据目录与空闲 localhost 端口，初始化一次性凭据，进程退出时通过 trap 停库并清理私有临时文件。全量离线运行不注入 PG 环境变量，单独实库用例结果不与离线全量用例数混算。

若实际修改 SDK 或压测器，按对应子项目规范在本轮追加受影响测试。禁止在单元测试里硬连外部中间件。出现第一批失败先按根因分组，记录复现命令。修复后只跑受影响测试和门禁。更改共享事务、协议、数据源装配时扩大到所有直接依赖方。

**集中验收用例**　每行保留输入、预期、实际证据和结论。合同测试使用现有存储契约，远端实验仅在获授权的隔离环境运行。

| 场景 | 输入与故障点 | 最低通过标准 |
| --- | --- | --- |
| 身份 | 双网关相同请求、同键改 attributes、仅动态选项变化、Redis 丢键、ACK 后断线 | 稳定 ID，一个已提交 seq、一份历史、一次有效未读；异内容不覆盖 |
| 批次 | 好、坏、好；前序发布超时；批内重复；缩批与重排 | 前序完成才可隔离原位置；系统失败可重放；后缀不丢 |
| 事务 | 分库连接、首次并发建行、相反会话顺序、附件写失败、提交响应丢失 | 序列与历史同进退，已公开的号不复用，最高已提交位置之前无迟到写入 |
| 恢复 | 提交后、建视图后、热状态后、投递 ACK 后、位点提交前分别中断，再清缓存重放 | 原身份与快照恢复，副作用可补齐，无新增未读或第二份可见消息 |
| 权限 | V10 提交，V11 加人、退群重入、撤回与清空，查询服务返回空响应 | 新成员无旧消息，撤权不泄漏，原授权设备正常发现，异常不越过游标 |
| 分区 | 普通群、双向私聊、多人发同一接收人的通知、冷热会话同批 | 相同持久身份路由一致；记录慢会话对独立会话的影响 |
| 分页 | 无可见行、截断、冷缓存、末条提示丢失、只读副本延迟 | 扫描有进展，未覆盖范围不提前完成，授权设备最终补齐 |
| 生命周期 | 历史清理、映射保留边界、人工重放、跨日重试 | 已承诺窗口不重号，超期有显式结果，序列不因清理重置 |

**真实环境**　用项目实际适配器和拆分数据源先核对事务，再用实际 INGRESS 消费跑相同输入。保留 MySQL 方言及 Mongo 副本集契约结果。预置百万行映射，叠加新写和重放，覆盖同热点与分散会话、10/100 条批、1/2/4/8 写者。按[原对照矩阵](CONVERGENCE.md#s23)补充实际成批率、冷热混合、数据库降速与恢复。使用独立基线和候选环境，不让两版同时写同一库。记录数据量、连接预算、执行计划、锁等待、事务 P99、热分区和健康分区积压、恢复时间。无权限或资源时明确标注待验，不据此宣称容量通过。

**结束条件**　误投、静默丢失、重号、重复可见、重复未读、不可恢复的位点错误任一出现即停止放量。容量按[百万 DAU 验收矩阵](MILLION_DAU_REMEDIATION.md#acceptance)原口径判定，2,000/5,000 条每秒为系统上行负载。合法受理率 ≥ 99.99%，受理 P99 ≤ 150 ms，单聊与普通群在线 P99 ≤ 500 ms、2 秒接收率 ≥ 99.9%，历史可读 P99 ≤ 2 秒，恢复后永久缺失为零。若瓶颈确认在锁内，先缩短持锁时间、调整既有批量参数并定向复测。仍越界则停止切换，保留可运行基线与候选差异，不自动引入补偿机制或重置用户工作区。

**交付记录**（2026-12-21，基于基线 `23d834d7`，工作区 150 个已改/删除文件 + 4 个新增 `common-core/history` 契约文件，未提交）：

| 维度 | 结论 | 证据与剩余待验项 |
| --- | --- | --- |
| 实现与删除面 | **通过** | A1–D2 全部落地，未新增兼容层或双写路径；`im_conversation_sequence` 归属历史域，`MessageHistoryRepository.commitBatch` + 无状态 `ConversationSeqAllocator` 成为唯一分号与落库入口；彻底删除 `HISTORY` topic/DLT、`HistoryEvent*`、`ProtoQueueHistoryEvent`、`BlockHistoryPersistenceService`、`ConversationSeqService`、`IngressMessageFingerprint`、`bindSequences`/`assignedSeq`、Redis 号段缓存与守卫、`durableSeq`/pending ZSET、`HISTORY_GAP_REPAIRED` 与 `ConversationSyncServiceImpl` 无过滤回退；第 5 节符号扫描清零、`git diff --check` 通过 |
| 离线测试 | **通过** | 使用 JDK 25（`/home/crel/.local/jdks/jdk-25.0.5.1+2`）执行第 6 节全量 `--no-configuration-cache --no-build-cache --rerun-tasks --continue`：`BUILD SUCCESSFUL`（127/127 任务执行完成），**1029 通过、0 失败、1 跳过**（`RealPostgresStorageIntegrationTest` 需真实 PG 环境变量）；7 项架构门禁与 `verifyCodeConventions` 全部通过；`MOCK_ONLY=1 bash distro/create-im-topics.sh` 验证仅产出 4 主 + 4 DLT = 8 主题 |
| 真实存储正确性 | **待验** | 本次离线会话未连接外部 PostgreSQL / MySQL / MongoDB ReplicaSet 实例。`RealPostgresStorageIntegrationTest`（真实 PG `VALUES JOIN`、`FOR UPDATE` 行锁、`reWriteBatchedInserts=true`、拆分连接池）、真实 MySQL 8.0+ 与真实 MongoDB 副本集多文档事务（`ReadConcern.SNAPSHOT` + `WriteConcern.MAJORITY` + `WriteConflict(112)` 回滚与重试）须在独立实库环境执行，不得以 H2 或内存替身代替 |
| 真实链路与容量 | **待验** | 百万行映射预置下的同热点与分散会话、10/100 条批、1/2/4/8 写者实测、冷热混合与数据库降速恢复、以及 2,000 / 5,000 条每秒系统上行负载下的端到端验收矩阵待在独立基线与候选集群执行 |

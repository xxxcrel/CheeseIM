# CheeseIM Server 架构与并发机制收敛方案

> 过程记录 · 收敛方案与对照实验。现行设计见[架构评估](../ASSESSMENT.md)。

第 1 至 5 节评审基线为 `40fd51e5`。第 6 节基于 `23d834d7` 验证 [S2 与 S3 的候选方案](#s23)，尚未切换运行链路。本轮实现顺序、文件归属与进度见 [S3/S2 交付执行单](MESSAGE_CONVERGENCE_PLAN.md)。整体容量标准见[百万 DAU 整改与验收计划](MILLION_DAU_REMEDIATION.md)。本方案记录取舍、责任边界与验证方法。

**开发期范围**　项目尚未正式上线，本方案及整改计划各项均可直接调整内部协议、存储结构与服务契约，无需保留历史版本兼容路径、迁移或混部方案。涉及共享契约时同步更新服务、SDK 和客户端。同版本的重放、故障恢复与安全性仍须完整验收。

**保留七服务边界，优先收敛重复的状态管理。** 当前最大的维护成本集中在群授权、消息恢复、消费位点和投递重试。同一个业务决定由多层分别作出，故障后很难判定哪份状态有效。先补齐消息身份、可见性和同步恢复的反例，再逐项移除重复控制。

## 1. 哪些复杂度值得保留

| 保留项 | 对应的 IM 负载或故障 | 收敛边界 |
| --- | --- | --- |
| postoffice、postmaster、postman 分工 | 长连接驻留、消息编排、跨节点扩散的资源峰值不同 | 保留按网关合帧和慢节点隔离。出现持续资源争用后再评估拆分进程 |
| postdesk、postbook、postbox、postdepot 分工 | HTTP 聚合、关系事务、厂商限额、媒体加工各有独立故障来源 | 厂商调用和媒体加工继续隔离。联调沿用 bootstrap-all |
| [网关有界执行器](../../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/BusinessMessageExecutor.java#L39) | 重连、状态回执可能挤占聊天处理能力 | 保留认证、状态、按连接分片的业务队列。按分片积压、拒绝率和聊天尾延迟调参 |
| [会话号段分配](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java#L69) | 热会话需要降低存储争用，切换后序号不能重复或回退 | 保留唯一分配路径。允许未使用空号，单独验证迟到历史 |
| 普通群写扩散、超级群读扩散 | 逐成员写入成本随群规模和发言频率相乘 | 保留分层。用群活跃度、成员数、设备数和单聊受影响程度复核 500 人阈值 |
| 存储契约与适配器 | 不同引擎的唯一约束、事务和批写行为有差异 | PostgreSQL 优先完成生产验收。MySQL、MongoDB 保留契约回归，各自验证容量 |

服务拓扑见[架构评估](../ASSESSMENT.md)。新增队列、缓存层、独立进程或存储引擎前，先记录当前瓶颈、简化方案的对照结果及新增故障恢复责任。

## 2. 先确定每份状态能证明什么

| 状态 | 能证明的事实 | 不能据此推断的结果 | 恢复时的核对依据 |
| --- | --- | --- | --- |
| 发送端 Accepted | 入口消息已取得 Broker ACK，或已恢复既有受理结果 | 历史已落库、接收设备已收到 | 按发送身份核对受理记录与稳定消息映射 |
| 消费占用、已绑定 seq | 本轮处理权、已分配的会话位置 | 历史、会话视图和投递都已成功 | 重放复用原身份和已绑定序号，分别核对副作用 |
| 会话或个人最大水位 | 同步可能需要到达的上界 | 上界内消息均可读、用户仍有权限 | 结合成员资格、删除和清空边界、历史事实判断 |
| durableSeq | 已落库消息的最大序号 | 所有更小序号都已完成 | 区分未使用空号和迟到消息，验证旧游标补偿 |
| 网关直推结果、离线厂商响应 | 对应通道的处理结果 | 用户所有设备已收取或已读 | 按目标设备核对接收、补拉和已读进度 |

[发送入口](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L326)在 Broker ACK 后标记受理。[入站编排](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L411)依次发布历史事件、准备会话、推进水位并发布投递或扩散事件。历史写入异步完成，发布顺序不保证各下游完成顺序。

**重放验收**覆盖 ACK 后受理标记失败、绑定序号后发布失败、历史发布后建会话失败、投递发布后位点提交失败。每处分别测试立即重放和缓存过期后重放。按同一业务身份核对受理、历史、会话、目标设备和隔离记录。允许重复传输，禁止产生第二份可见消息或无记录地消失。关联 [P0-04](MILLION_DAU_REMEDIATION.md#p0-04) 与 [P0-06](MILLION_DAU_REMEDIATION.md#p0-06)。

## 3. 优先关闭影响用户的反例

### 3.1 有界扫描必须能继续前进

基线的[会话补建](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L515)先取 200 个候选，再过滤权限。若前 200 个持续不可访问，固定读取首页会反复跳过后面的合法单聊。

[P0-02](MILLION_DAU_REMEDIATION.md#p0-02) 回归分别放置 199、200、201 个不可访问群，再放置一个缺失视图的合法单聊。停止新消息，重复同步直到扫描完成。验证单次工作量有界、跨请求可续扫、合法视图最终出现，退群和已删除会话不被错误恢复。

### 3.2 最大落库序号与安全同步位置分开验证

历史写入（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/BlockHistoryPersistenceService.java#L81`）按批次最大序号推进水位，[历史查询](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L171)据此限制拉取上界。该限制能挡住尾部超前读取，无法单独证明中间没有迟到消息。

[P0-05](MILLION_DAU_REMEDIATION.md#p0-05) 使用两组相同的初始可见序号 101、103、104。第一组的 102 永不使用，客户端应能继续同步。第二组在客户端推进到 104 后写入 102，旧游标应能发现并补齐一次。两组均覆盖断线重连、重复补拉和删除边界。

### 3.3 群权限由一套版本规则决定

[postbook](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/group/GroupMessageSendPermissionServiceImpl.java#L88)按成员版本构造权限缓存键。[postmaster](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L845)另按群和发送人缓存允许结果 3 秒，合并命中与回源结果时取最大版本。A 在版本 10 的允许结果可能与 B 在版本 11 的结果一起标记为版本 11。源码可确认混用路径，实际权限影响取决于授权生效时点。

[P0-07](MILLION_DAU_REMEDIATION.md#p0-07) 先确定受理后、消费前发生禁言、退群或解散时的业务规则。由 postbook 统一解释版本和授权，禁止用最大版本替旧决策背书。对照关闭消费侧正授权缓存与同版本复用两种方案，记录权限结果、回源次数和入站 P99。覆盖全命中、部分命中、跨节点失效及重放。

### 3.4 超级群提示不能承担唯一发现责任

[超级群轮转提示](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/SuperGroupSeqNudgeService.java#L126)默认每轮最多 20 页，每页 200 人。10 万成员即使没有重复扫描，完整覆盖也至少需要 25 轮。这个下界不保证后续轮次一定发生。

[P0-03](MILLION_DAU_REMEDIATION.md#p0-03) 与 [P1-01](MILLION_DAU_REMEDIATION.md#p1-01) 分别验证可见水位和主动发现。只发一条消息后停发，丢弃尾部成员提示并重启提示节点，检查持续在线和重连设备能否通过同步发现消息。核对单查、批查、补拉、已读上限，并记录最长发现时间。

## 4. 减少并发控制层之间的重复责任

| 模块 | 基线行为与风险 | 收敛动作 | 验收证据 |
| --- | --- | --- | --- |
| infra-queue | [入站错误处理器](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L561)同时操作 Consumer、容器暂停和自有重试状态 | 保留安全提交、未知失败保护、死信确认。分别列明临时暂停、运维暂停、故障暂停由谁恢复，逐项验证框架能否接管 | 复用 [P0-01 故障用例](P0_01_ACCEPTANCE_REVIEW.md)对比逐分区位点、处理集合和死信身份，覆盖暂停期间重平衡和恢复后饥饿 |
| postmaster | 同一入站编排管理租约、批次位置、身份恢复和多次发布 | 保留一个编排入口。优先归并重复的位置转换、租约释放和失败定位，按独立故障点提取逻辑 | 同一输入的事件顺序、键、序号、失败下标与重放结果可对照 |
| common-core | [直推并发检查](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java#L265)与计数递增之间存在异步建连窗口，峰值可能越过检查值 | 明确软阈值或硬上限。需要硬上限时原子占用许可，明确半开探测预算，统一失败和超时释放 | 固定阈值，阻塞建连后并发提交再同时放行。记录峰值、拒绝和恢复后残留，验证断链与超时竞争只释放一次 |
| postman | [局部重投](../../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java#L473)解析错误文本决定次数，直接写回 DELIVERY。已有退避计算未接入该路径 | 使用明确的失败类型。按目标统计直推、定向重投和整批回放，分清可重试失败与离线通知条件 | 单节点故障混入健康节点，对比每目标尝试次数、健康节点 P99、重复通知和积压排空时间，另测重投发布失败 |

错误处理器简化沿用 [P2-01](MILLION_DAU_REMEDIATION.md#p2-01)，投递治理沿用 [P1-02](MILLION_DAU_REMEDIATION.md#p1-02)。行为修复与等价重构分开提交。先复现目标问题，再改变一个控制点，保留可独立回退的提交边界。

## 5. 用同口径对照决定是否保留优化

[历史压测](../BENCHMARKS.md)中，PG17 单机 1 万 TCP、500 至 2,000 条/s 阶梯的累计 ACK P99 为 100 ms，累计端到端 P99 为 14.1 s。两者衡量不同阶段。该结果支持继续定位排队，无法单独归因于某个组件，也不能外推到多机生产容量。

1. **固定输入。** 记录代码版本、有效配置、硬件、冷热状态、群规模与活跃度、设备分布、在线率、故障时间线和恢复窗口。使用同一负载回放基线与候选方案。
2. **先核账。** 分别统计请求、受理、唯一历史消息、应收设备、实时接收、补拉恢复和隔离结果。区分测试窗口内到达与停发后排空，单列不可解释差异。
3. **再比较成本。** 分档记录 ACK 与端到端 P99、队列积压、数据库写放大、Redis 操作量、CPU、内存和恢复时间。单聊、热点群、重连与慢网关分别出结果。
4. **作出取舍。** 出现漏消息、重复身份、越权或无法恢复时停止放量。两种方案均满足[验收矩阵](MILLION_DAU_REMEDIATION.md#acceptance)且性能差异落在重复运行波动范围内时，优先保留状态更少、恢复责任更清楚的实现。保留额外机制时记录它解决的故障或可重复测得的收益。

<a id="s23"></a>

## 6. S2 历史提交与 S3 消息幂等的收敛方案

**决策建议**　保留 INGRESS 异步受理。postmaster 在消费批次内提交历史，再准备会话、更新热状态和发布投递。优先统一 S3 的身份判定，随后验证 S2 的事务写入，最后删除异步历史链路。保留网关发送租约和现有消费位点保护。暂不引入新事件、补偿表、扫描任务、分布式锁或跨库事务。

**范围**　仅处理承诺历史的消息与通知。瞬时消息继续走现有投递路径，不强制产生历史身份。七服务分工、群扩散策略、客户端协议、在线重投、离线推送和通用异步写入器均不在本轮重构范围。按当前版本一次替换，基线与候选使用独立测试环境，无线上双写或新旧读路径。

### 6.1 已验证的边界

| 对象 | 验证方法与结果 | 设计结论 |
| --- | --- | --- |
| 现有入站与历史 | JDK 25 离线重跑 `IngressEventListenerTest` 14 项、`P004IngressAndHistoryIdempotencyTest` 6 项、`P005HistoryGapRecoveryTest` 3 项，23 项通过 | 作为行为基线，保留原始下标、前序完成、确定性冲突隔离与系统失败重试断言 |
| 异步缺口 | [IngressEventListener](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L437) 先发布历史，随后在第 483 行登记 pending。消费者可能先清除再被登记。用模拟状态调用 [HistoryQueryService](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L258)，已提交上界 104、残留 pending 102，查询 102–104 得到 coveredEndSeq=101、completed=false，未读库 | 直接把 publish 换成 persist 会固定触发相同顺序。写入、登记和查询必须一起改 |
| 分号 | 两个真实 `ConversationSeqAllocator` 实例使用模拟缓存，节点 A 发出 101，回拨缓存后节点 B 再次发出 101 | 节点内已见上界无法证明跨节点安全。未模拟实际 Redis 主从切换 |
| 发送指纹 | 对同一条消息只改 attributes.tag，调用 [MessageSendFingerprint](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendFingerprint.java#L32)，入口指纹变化，matchesPersistedPayload 仍返回 true | 入口、入站和落库后复核需要同一份原始业务指纹 |
| 候选事务 | JDK 25，H2 2.5.252 和远端 PostgreSQL 16.13 分别使用两个写连接、一个读连接，独立简化模型各 11 项断言通过。分离写入时高号先可见，改为会话行锁后同键重放复用原号、异键等待、未提交数据不可见、回滚同时撤销分号和历史、异正文拒绝 | 仅验证单会话调度与回滚。尚未覆盖项目适配器、多会话批次、多写者持续竞争与集群容量 |

**当前事务缺口**　[业务库](../../../../distro/postgres/schema-business.sql#L196)的 max_seq 是预留号段上界。[历史库](../../../../distro/postgres/schema-history.sql#L28)已有历史主键 (conversation_id, seq) 与映射主键 (conversation_id, sender_id, client_msg_id)。[JDBC 历史写入](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L182)在同一事务写历史、附件和映射，未包含分号。MongoMessageHistoryRepository 分步执行批写。仅等待历史写成功，无法排除早已分配的低号在高号之后提交。

### 6.2 每个阶段只决定一件事

| 阶段 | 最终判定与允许代价 |
| --- | --- |
| postoffice / MessageSendPipeline | Broker ACK 或恢复既有受理结果后返回 Accepted。保留入口并发占用、原受理结果与确定性 serverMsgId。缓存丢失后可能重复入队。入口未知的异内容冲突仍可能在受理后才被隔离 |
| postmaster / 历史提交 | 在一个历史库本地事务内确定身份、seq、原始时间、群成员版本与正文。数据库变慢会增加 INGRESS 积压。不同会话可并行，单会话批内按原始顺序分号 |
| postmaster / 提交后处理 | 会话视图、热状态及 DELIVERY 或 GROUP_FANOUT 发布在事务外完成。失败重放原 INGRESS，允许重复发布，禁止重复未读和重新扩大收件范围 |
| 同步与消费完成 | 历史已提交上界只证明写入进度。用户可读范围仍由群成员区间、删除与清空边界决定。消费位点只跨过副作用完成或已按 P0-01 可靠隔离的连续前缀 |

### 6.3 实施顺序与放行条件

以下条件按职责列出，统一在[整轮集成后](MESSAGE_CONVERGENCE_PLAN.md#6-一轮集中验证)验证。代码在同一候选版本中直接替换，验收前不切换运行环境。

**第一步，先统一 S3 身份语义。** 修改 common-core 的 MessageSendFingerprint、postmaster 的 IngressMessageFingerprint 和历史映射。以规范会话、发送人、clientMsgId 为唯一业务身份。复用已有映射主键和确定性 serverMsgId，不再增加去重表。对承诺持久化的入口逐类核对身份来源，缺失身份在受理前拒绝或由已有系统发送方稳定生成。

- 以客户端原始业务字段生成一次规范指纹，包含正文、附件引用、业务选项与 attributes。排除服务端时间、seq、状态、动态推送选择与服务端群版本。先验证各阶段能否无损重算。无法重算时在既有内部 INGRESS 信封携带原指纹并写入映射，不改客户端协议。
- 对同键同指纹恢复首次提交的消息快照，含 serverMsgId、seq、时间、群成员版本。批内同键合并并保留原始位置。同键异指纹隔离，原消息不可覆盖。正文被撤回或编辑后仍按首次指纹判定，重放不得重新投递已撤回正文。
- 发送租约处理落库前并发，历史映射处理落库后重放。区分网关发送租约与消费 inbox。保留消费完成标记以抑制重复投递，只有事务接管分号后才删除持久消息的提前绑号及恢复分支。暂不删除整套 inbox。
- 映射默认保留 90 天，Kafka 默认保留 7 天。实施前核对客户端重试、离线重发、人工重放和历史保留的实际窗口。映射不得早于仍可见的原消息或承诺重试窗口失效。超窗管理重放拒绝，不能以新的网关时间推断首次发送时间。无法识别旧请求时保留身份记录，先明确清理条件。

**放行条件**　双网关并发、ACK 后断连、缓存丢失、同键改 attributes、动态推送变化、撤回后重放及清理边界全部有断言。缓存命中与回查映射对相同输入给出一致判定。不额外调用同步 RPC。

**第二步，验证 S2 的最小存储改动。** 在现有 MessageHistoryRepository 收口批量提交。输入为携带原下标的已校验消息，输出为每项首次提交或复用的持久快照，冲突保留原下标。业务层不接触 SQL、事务连接或行锁。保留 ConversationSeqAllocator 为唯一分号入口，候选实现让它在历史事务内按本批新消息数分配。两级 AGENTS 已记录现行机制和目标实现的适用范围。

1. PostgreSQL 原型将现有会话序列表归到历史数据源，核对 min_seq、诊断查询、清理任务与配置的所有调用者。只保留一份计数，禁止从缓存或已清理的历史最大行重新起号。新会话按固定顺序插入初始行，冲突复用现有行。
2. 按会话 ID 升序锁定本批涉及的序列行，在锁内批查身份并复核。只为新身份按原序分号，批量写历史、附件、映射并更新 max_seq，在同一连接提交。回滚产生的临时号从未对外发布。锁内禁止 RPC、Redis 和等待队列 ACK。
3. 同一事务覆盖一个可原子提交的批次。跨物理库按库拆批，已提交的子批靠身份恢复，位点仍按源记录顺序完成。冲突回滚后仅重做健康前缀，按原始下标隔离坏项，后缀重放。死锁、超时及提交结果未知走系统重试。
4. 先在项目 JDBC 适配器验证，再以相同存储契约验证 MySQL 和 MongoDB。未通过的引擎阻止全局切换。若决定缩减存储支持范围，单独记录产品决策，不保留第二套历史链路。

**放行条件**　项目适配器在真实 PostgreSQL 双连接复现第 6.1 节调度，增加空会话并发首写、批内重复、反序多会话、断开提交响应、附件失败回滚、历史清理后继续发号。任何已发布高号之前均不得再插入迟到低号，包括通知、死信重放和后台写入。核对读库复制延迟，查询页与提交上界取自一致读视图。

**第三步，切换入站与同步。** 以同一次版本切换替换 IngressEventListener 的提前分号、HISTORY 发布和 pending 登记。历史命中先恢复原快照，只对新消息确定首次发送授权。锁内发现并发已提交时仍以原快照为准。重放时按原成员版本限定收件范围，再应用现行撤权、删除与退群规则。禁止用当前版本覆盖旧版本，无法证明可见时拒绝投递。批内多个版本分别计算目标，最大水位与其对应版本成对更新。

- 提交后准备会话、按 seq 单调更新水位、发布投递并等待确认，随后完成 inbox 和消费位点。命中历史时继续未完成的副作用。未读按实际未处理的可见 seq 计算，缓存缺失从历史和读点恢复。不得按重放批大小累加。
- HistoryQueryService 按提交上界、授权范围和本页实际扫描位置生成 coveredEndSeq。分页截断不得直接推进到最大值。Redis 丢失或持续在线且最后一条提示丢失时，正常同步必须可发现末条消息。无过滤回退路径同时关闭。
- 单独验证数据库提交后、建会话后、热状态更新后、投递 ACK 后、位点提交前崩溃。每处立即重放和清缓存后重放各一次。群版本 V10 提交后 V11 新成员加入，不得收到 V10 消息。对原成员重放，历史一份、有效未读一次、授权设备最终可补拉。

**第四步，删除旧机制并结束。** 在同一候选版本完成以下删除，集中验收通过后才放行。删除 HISTORY topic 及 DLT、生产者、监听器、专属编解码与配置、pending 集合及最小值查询、独立 durableSeq 缓存和 HISTORY_GAP_REPAIRED 产生与处理逻辑。保留历史仓储、提交上界、权限区间、分页扫描进度、通用控制事件和消费失败隔离。同步清理 Redis 号段实现及守卫、部署模板、指标、测试、AGENTS、ARCH 与 ASSESSMENT。以引用扫描和七项架构门禁核对删除面。

### 6.4 容量与停止条件

同环境对照当前版本与候选版本，分别跑 2,000、5,000 条上行每秒，包含单聊、500 人活跃群、单一热点会话、混合通知与数据库降速恢复。逐档记录批大小、行锁等待、事务 P99、连接池等待、INGRESS 积压与排空时间。以[原验收矩阵](MILLION_DAU_REMEDIATION.md#acceptance)核账，合法受理率 ≥ 99.99%，同地域受理 P99 ≤ 150 ms，单聊与普通群在线 P99 ≤ 500 ms、2 秒接收率 ≥ 99.9%，历史可读 P99 ≤ 2 秒，恢复后永久缺失为零。

- **通过**　正确性与容量同时达标，删除旧链路后结束 S2/S3。保留入口租约、允许重复传输与数据库反压均为已接受取舍。
- **未通过**　若行锁或积压越界，先只调整批量和事务时长并复测。仍不达标则停止切换，保留当前运行架构，单独修复已复现的 pending 竞态与指纹不一致。不得以新增补偿事件掩盖失败。
- **后续范围**　S4 只复核仍存在的可见性差异，S5 至 S7 按独立证据决定是否启动。未触发重评条件时不扩充本轮清单。

### 6.5 批量分号与批量持久化对照

**保留批量能力作为切换条件。** 当前 [ConversationSeqAllocator.allocateBatch](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java#L124) 按会话聚合，Redis 热路径每个会话一次 Lua，跨会话合并发送。当前 [JdbcMessageHistoryRepository.persistBatch](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L182) 在一次事务内按历史 100 条、映射 200 条分块。新方案不能把一批消息拆成逐条查重、逐会话等待网络返回或逐条提交。

| 对照组 | 分号 | 历史与映射 | 隔离的成本 |
| --- | --- | --- | --- |
| A | 每条一次 | 逐条写，每条提交 | 单条事务基准 |
| B | 每条一次 | 逐条写，整批提交 | A → B 只改变提交次数 |
| C | 按会话聚合并批量执行 | 逐条写，整批提交 | B → C 观察分号收益 |
| D | 每条一次 | 多行写，整批提交 | B → D 观察持久化收益 |
| E | 按会话聚合并批量执行 | 多行写，整批提交 | C → E、D → E 复核组合收益 |
| F | 会话锁内批查身份、聚合分号 | 多行写，整批提交 | E → F 量化锁与查重的合计成本，E 仅作性能参照 |
| G | Redis 预热号段，按会话流水线执行 Lua | 多行写，整批提交 | E 与 G 比较不查重的分号路径 |
| H | 与 F 相同的身份批查，再执行 G | 多行写，整批提交 | F 与 H 比较相同查重条件下的两条路径 |

首轮固定每批 100 条，比较同一会话与 100 个不同会话。前者分号更新可由 100 次降至 1 次，后者仍要更新 100 行，只可能节省往返。记录每批耗时 P99、分号与写入耗时、提交耗时、吞吐和数据核账。微基准见[性能账本](../BENCHMARKS.md#batch-write)。

**实际链路放行**　用相同输入分别运行现有 Redis 号段 + HISTORY 批写与候选 F。按每批 1、10、50、100、200、500 条记录实际成批率，覆盖 1、10、最多每条不同的会话数，分别测单写者与多写者竞争。首轮只测新消息，复测加入同键重放、附件和跨会话混合。Redis 热命中、换段与冷启动分开统计。比较从 INGRESS 取出至历史可读的全程，包含攒批等待、排队、锁等待、映射查重、提交和重试。按同一设备核账口径复核第 6.4 节。若只有满批吞吐达标而低流量等待或热点 P99 超标，禁止切换。优先沿用现有批量参数，达到目标后不增加自适应调度器。

**本轮决策**　[远端 PostgreSQL 与 Redis 批量实测](../BENCHMARKS.md#batch-write)支持继续验证 PG 本地事务。优先在现有 JDBC 仓储内对照三元组 IN 与 VALUES JOIN，复用会话锁读出的旧上界。查重输入先去重，核对大表、已存在身份和混合重放。此后再做多写者与真实消费链路对照。单连接满批结果不足以放行删除 Redis 号段或 HISTORY。

### 6.6 多写者验证后的取舍

[并发与百万行查重实测](../BENCHMARKS.md#pg-contention)支持沿用现有 INGRESS 按会话分区，令不同会话并行。同一会话继续批量提交，在历史库用有序行锁保障正确性。每批 100 条时，从 1 到 8 写者，独立会话吞吐提升约 4.1 倍，同一热点吞吐下降约 47%。拒绝以提高同一会话写并发来消化积压。接受热点局部排队，先核对真实分区和成批率，不增加应用层锁或调度器。

1. **分区**　普通群复用 groupId。验证多个发送人向同一接收人发个人通知时，是否按同一持久会话顺序消费。发现分区分散时，优先统一现有键计算。验证通知、普通消息和同版本重放均可恢复。
2. **查重**　PostgreSQL 候选沿用三元组去重与批查，优先比较 VALUES JOIN。百万行查询均值改善约 7.5%–19.2%，不承诺所有 P99 改善。无需新索引、缓存或全局计划配置。
3. **放行边界**　候选存储模型的独立实验已完成。尚未覆盖实际适配器在大表上并发写入时的重放、成批等待和 Kafka 积压。切换仍按第 6.4 节端到端标准判定。单热点小批吞吐与全系统上行目标分别核算。

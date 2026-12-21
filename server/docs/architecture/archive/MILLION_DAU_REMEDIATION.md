# CheeseIM Server 百万 DAU 整改与验收计划

> 过程记录 · 原链路整改计划与验收矩阵，集群容量仍待验收。现行设计见[架构评估](../ASSESSMENT.md)。

[责任与批次](#work) · [可靠性整改](#reliability) · [容量治理](#capacity) · [验收矩阵](#acceptance) · [故障与修复](#recovery) · [灰度与回退](#release)

| 项目 | 内容 |
| --- | --- |
| 评审基线 | 2026-12-19，Git `ca5e8e1c` |
| 状态 | [P0-01 已通过](P0_01_ACCEPTANCE_REVIEW.md)；[P0-02 专项已通过](P0_02_ACCEPTANCE_REVIEW.md)（§11，S01 阻断解除）。P0-06、P0-03、P0-04、P0-05、P0-07 全部 P0 项本地实现与回归/契约/门禁均已通过（真实集群故障演练与长压验收单独跟踪）；下一阶段按实测瓶颈推进 P1 容量治理。百万 DAU 生产验收待完成 |
| 发布前提 | 全计划均处于开发期，尚无生产版本。可直接调整内部协议、存储结构及服务契约，无需历史版本兼容、迁移、混部及降级方案。同步调整服务、SDK 和客户端，按同版本及初始化表结构验收，完整保留同版本重放、故障恢复与安全验证 |
| 主验收环境 | 七服务拆分部署，Kafka、Redis Cluster、PostgreSQL，TCP 与 WebSocket 混合接入 |
| 交付目标 | 每一条已受理消息可核账，断线与重放后可收敛，在明确的流量分布和资源预算下给出容量上限 |
| 适用范围 | PostgreSQL 作为首个完整验收组合。MySQL、MongoDB 保留契约回归，独立发布容量结论 |

**发布建议**　先关闭消息遗漏、不可见、重复身份和观测失真问题，再开展生产规格混合长压。压测通过的结论仅覆盖记录过的硬件、流量分布、故障条件和版本。单聊型产品与高活跃社区分别签收。

**证据口径**　基线上执行过 54 个已有用例和 8 个临时实验，另运行了 k6 合成汇总校验。临时实验使用真实业务代码、模拟依赖和 H2 PostgreSQL 兼容模式，验证了具体分支。62 个用例执行通过包含对异常现象的复现。下文把预期修复行为列为新回归断言。真实多机吞吐、故障概率、跨节点恢复时长均待测。

<a id="work"></a>

## 1. 整改顺序与责任边界

P0 影响消息正确性或验收可信度，关闭前暂停生产扩量。P1 影响持续容量和故障恢复，目标场景达标前不得签收对应容量。P2 降低后续改动风险，按实际收益分批实施。表中主责指代码模块，人员与排期待项目安排。

| 编号 | 主责与协作模块 | 交付物 | 依赖与完成判据 |
| --- | --- | --- | --- |
| [P0-01](#p0-01) | postmaster、infra-queue | 原始下标与安全提交规则 | 正常前序消息零跳过，隔离记录定位无误 |
| [P0-02](#p0-02) | postmaster、postbook、存储适配器 | 可重试的会话创建与故障恢复 | 已通过专项验收：首条有效序号大于 1 可建会话，S01 跨页恢复通过；生产容量另验 |
| [P0-06](#p0-06) | postoffice、common-api、common-core、perf、运维 | 一致的受理计数、链路采样与设备对账 | 紧接 02，先验证计数与设备对账，再实施 03 |
| [P0-03](#p0-03) | postbook、postmaster、infra-state | 统一可见水位，处理群升级和缓存回填 | 单查、批查、补拉和已读上限一致 |
| [P0-04](#p0-04) | common-core、postoffice、postmaster、storage-jdbc | 稳定消息身份与冲突隔离 | 重复请求不产生第二份可见消息 |
| [P0-05](#p0-05) | postmaster、postbook、存储适配器 | 历史缺口追踪、修复通知与核账 | 依赖 01、03、04，迟到消息可被旧游标发现 |
| [P0-07](#p0-07) | postbook、postmaster、postoffice、infra-state | 权限变更与分配器切换故障测试 | 验证版本边界与序号唯一性，发现违规立即阻断 |
| [P1-01](#p1-01) | postmaster、postbook | 普通群扩散预算与超级群主动发现 | 依赖 03、06、07，单一热群不拖垮单聊 |
| [P1-02](#p1-02) | postman、postbox、postoffice | 慢节点隔离、离线摘要与重试预算 | 依赖 04、06，故障后无无限重投，积压可排空 |
| [P1-03](#p1-03) | postdesk、postbook、postmaster | 有界补拉、冷未读校准与重连治理 | 依赖 03、05，重连期间正常发送可用 |
| [P1-04](#p1-04) | common-core、infra-state、storage-jdbc、运维 | 异步写入恢复、资源预算和长期清理 | 依赖 04、05、06，崩溃后能重建，清理能追平新增 |
| [P2](#p2) | 各模块 | 分离职责、收敛重复机制、划分支持等级 | 先固化行为测试，再单独提交重构 |
| [P2-01](#p2-01) | infra-queue | 简化 `IngressBatchErrorHandler` 的重试、分区暂停与恢复逻辑 | P0-01 通过后独立排期，真实 Broker 回归验证位点与恢复行为 |

### 1.1 先固定五条业务约束

1. **受理与送达分别计量。** `BROKER_ACCEPTED` 表示入口队列确认接收。历史持久化、设备收到、送达确认、已读各有独立证据。对每个受理 ID 记录当前去向，死信和待修复项不得计为成功。
2. **稳定身份贯穿重试。** 用发送者、规范会话 ID、客户端消息 ID 确认同一次业务发送。相同身份和内容复用首次结果，内容冲突明确拒绝。允许传输层重复，不允许用户看到两条业务消息。
3. **同一会话序号唯一且可有空洞。** 只通过 `ConversationSeqAllocator` 分配。缓存段预留上界、已发布位置、历史可读范围、个人可见区间、已读位置分别维护。
4. **消费位点必须有业务依据。** 每个分区提交到位置 N 前，早于 N 的可消费记录都要有已完成、已确认幂等重复、按规则忽略或已可靠隔离的证据。临时获得租约不能作为完成证明。
5. **授权与恢复同等重要。** 补拉、重放和数据修复不能扩大成员原有可见区间，不能复活撤回内容、已清空的会话或已取消的通知。

### 1.2 实施范围与决策依据

P0 按用户可见结果验收。候选方案需要单独说明触发条件。已有路径通过对应故障回归后，该项可凭证据关闭。

| 决策 | 本轮工作 | 扩大改动范围的条件 |
| --- | --- | --- |
| 直接修复 | 01 核对消费位点，02 修复首次会话创建，06 修正计数和对账，03 统一可见范围 | 同一输入在修复前暴露错误，修复后恢复预期。正常批次另核对 RPC、数据库和队列调用次数 |
| 先确定业务边界 | 04 保留并发重发与缓存丢失用例，05 保留迟到消息与合法空号对照组 | 按 1.3 确定承诺窗口和离线恢复时限。只有现有身份映射或同步路径无法满足承诺时，才评审新增持久状态、协议或恢复通道 |
| 先做故障验证 | 07 分别验证权限变化与 Redis 切主 | 若出现已撤权仍生效或序号复用，记录最小复现和受影响范围，再针对失效环节改造 |
| 按实测选型 | P1 测目标场景的首个瓶颈，P2 处理已出现的重复规则或难以验证的边界 | 性能改造提供相同工作负载下的前后对照。新增机制列出失败恢复责任、额外读写和回退成本 |

单项合并按第 6.1 节运行相关回归并记录未验证项。第 4 节用于生产容量签收。重试窗口、成员授权等规则未定时，对应保证保持待验收状态。

**实施顺序**　编号沿用原评审记录。先修复会话遗漏，再校准观测口径，后续水位、幂等和历史恢复改动共用同一套设备对账基线。

| 次序 | 工作项 | 进入下一项的条件 |
| --- | --- | --- |
| 已通过 | [P0-01 入站消费](#p0-01) | 保留重平衡、暂停恢复和死信确认回归 |
| 已通过专项 | [P0-02 会话创建与恢复](#p0-02) | 第三轮独立复验通过，S01 阻断解除；保留删除/权限边界与扫描成本回归 |
| 本地回归通过（集群待验） | [P0-06 观测与压测对账](#p0-06) | 同步与异步计数一致，空样本、错收、漏收和异常送达率都能触发失败；集群采样及对账验证单独跟踪 |
| 本地回归通过（集群待验） | [P0-03 超级群可见水位](#p0-03) | 读扩散切换、退群重入和冷缓存下，单查、批查、补拉与已读上限一致；11 模块单测/存储契约/架构门禁已通过 |
| 本地回归通过（集群待验） | [P0-04 消息身份](#p0-04) | 跨网关确定性稳定 `serverMsgId`、入站定序前按业务三元组/正文核对与历史批写确定性冲突缩批隔离已通过回归 |
| 本地回归通过（集群待验） | [P0-05 迟到历史](#p0-05) | 在途待落盘前沿与未使用空号分离、越过游标迟到补写 `HISTORY_GAP_REPAIRED` 控制事件与 `max(minSeq, deletedSeq)` 删除保护已通过回归 |
| 本地回归通过（集群演练待验） | [P0-07 权限与序号](#p0-07) | 消费侧移除独立群正授权缓存、网关同版本重查、序号分配器切主回退废弃与 `installLua` 丢锁/单调守卫已通过回归 |
| 容量与发布 | P1 按第 4 节实测瓶颈实施，再按第 6 节灰度 | 混合负载、故障恢复与长稳达标。P2 独立排期 |

### 1.3 实施前需要确定的业务规则

| 决策 | 建议主责 | 需要记录的结果 |
| --- | --- | --- |
| 重试与重放 | SDK、postoffice、postmaster、运维 | 客户端最大重发时长、服务端身份保留期、超期重放流程、重复请求的返回值 |
| 群成员可见性 | postbook、产品、SDK | 加群前历史、离群期间历史、重新加入、清空和撤回规则。逐项给出允许与禁止读取的样例 |
| 多端送达 | postman、postoffice、SDK | 每台设备是否在应收集合、发送端回显是否计入、离线设备追赶的完成条件 |
| 消息受理后的拒绝 | postmaster、SDK、产品 | 对异步权限拒绝、内容冲突和无法恢复的持久化失败，明确用户如何得知终态与是否可重发 |
| 容量签收 | 业务与运维 | 选定 A、B、C 和高在线档，明确是否同时施压、资源上限、可用区故障范围与恢复时限 |

<a id="reliability"></a>

## 2. P0 可靠性与观测整改

<a id="p0-01"></a>

### P0-01　防止批量消费跳过正常消息

**基线故障（ca5e8e1c）。** [入站监听器](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) 在跨批指纹冲突时上报去重后的位置，且未执行正常前序。[Kafka 适配器](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java) 只能还原反序列化过滤造成的位置变化。下表记录修复前观察。

| 输入 | 基线观察 | 修复后必须成立 |
| --- | --- | --- |
| 同分区 offset 10、11、12 对应 A、B、C，B 与收件箱旧指纹冲突 | 业务侧报告下标 1，A 发布次数为 0。相同异常输入项目错误处理器时，模拟消费者提交 11、定位 12、提交 12，仅 B 入死信 | A 完成后才允许越过 10。只有 B 被隔离，C 最终正常执行 |
| A、A、B，前两条身份和内容相同 | B 原始下标 2，报告下标 1 | 失败指向原始 B。A 两条记录共享成功结果 |
| 旧回执、正常消息、反序列化失败、冲突记录混合 | 多次过滤会改变位置，组合行为待测 | 每层能还原原始位置，按分区核对提交范围 |

**实施。**

1. 从监听器入口保留原始下标及相同身份的所有出现位置。业务代码只持有原始业务批次位置，Kafka 的 topic、partition、offset 和反序列化映射仍归队列适配器。
2. 将校验失败、收件箱冲突、权限拒绝统一到同一失败出口。先释放本轮持有且未完成的租约，处理原始前序，前序全部成功后再报告确定性单条失败。前序自身失败时优先报告更早的失败。避免递归切批反复执行。
3. 下标越界、映射缺失、提交结果不确定时禁止猜测位置或简单截断下标。进入可重试路径，禁止未处理正常记录随整批进入死信。区分系统级故障和确定性坏消息，重试耗尽时暂停受影响消费并告警。
4. 把死信发布确认作为隔离完成的前提。覆盖死信写入失败、进程中断和分区再均衡。网络超时导致重复递交时按稳定身份核账。

**独立验收。** [第三轮修复与回归](P0_01_ACCEPTANCE_REVIEW.md)已通过。 分层保留以下证据，明确业务监听器、消费者和 Broker 各自使用的真实实现或替身。

| 范围 | 输入与故障 | 必须观察到的结果 |
| --- | --- | --- |
| 业务处理 | A、A、B、C，B 与旧指纹冲突。另测 A 发布失败和更早的权限拒绝 | 正常时 A 产生一份有效历史和投递并完成 inbox，失败下标为 2。A 发布失败时保留重放能力。更早的确定性拒绝优先，C 未被提前完成 |
| 监听容器 | 旧回执、反序列化失败、越界下标、无索引异常、跨分区混批 | 按原始记录核对 DLT 身份。位置不明时保护未完成前序，重试耗尽可从暂停状态恢复。其他主题和单条消费的兼容性有回归覆盖 |
| 隔离 Kafka | 同分区 A=10、B=11、C=12，B 隔离写入失败。恢复后用同组新消费者继续 | 提交值表示下一条待读位置。A 未完成时至多为 10，B 未可靠隔离时至多为 11。恢复后仅 B 被隔离，C 成功后最终到 13。实测偏移量不同则按相对位置核算 |

从 Broker 读取消费组位点，保存故障前、故障中、恢复后三次观测。模拟消费者的 commit 调用仅证明容器行为。暂停恢复、容器重启、进程中断、分区再均衡分别记录。若分层测试未串联真实业务与 Broker，注明覆盖边界。

**止损。** 任一分区出现无处理依据的提交立即暂停该消费组的扩量，保留原始 offset 区间。已跳过的 A 可能不在死信中，必须另查原始入口记录与历史映射差集。

<a id="p0-02"></a>

### P0-02　首条有效序号大于 1 时仍创建会话

**状态：已通过专项验收。** [第三轮独立复验](P0_02_ACCEPTANCE_REVIEW.md) §11 解除 S01 阻断，[实施摘要](P0_02_IMPLEMENTATION.md) §13 记录最终方案。下一项为 P0-06，随后依次 03、04、05、07；本轮未启动后续项。

**历史与最终方案。** 基线 seq=2 漏建已在第二轮修复；第二轮复验另发现前 200 个无权限群使合法尾项持续饥饿。第三轮采用原始 `(user_id, conversation_id)` keyset，替代 §10 的动态优先级/反连接提案；每请求最多两页、400 原始项、200 补建候选，过滤项推进，持久检查点回绕。各页视图/版本事务先提交，批处理成功后至多一次独立 CAS；权限在事务前检查，事务内仅复核删除/清空水位。过期 CAS 不覆盖新进度，故障重放依靠条件插入；CAS 不提供业务互斥或成员权限串行化。

**证据与成本。** 七模块独立复验 488 项全通过、无跳过，含隔离 PG17 实际适配器分页/并发 CAS/回滚；业务内存仿真、MySQL H2 TCK 与 Mongo mock 的证据不能外推真实跨引擎故障。PG 10,000 点原始页首部/深部索引 seek 已验证；全有视图完整轮转仍约需 26 次同步、51 次页查询、50 次存在性批查、至多 26 次 CAS（算法计数）。持续同步、已有可证明事实及最终存储成功是恢复前提；持久与热状态同时缺失、并发退群、真实 MySQL/Mongo 故障和生产容量边界保留，详见报告 §11。

**实施。**

1. 把“需要维护会话视图”与“分到了 1”分开。历史入队确认后，复用 postbook 的建会话能力，按参与者与规范会话 ID 合并同批请求。对比首次、已存在、单侧缺失三组调用次数。热会话避免逐消息远程查存在，网关发送同步链路不新增 RPC。
2. 在 postbook 本地事务内执行条件插入，仅对真正新增的成员视图写入一次版本变更，提交后再失效缓存。检查 JDBC、MySQL 与 Mongo 对插入结果和唯一冲突的返回语义。部分成员已存在时只补缺失侧。
3. 若建会话异步化，原消息完成前必须已有可重放的创建责任记录。临时失败重试同一身份。禁止用一次性线程池任务替代。普通群按有效成员快照维护视图，超级群保持读扩散。
4. 用当前版本注入进程中断、删除后 Redis 失效失败和并发重放。验证新消息能恢复应有视图，删除前的旧消息不能复活视图。

**验收与回退。** 逐一在分配后、绑定前后、历史确认后、建会话事务提交前后中断。验收首个有效 seq 为 2、101、双方同时首发、单侧已存在、重复回放、清空后重放。双方可发现同一消息，每个新增视图只有一次插入版本，原有草稿、置顶、免打扰与清空边界不变。异常时暂停补偿任务，按修复批次核对已创建记录，禁止批量删除用户后续已使用的会话。

<a id="p0-06"></a>

### P0-06　修正受理率、端到端延迟与压测对账

内部队列接收时间贯穿、时间缺失检测及指纹隔离已有本地回归用例；实际多实例在线样本和设备对账待集群验证。

**状态：首批实施中。** 请求最终计量、首次受理计数、网关在线延迟样本分类、WS 设备集合核账、TCP 设备会话水位及监控规则已纳入本轮实现。本地回归覆盖同步与异步请求计数、样本缺失与时钟倒退、消息身份集合差、跨会话水位和 ACK 请求响应关联。Kafka、Redis Cluster、PostgreSQL 集群实测与有效时间戳贯穿各队列和网关直推仍待验证。

| 基线证据 | 改动 | 反例与通过条件 |
| --- | --- | --- |
| [MessageSendPipeline 第 109 行](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L109) 的同步入口记录结果，异步入口两次成功计数仍为 0，同一注册表同步发送一次变为 1 | 把同步、异步、立即返回、准备阶段异常、回调拒绝、发布异常统一到一次最终计量。分开请求尝试与首次业务受理 | 两次异步成功加一次同步成功的请求计数为 3。重试复用结果不增加首次受理数，拒绝与超时独立计量 |
| [ProtoMessageMapper 第 28 行](../../../common/common-api/src/main/java/com/cheeseocean/im/common/api/protocol/ProtoMessageMapper.java#L28) 往返后 gatewayRecvAtMs 从正数变为 0，[OnlineDispatcherImpl 第 125 行](../../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/api/OnlineDispatcherImpl.java#L125) 跳过样本 | 使用内部 queue.proto 的 ProtoQueueMessage 封装消息与 gateway_recv_at_ms，供 INGRESS、DELIVERY 使用，HISTORY 通过 ProtoQueueHistoryEvent 嵌套传递。GROUP_FANOUT 保留 JSON 字段，网关直推使用已有字段。保留原始时间，不用重试时间覆盖，排除指纹漂移 | 覆盖单聊、普通群、多端、重投和同版本多实例。样本缺失、时间倒退与成功耗时分开计量。无有效样本时不能展示达标 |
| [WS 负载器](../../../perf/k6/ws-im.js#L145) 把唯一收到的消息计入同一计数，[汇总脚本](../../../perf/k6/verify-summary.mjs#L13) 对合成 150% 送达率仍返回成功 | 按服务端 ID、应收用户、预期设备做集合差。对端、自身同步、回显和重复拆开。单聊单设备、多人群、多端分别计算分母 | 单聊单设备受理 100、收到 150 必须失败。收错人但总数相等、漏一条同时多一条、零样本、重复 ACK 也必须失败 |
| [TCP 负载器](../../../perf/tcp-loadgen/runner.go#L576) 使用连接级最大序号 | 将确认进度按设备和会话维护，分开收到、发送回执与服务端处理回执 | 会话 A 收到 100 后，会话 B 收到 1 仍正常确认。乱序不能掩盖缺失，也不能用已发 ACK 冒充已处理 |

**首批交付。** 修正进入发送管线的请求计数、首次业务受理计数、空样本判定和压测租户的设备集合对账。WS 采集设备级明细，通过汇总及身份核账验证；TCP 固定单聊设备对在排空后核账，并检查各设备会话已发回执和处理回执水位。两种压测入口及复跑命令见 [压测验证手册](../../../perf/README.md)。逐条设备明细限定在隔离测试中。后续仍需验证原始时间字段贯穿队列、重投和网关直推的真实采样覆盖。

**采样协议。** 网关受理耗时从接收合法请求到返回入队确认。服务端近似延迟截止网关写出，真实在线延迟截止预期接收设备解码成功。历史可拉耗时从受理到授权查询首次可取。跨机时间先校准，记录时钟偏差。按场景报告应有、实有、缺失、失败、超时和分位数。生产指标仅使用有限维度，业务 ID 留在隔离对账明细内，禁止记录令牌和正文。

**可复跑的旧版反例。** 在 `server/` 下执行以下命令，旧版输出 `deliveryRatio = 1.5` 且退出码为 0。新版验证器拒绝缺少设备明细的输入。含完整设备明细的异常及合法对照组运行命令见 [压测验证手册](../../../perf/README.md)。

```bash
fixture_dir=$(mktemp -d)
cat > "$fixture_dir/summary.json" <<'JSON'
{"metrics":{"im_chat_sent":{"count":100},"im_broker_accepted":{"count":100},"im_received_unique":{"count":150},"im_received_duplicate":{"count":0},"im_delivery_ack_sent":{"count":150}}}
JSON
node perf/k6/verify-summary.mjs "$fixture_dir/summary.json"
```

**上线顺序。** 按统一口径核账，更新 [Recording Rules](../../../../distro/prometheus/cheeseim-recording-rules.yml) 与 [告警规则](../../../../distro/prometheus/cheeseim-alert-rules.yml) 的数据源和无样本告警，同步验收看板。指标异常时保留原始测量，暂停使用异常指标放行，修正后重新验收。

<a id="p0-03"></a>

### P0-03　统一超级群可见水位、单查与批查

**状态：本地实现与回归已通过，待集群实测。** 已删除旧 `ConversationSeqResolver`，由 [ConversationVisibilityResolver](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationVisibilityResolver.java) 统一承接单查、批查、补拉、已读与送达可见水位解析（单查直接委托批查），全面移除读取路径对 `ConversationSequenceRepository.getMaxSeq` 预留号段上界的回退；新增 `conv:pubState:<convId>` 与超级群同槽 `advanceReadSeqOnly`；历史表新增 `membership_version` 并由 `HistoryQueryService` / JDBC / Mongo 统一应用 `minSeq` 与多区间 `visibleVersionRanges` 过滤（缺开放 epoch 时 fail-closed），同时放行无持久化 `UserConversation` 行的活跃超级群成员。

**证据。** [GroupMembershipCommandServiceImpl 第 452 行](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/group/GroupMembershipCommandServiceImpl.java#L452) 在超过普通群人数阈值时升级群类型。[IngressEventListener 第 679 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L679) 对超级群发送提示后跳过逐成员写入。ConversationSeqResolver 第 29 行（原 `server/services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSeqResolver.java#L29`） 和 [ConversationSyncServiceImpl 第 332 行](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java#L332) 在缓存缺失时的数据源优先级不同。[RedisConversationStateStore 第 116 行](../../../infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/conversation/RedisConversationStateStore.java#L116) 的未读回填也可留下旧个人水位。

| 前置状态 | 当前行为 | 回归要求 |
| --- | --- | --- |
| 持续在群，个人缓存 100，群已发布并落库至 101 | 单查与批查都为 100，拉取 101 返回空、结束于 100、完成为真，未查询历史 | 两条查询均可发现 101，补拉返回 101 |
| 个人缓存缺失，个人库 100，群缓存 101 | 单查 100，批查 101 | 同一授权快照下结果一致 |
| 个人与群热状态缺失，序列库只预留到 500 | 查询直接返回 500 | 不能将预留上界当作已发布或已落库位置 |
| 已发布 101，历史仅可读到 100 | 存在空页提前结束风险 | 返回未完成，保留下一次读取 101 的能力 |

**实施。**

1. 提取统一的可见区间计算逻辑，同时供单查、批查、补拉、已读和送达上限校验复用。按群类型、成员版本和个人清空边界解析。权限判定先于消息进度合并，不能简单对所有来源取最大值。
2. 普通群与单聊维持个人可见范围。超级群对有效成员读取群级发布进度，再应用成员可见区间。退群重入应保留多个有效区间，不能跨过离群期。授权或版本无法确认时拒绝越界读取。
3. 独立区分已发布和已可读进度。发布进度缓存丢失时，从可信持久化记录或历史范围恢复可证明的位置，恢复中的空结果不能宣告已读完。读取路径不得用号段预留上界补值。
4. 先用现有群类型、成员有效期、清空边界和历史位置重放升级前后的消息，检查同一成员退出后重入的可见范围。仅在这些数据无法判断归属时，才评审新增策略版本与生效位置。旧个人缓存和迟到的未读回填均不得截断群进度。
5. 使用当前版本按固定反例和独立预期核对可见区间、完成标志、空页和历史命中情况。对相同输入分别走单查与批查，差异按原因分类。只读核账不得改变用户状态。

**验收与回退。** 覆盖 499、500、501 人，升级前后各发送两条消息，成员中途加入、退出与重新加入，清空后冷启动，旧提示迟到，缓存失效与恢复。越权可见数为 0，历史追平后合法消息全部可发现。异常时冻结策略切换，保留版本与游标，按已核实的可见范围读取。修正后重新核对已升级群的完整可见区间。

<a id="p0-04"></a>

### P0-04　跨越缓存过期与重放窗口保持稳定消息身份

**状态：本地实现与回归已通过，待集群实测。** 已在 [MessageSendFingerprint](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendFingerprint.java) 与 [MessageSendPipeline](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java) 落地基于规范三元组 `(senderId, canonicalConversationId, clientMsgId)` 的确定性 `serverMsgId`（零新增同步 Dubbo RPC，并修正通知型私聊 canonical 会话计算）；IngressMessageFingerprint（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressMessageFingerprint.java`） 排除 `sendTime`/`createTime`/`status`/`seq` 与动态 `needOfflinePush` 消除重放误报冲突；[IngressEventListener](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) 将 `mongo-mapping-skip-window-ms` 默认收敛为 `0`，在定序前按 `serverMsgId` 与业务三元组批量回查已落盘映射并核对正文（一致复原原 ID/时间/seq，异内容按 P0-01 精准隔离）；新增领域异常 [HistoryIdentityConflictException](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/history/HistoryIdentityConflictException.java)，由 HistoryEventListener（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/HistoryEventListener.java`） 在批写冲突回滚后按原始下标缩批隔离坏事件而不连坐健康前序，瞬态数据库错误保持可重试。

**证据。** [集群配置](../../../infra/config/src/main/resources/profiles/cluster.yml#L86)中发送与入站收件箱默认均为 900 秒，设备投递去重 120 秒。[Kafka 配置](../../../infra/config/src/main/resources/shared/kafka-topics.yml#L16)默认保留 7 天，[JdbcStorageRetentionCleaner 第 18 行](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/business/JdbcStorageRetentionCleaner.java#L18) 的 ID 映射窗口为 90 天。拆分网关未装配历史仓储时，[MessageSendPipeline 第 370 行](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L370) 跳过持久映射恢复。模拟同一业务请求两次收件箱未命中，两次均受理且返回不同服务端 ID。[JdbcMessageHistoryRepository 第 359 行](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L359) 对映射冲突抛错，事务回滚可影响同批正常消息。

**建议设计与决策点。**

| 边界 | 处理规则 |
| --- | --- |
| 同身份同内容 | 首次受理结果不可变。并发请求复用结果或返回明确的处理中状态，重试不得产生新的可见身份 |
| 同身份异内容 | 按规范化业务字段与首次指纹判冲突。区分消息内容、网关时间戳、重试属性和动态策略结果，禁止重放覆盖首次正文 |
| 缓存过期、重启或切主 | 仍需恢复原服务端 ID 和已绑定 seq。仅延长 Redis TTL 无法覆盖主动淘汰和故障丢失 |
| Broker 确认后网关未回包 | 客户端重试沿用原请求身份，收件箱可恢复。不得因回包失败撤销已受理的队列事实 |
| 管理重放 | 保留原业务身份与原始内容指纹。运维 operationId 独立记录，不能生成第二条用户消息 |

1. 先明确客户端最大重试期限、离线重发期限和可运维重放期限。持久身份保留期覆盖三者最大值及恢复余量。超期重放需显式判定，不能默认生成新消息。
2. 先验证现有收件箱与历史映射在双网关并发、首次回包丢失、落库前缓存过期时的覆盖范围。若仍出现第二个身份，再评审下列方案。若 ACK 必须从首次受理就返回同一 ID，优先验证跨节点可重复生成的服务端 ID 方案，并保留持久内容冲突检查。若只由 postmaster 建立唯一身份，必须解决首次 ACK 与去重后 ID 不一致的问题，不能把第二个 ID 静默丢弃。选型前验证并发首发与身份碰撞处理。
3. 在入站分配新 seq 和发布投递之前，按业务身份批量判定首次、重复、冲突。已有历史映射只能证明已落库记录。尚未落库的并发消息也要有唯一占用与恢复依据。禁止给 `MessageSendPipeline` 或 `MessageSender` 额外串入同步 Dubbo 查询。
4. 历史写入遇到确定性唯一冲突时，回滚失败事务后缩小批次定位冲突事件，正常项保持幂等写入。数据库超时、连接耗尽和死锁不得归类为坏消息。一个历史事件含多条消息时，保留事件内的消息位置与源记录关系，按 P0-01 的提交规则处理。
5. 以首次受理返回的 ID 核对同版本的重试、重启与死信重放结果。

**验收。** 用可控时钟覆盖 899 秒、901 秒、跨日、接近 7 天和约定保留边界，分别测试并发双网关重试、发布成功后失联、Redis 丢键、历史积压与死信重放。对同身份同内容，断言一个稳定 ID、一个 seq、一份可见历史、一次有效未读增量。异内容冲突不污染原记录，同批正常消息可恢复。

<a id="p0-05"></a>

### P0-05　区分未使用空号与迟到历史，补齐旧游标

**状态：本地实现与回归已通过，待集群实测。** 通过 `conv:pendingHistory:<convId>`（单 key ZSET Lua）仅追踪已提交至 `HISTORY` 队列的承诺 seq，保留 `ConversationSeqAllocator` 唯一分配路径与未使用空号跨越能力；[HistoryQueryService](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java) 结合 `durableSeq` 与 `minPendingHistorySeq - 1` 钳制安全拉取上界并在存在更小在途消息时返回 `completed=false`；BlockHistoryPersistenceService（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/BlockHistoryPersistenceService.java`） 在落盘后移除 pending 项并检测 `seq < priorDurableSeq` 的越游标迟到补写，幂等写入 `ControlEventTypeEnum.HISTORY_GAP_REPAIRED`（经既有 `/control-events` 游标同步，不改 `message_protocol.proto`、不发重复响铃推送）并失效非发送方热未读；[ConversationVisibilityResolver](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationVisibilityResolver.java) 与 [ConversationPermissionServiceImpl](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/permission/ConversationPermissionServiceImpl.java) 统一按 `max(minSeq, deletedSeq)` 拦截删除/清空后的迟到内容复活。

**证据。** BlockHistoryPersistenceService 第 57 行（原 `server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/BlockHistoryPersistenceService.java#L57`） 按已持久化的最大序号更新 durableSeq。[JdbcMessageHistoryRepository 第 400 行](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L400) 在未超过分页限制时将查询终点视为已覆盖。H2 实验写入 101、103 后查询得到两条、覆盖至 103、完成为真。补写 102 后从 104 继续得到零条，重读旧范围才得到三条。该实验验证迟到条件下的游标行为，触发条件包括隔离后重放或乱序修复。

**实施。**

1. 保留序号分配空洞。仅对有稳定消息身份、已分配且承诺持久化的消息追踪历史责任。禁止按整数逐号补洞，也禁止把最大落库序号当作所有承诺消息都已落库的证明。
2. 短暂积压时，[HistoryQueryService 第 172 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L172) 对受影响范围返回最后能证明已覆盖的位置与未完成标志。若无法判断完整性，保留可重试游标。对已知未分配或明确废弃的空号正常跨越。
3. 对已越过旧游标的修复，先实测现有会话增量和 SDK 补拉能否让离线设备在约定时间内找回 102。若用户仍漏收，优先复用已有控制事件传递可幂等消费的重读范围。仅当现有协议无法表达离线追赶时才评审扩展。
4. 补写正文后重新应用撤回覆盖与权限边界，失效受影响成员的未读缓存。按服务端 ID 去重，禁止重复响铃或重发已读消息的离线通知。保留原事件、落库和修复结果关联。
5. 定期按会话与时间窗核对已受理、应持久化、已落库、已明确拒绝、尚待修复集合。持久化承诺未消除前不得将死信计作已恢复。

**验收与回退。** 固定 101、103、迟到 102 的顺序，覆盖普通分页、游标已越过、设备离线、重复修复、先撤回后补写、无成员权限。合法设备最终恰好看到应见内容。对 102 确实从未分配的对照组，读取可以完成。故障时暂停修复通知的扩散，保留待修复记录，切回保守游标并限制补拉速率。

<a id="p0-07"></a>

### P0-07　验证成员权限版本与 Redis 切换安全性

**状态：本地实现与回归已通过，待集群切主故障演练。** 已移除 [IngressEventListener](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) 中未受失效通知控制的独立 3 秒 `groupPermissionCache` 及跨版本 `Math.max` 合并（每批同群聚合后直接走 `postbook` 权威版本化缓存）；[LocalMessageSendService](../../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/send/LocalMessageSendService.java) 网关短 TTL 代理在检测到版本不一致时作废旧缓存并整组重查，消除跨版本混用；[ConversationSeqAllocator](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) 保留唯一分配路径并新增进程内单调高水位围栏，检测到 Redis 异步切主 `CURR` 回退时调用 RedisConversationSeqCacheStore（原 `server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/sequence/RedisConversationSeqCacheStore.java`） 的 `discardUntrustedSegment`（按 `LAST <= maxLast` 单 key Lua 围栏删除）强制回源持久化真相源重扩；同时加固 `installLua()` 在 `EXISTS == 0` 丢锁或 `CURR/LAST` 回退时一律返回冲突（`ConversationSeqLockLostException`），禁止盲写陈旧号段。真实多节点 Redis Sentinel/Cluster 切主与并发压测演练待集群环境执行。

**权限。** [LocalMessageSendService 第 299 行](../../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/send/LocalMessageSendService.java#L299) 缓存允许决策，[IngressEventListener 第 879 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L879) 还有独立群权限缓存。同发送者短间隔第二条消息已复现复用旧成员版本，尚未证明实际越权。以权限变更提交点为边界，明确发送资格和接收成员快照的生效规则。群类型、版本、成员资格与禁言状态必须来自一致快照。混合版本批次按版本拆分或整组重新校验。退群、踢人、拉黑、封禁的失效通知要能覆盖网关与编排端。版本不明时不得复用旧允许结果。热缓存、失效通知丢失及并发多发送者三种场景都要验证。

**序号。** [ConversationSeqAllocator 第 216 行](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java#L216) 从仓储预留号段，RedisConversationSeqCacheStore 第 238 行（原 `server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/sequence/RedisConversationSeqCacheStore.java#L238`） 在缓存段内推进。缓存完全丢失与切主后恢复旧 CURR 是两个不同故障。隔离环境分别注入全丢键、旧段回退、锁过期、旧节点恢复、并发扩段，核对同一会话中不同消息不得取得同一序号。若旧段可能被重用，在现有分配器内部引入可验证的代际隔离或废弃不可信尾段。禁止新增第二条序号分配路径。

**验收与止损。** 验收记录要包含权限变更前后版本、发送者和收件集合、已分配范围、可见消息以及切换时序。出现已撤权限仍生效、越权收取、序号重用或回退时，立即隔离受影响群或分片，暂停向其签发新序号，保留原始证据并核实最高已对外发布位置。不能用清空全部缓存或手工调低上界恢复。

<a id="capacity"></a>

## 3. P1 容量治理与 P2 工程改造

<a id="p1-01"></a>

### P1-01　控制普通群写放大，保证超级群尾部成员可发现

**状态：本地收敛与发现测试已落地，待集群压测验证阈值。** [SuperGroupSeqNudgeService](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/SuperGroupSeqNudgeService.java) 改为按群合并最新 `(maxSeq, membershipVersion)` 并经受控调度器按节流窗自动续跑余页（单条消息后静默亦可逐步覆盖全部尾部在线成员，节流窗内新序号不再被静默丢弃），同时通过 [P101SuperGroupTailDiscoveryTest](../../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P101SuperGroupTailDiscoveryTest.java) 验证 10 万成员超级群提示全丢且节点重启后尾部授权成员仍可通过全量水位同步发现并拉取；[MessageProducer](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/sender/MessageProducer.java) 与 [ImMetrics](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/metrics/ImMetrics.java) 新增低基数写放大计量 `cheeseim.group.fanout.records` / `cheeseim.group.fanout.bytes`，为后续实测复核 500 人阈值与热群单聊延迟影响提供基线。

**成本基线。** [MessageProducer 第 123 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/sender/MessageProducer.java#L123) 对模板消息和成员做双重循环。模拟队列实验输入 50 条各含 1 KiB 正文的消息、500 名成员，得到 25,000 条投递记录、26,485,500 字节 Protobuf 负载和 25 次批发送。该数值是编码结果，不含压缩、协议帧和物理副本。[KafkaQueueAdapter 第 149 行](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/KafkaQueueAdapter.java#L149) 在每批等待 Broker 确认。若每批等待 5 ms，25 批累计约 125 ms，实际延迟需分段打点。

**实施顺序。**

1. 记录每批消息数、不同群数、成员页大小、实际生成字节、等待确认耗时、每条消息对应的 Redis 操作数和数据库更新行数。按群规模区间统计，单独记录最热分区与单聊 P99。
2. 对 [IngressEventListener 第 879 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L879) 中未命中的权限查询，先测冷群数与串行耗时。若串行查询拖慢入口，再试验按群批查，限制并发并遵守 P0-07 的快照约束。号段未命中同样统计逐会话等待，不另建分配器。
3. 按目标人数与编码字节限制单个群占用的工作量，为单聊保留处理份额。受理前可明确限流，受理后必须可靠排队或产生可恢复的失败记录。禁止用丢正文换取低延迟。
4. 保留小群逐成员投递。先拆分编码 CPU、Broker 字节、确认等待和网关排队时间。只有正文重复编码或传输成为瓶颈时才试验按网关共享正文。若瓶颈在成员状态写入，单独试验进度合并。若主要耗时来自慢网关，优先验证 P1-02。压测对比每百万条入口消息的总字节、CPU、未读更新数和故障重放量。策略切换需有版本、生效序号和滞回条件，确保边界消息只有一条权威处理路径。
5. [SuperGroupSeqNudgeService 第 111 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/SuperGroupSeqNudgeService.java#L111) 按来消息触发，默认每轮最多 20 页、每页 200 人。万人群只发一条时最多提示 4,000 个目标，后续可能没有新触发。消息发布进度须能被会话增量或主动查询发现。按版本合并待提示的最高序号，必要时续跑余页，限制扫描和并发。提示失败不得影响历史可读。

**验收。** 固定测试 A 为单一 500 人群连续发送并叠加单聊，测试 B 为万人群只发一条后静默。分别注入成员变更、扇出发布一半后重启、提示队列饱和。单聊达到第 4 节目标，正常成员的应收集合完整，离线设备下次同步可发现，发送者不增加自身未读。优化无收益或出现错收时，按策略版本停止新群切换，旧任务按原版本排空。

<a id="p1-02"></a>

### P1-02　隔离慢网关、约束重投与离线通知

**状态：本地并发、重试与抑制收敛已通过，待集群慢网关压测验证。** [NettyGatewayPushTransport](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java) 在发起异步建连前即通过 CAS 原子预占单节点在途许可，并以单次释放守卫消除超时/断连竞态下的许可泄漏与冷建连突增超发，同时取消小上限静默抬升至 64；新增类型化 [GatewayPushFailureReason](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/GatewayPushFailureReason.java) 注入 [GatewayPushResult](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/GatewayPushResult.java)，[DeliveryEventListener](../../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java) 彻底移除 `endsWith(":circuit_open")` 等字符串解析分支，统一按类型化失败原因、最大次数、10s 累计重投时限与 50~400ms 有界退避执行定向重投或离线兜底，并对多端部分成功/失败记录 `cheeseim.delivery.retry{action=partial_node_gap}`；[OfflinePushEventListener](../../../services/postbox/src/main/java/com/cheeseocean/im/postbox/listener/OfflinePushEventListener.java) 新增批内 `(serverMsgId, userId)` 去重避免同批重复事件并发抢占租约触发 `IN_FLIGHT` 误杀整批，并补齐 `batch_dedup` / `online_suppressed` 指标；[OfflinePushServiceImpl](../../../services/postbox/src/main/java/com/cheeseocean/im/postbox/service/impl/OfflinePushServiceImpl.java) 的按厂商舱壁隔离与失败归还日配额已通过反例回归。慢网关 500ms 延迟与真实厂商配额压测待集群环境验证。

| 环节 | 风险与改法 | 验证与回退 |
| --- | --- | --- |
| 在线路由 | [DeliveryEventListener 第 245 行](../../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java#L245) 先按节点发起请求，再等待结果。限制单节点在途数、等待时间和待发字节。保留按 gatewayNode 直推及既有降级路径 | 一个网关延迟 500 ms 或持续不可写时，对照健康节点 P99、超时和消费积压。回退时先停止新增并发，再排空已发送请求 |
| 定向重投 | [DeliveryEventListener 第 466 行](../../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java#L466) 将失败项重新追加，后续消息可能先到。明确可重试原因、次数、累计时限、退避与最终去向。重投沿用消息身份和业务分区键 | 强制 seq 10 首次失败、11 成功、10 重试成功。接收端最终无遗漏、重复展示和未读翻倍。不得假定同分区键自动恢复原顺序 |
| 多端 | 记录每台设备的结果，区分“任一设备成功”和“所有预期设备完成同步”。一台成功不得覆盖另一台缺口的恢复责任 | 双设备分别在线、慢写、断线重连，按设备对账。已送达设备不因其他设备失败重复提醒 |
| 离线推送 | [OfflinePushEventListener 第 117 行](../../../services/postbox/src/main/java/com/cheeseocean/im/postbox/listener/OfflinePushEventListener.java#L117) 复查路由，[OfflinePushServiceImpl 第 282 行](../../../services/postbox/src/main/java/com/cheeseocean/im/postbox/service/impl/OfflinePushServiceImpl.java#L282) 按厂商限并发。普通群可按用户与会话合并通知，单聊和提及独立预算。发出前复核已读、撤回、静音及上线状态 | 使用模拟厂商注入超时、配额拒绝和迟到成功。分别计量候选、策略抑制、实际请求、厂商接受、设备到达。停用合并前核对待发摘要，避免重复通知 |

**容量换算。** 若每秒 116,667 条投递中有 80% 无在线路由且开启通知，每秒约 93,333 条离线候选。按[单厂商每实例 64 个许可](../../../infra/config/src/main/resources/modules/postbox.yml#L17)、4 个副本、平均占用 200 ms 计算，单厂商理想上界约 1,280 次调用/秒。必须实测候选转设备请求的比例、厂商分布和实际配额，不可将两个速率直接相减作为积压量。

<a id="p1-03"></a>

### P1-03　限制重连时的补拉与未读重算

**状态：本地分页、字节预算、批量未读聚合与冷校准治理已通过，待真实 PostgreSQL 执行计划与重连风暴压测验证。** [ConversationFacade](../../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/facade/ConversationFacade.java) 消除显式 `conversationIds > 200` 与 `pullMessages > 50` 区间的静默截断（超限显式拒收或透传标记 `completed=false`），同时新增可向后兼容的游标分页接口 `/max-seqs/page` 与 `/read-snapshots/page`（全会话按活跃时间降序优先恢复，显式 ID 保留调用方优先级）；[ConversationSyncServiceImpl](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java) 与 [HistoryQueryService](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java) 在 50 会话 / 500 条基础上补充 2 MiB 单次响应总字节预算与 `cheeseim.sync.pull` 指标；[JdbcMessageHistoryRepository](../../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java) 实现 `countUnreadMessagesBatch` 单次范围集合聚合 SQL 替代逐会话串行查询；[ConversationReadSnapshot](../../../common/common-api/src/main/java/com/cheeseocean/im/common/api/dto/conversation/ConversationReadSnapshot.java) 新增 `unreadPendingCalibration` 显式标记超 20 冷会话预算或扫描期间发生清空/群版本漂移的待校准快照，拒绝脏写热缓存。SDK 接入分页端点、真实 PostgreSQL 执行计划与重连风暴压测待后续专项验收。

**入口。** [ConversationFacade 第 181 行](../../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/facade/ConversationFacade.java#L181) 对显式 ID 列表取前 200 个，省略列表可进入 [ConversationSyncServiceImpl 第 436 行](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java#L436) 的全会话分支。[HistoryQueryService 第 126 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L126) 在一次 RPC 内逐会话查询。若每秒恢复 1,200 台设备，每台拉取 20 个有效会话，未触及总条数上限时仅历史范围查询就可能达到每秒 24,000 次。

1. 先恢复当前会话和近期活跃会话，其余分页推进。显式和省略 ID 两种请求都需要可继续的游标，不能静默截断后标记完成。同步更新当前服务端与 SDK 的分页契约，验证末页和断点续拉。
2. 保留现有每次至多 50 个会话、合计 500 条的保护，补充响应总字节、每用户并发与全局数据库预算。网关认证、同步、正常发送分开限流，恢复采用带抖动的分批重连。
3. 对比按范围集合查询与有界并发，基于真实 PostgreSQL 执行计划选型。保留每个会话的权限、上下界、顺序、独立条数限制和撤回覆盖。超预算的范围必须返回可继续的位置。
4. [ConversationSyncServiceImpl 第 252 行](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSyncServiceImpl.java#L252) 的冷未读重算预算为 20 个会话，超出后使用序号差值。按空洞、自发消息、免计未读、撤回构造大于 20 个冷会话的样本。未完成重算时保留待校准状态，避免将差值写为精确结果。回填时校验读取时的已读、最高序号和版本是否仍有效。

**验收与回退。** 覆盖 0、1、20、21、50、200、5,000 会话，区分冷缓存与热缓存。记录每设备 SQL 数、最大响应字节、连接池排队、未读校准时间及全部页面完成率。恢复后与权威历史对账一致。新查询计划恶化时降回受限串行读取，保留游标并优先服务前台会话。

<a id="p1-04"></a>

### P1-04　减少崩溃丢失的个人进度，核算长期资源

**状态：本地异步持久化容错与权威恢复收敛已通过，待真实中间件长期资源与分区清理压测验收。** [ShardedAsyncBatchWriter](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/concurrent/ShardedAsyncBatchWriter.java) 修复了停机后入队静默落入死队列、停机最终落盘及重试耗尽时单条毒记录连坐丢弃同批健康记录、以及 `localRetryBuffers` 最老积压时长观测盲区三类问题，并收紧二级/本地重试缓冲上限与支持 `shutdown(Duration)` 透传至 [UserMaxSeqPersistenceWriter](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/UserMaxSeqPersistenceWriter.java)、[ReadSeqPersistenceWriter](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ReadSeqPersistenceWriter.java) 与 [DeliverySeqPersistenceWriter](../../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/DeliverySeqPersistenceWriter.java)；同时通过 [P104CrashRecoveryAndAuthorityTest](../../../services/postbook/src/test/java/com/cheeseocean/im/postbook/service/conversation/P104CrashRecoveryAndAuthorityTest.java) 固化三类个人进度崩溃丢缓冲+清热缓存后的权威恢复路径（`maxSeq` 由持久历史+成员区间重建，`readSeq` 与 `deliveredSeq` 由持久同步/送达表+幂等 ACK 重放恢复且跨设备不串用）。Kafka/PostgreSQL 分区清理速率、PgBouncer 连接池峰值与 Redis 内存预算待真实环境压测核算。

**异步落库。** [UserMaxSeqPersistenceWriter 第 50 行](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/UserMaxSeqPersistenceWriter.java#L50) 以用户与会话合并最高序号。[ShardedAsyncBatchWriter 第 126 行](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/concurrent/ShardedAsyncBatchWriter.java#L126) 分配主队列、回退队列和本地缓冲，重试耗尽与停机最终写失败存在丢弃分支。默认 8 个 worker，每个主队列与回退队列各 5 万项，合计最多 80 万排队项，尚未计本地重试。队列大小不能代替可恢复性。

- 对最高序号、已读、设备送达分别指定权威恢复来源。正文可证明消息存在，不能证明用户读过。个人最高可见进度按历史与当时成员区间重建，已读与送达需保存可重放确认依据。
- 记录最老未落库年龄、待写条数和字节、同步回退次数、重试耗尽、重建差异与完成时间。内存队列满时受控减速，禁止在 Netty 事件循环执行阻塞式补写。
- 在消费者返回后、写入提交前终止实例，再清空测试租户的热状态，验证持久来源足以恢复。对关机超时、数据库恢复和重复重建分别检查已读不回退、未读不翻倍、设备确认不串用。

| 资源 | 计算起点 | 验证项与处置 |
| --- | --- | --- |
| Kafka | 场景 B 每天约 10.08 亿条 DELIVERY。按 1 KiB/条、7 天、3 副本折算约 21.68 TB 未压缩载荷 | 分 topic 记录实际压缩率、磁盘、复制流量、最热分区年龄与恢复读带宽。容量预算包括死信、索引和重放空间 |
| PostgreSQL 历史与映射 | 每天 6,000 万条，90 天约 54 亿条映射。若正文也留 90 天且平均 1 KiB，正文约 5.53 TB | 映射与正文保留期分别审批。以接近目标数据量的[分区表](../../../../distro/postgres/schema-history-partitioned.sql)验证索引、WAL、清理、备份与恢复。构造已到期数据，稳定清理速率要高于到期新增速率 |
| 连接池 | [每业务池 32](../../../infra/config/src/main/resources/base/storage.yml#L17)，四个业务库服务按 HPA 合计 24～52 个实例，池上限总和 768～1,664。独立历史池按同值另加 192～256 | 测真实活动连接和等待，计入滚动升级峰值。校验 [PgBouncer](../../../../distro/postgres/pgbouncer.ini) 后端预算与数据库并发能力。未留余量时禁止只增加副本 |
| Redis | 逐类抽样路由、租约、序号、幂等、未读、去重与推送状态的实际键大小、基数与 TTL | 按最热主节点计算内存、命令量和 Lua 时间，叠加副本、碎片与切主余量。隔离测试中验证业务状态不会因缓存淘汰失去恢复依据 |
| 网关与媒体 | 连接、在途发送、排队消息、堆外缓冲和媒体任务分别预算 | 分别测空闲和活跃连接的 RSS、堆外内存、文件描述符、慢写与 GC。并发 S3 上传授权、下载授权和缩略图积压时，检查鉴权、历史及数据库池等待 |

<a id="p2"></a>

### P2　控制重复机制和代码复杂度

**状态：代码结构收敛（等价重构）已完成，P2-01 `IngressBatchErrorHandler` 独立推进。** [ConversationSeqAllocator](../../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) 及其缓存接口已消除具体存储引擎（`Mongo`）命名并收敛为号段预留语义；[IngressEventListener](../../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java) 保留单一编排入口，将权限与持久身份阶段重复的截断释放逻辑、异常租约兜底释放与客户端业务身份构造收敛为单一内部辅助方法（零行为变更，全部既有测试等价回归通过）。

- 保留网关、编排、投递、厂商推送的职责边界。先按工作负载隔离读写资源和消费并发。只有持续压测证明争用且独立扩容收益明确时，才评审新进程或新队列。
- 保留 `IngressEventListener` 一个编排入口。出现重复的位置转换、租约释放责任不清或无法独立注入发布故障时，按具体问题提取逻辑，以回归测试验证行为。将 `DeliveryEventListener` 中依赖字符串详情的重试决策改为明确结果类型。跨进程枚举沿用稳定 code、desc 与 fromCode。
- 将权限缓存、个人水位选择和发送结果计量各自收敛为一份规则。通用分配器中带 Mongo 字样的仓储方法改为反映号段预留语义的命名。每次重构前后使用相同输入对比事件次序、键、指纹、响应与统计。
- 核心类变更继续执行构造器注入、领域与存储分离、HTTP DTO 边界、中文职责注释和参数化日志约束。保留 Gradle 边界检查与存储契约测试。新增并发测试和故障测试优先于以代码行数为目标的拆类。
- 分开提交行为修复和机械重构。修改模块实现时同步其 ARCH.md。若必须调整客户端协议，先评审各服务和 Go、TypeScript 等消费方的契约影响，再更新协议、生成代码和协议文档。本计划不要求立即修改 wire 字段。

<a id="p2-01"></a>

### P2-01　简化 IngressBatchErrorHandler 的架构

**状态**　已完成简化并通过真实嵌入式 KRaft Broker 全量回归（`:infra-queue:test` + `:postmaster:test` + 全套架构边界门禁）。主责模块为 `infra-queue`，以 [P0-01](#p0-01) 放行版本为行为基线独立提交重构：
1. 将消费线程封闭的 `activeRetries` 与 `retryStates` 两张跨线程 `ConcurrentHashMap<Thread, ...>` 合并为单一 `ThreadLocal<ThreadRetryContext>`，并在 `clearThreadState` / `clearThreadStateFor` 及休眠 `finally` 自动回收，消除线程退出残留；
2. 明确区分三类暂停边界（临时重试保活暂停 / 运维暂停 / 故障保护暂停），并在 `hasActivePausedPartitions` 对外部直接 `container.resumePartition` 恢复的分区自愈清理 `errorPausedPartitions`、`lastPauseException` 与暂停分区计数指标（保留重平衡迁移分区的保护语义，通过 `auditProbe8`）；
3. 抽离无状态位点、所有权与安全回拨协作者 [IngressOffsetGuard](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressOffsetGuard.java)，保留全部有故障用例支撑的入站策略（前序提交校验、未知失败保护、DLT 确认、C04/C07/C12/C13/C14 与 `auditProbe1..9` 全部行为不变）。

**问题依据**　[第二轮独立复验第 15 节](P0_01_ACCEPTANCE_REVIEW.md)记录了 C13 的暂停恢复竞态。重试期间直接调用 `consumer.pause`，可能使 Spring Kafka 跳过分区暂停登记，导致控制面已请求恢复而分区仍停滞。[错误处理器](../../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java)还分别维护重试窗口、逐分区重试进度、故障暂停集合和最近暂停异常。分区撤销、重新分配和线程退出时，这些状态的清理时机需要逐项核对。

**整改范围**

1. 对照项目使用的 Spring Kafka 版本，列出上述状态的写入方、读取方、失效条件与线程边界。区分临时暂停、运维暂停和故障暂停，明确各自的恢复责任。
2. 优先复用框架公开的退避、回拨和容器生命周期机制。逐项删除重复状态或分支，保留有故障用例支撑的入站策略，包括前序完成校验、未知失败保护和死信确认。记录每项保留逻辑对应的失败场景。

**关闭条件**　提交重构前后的职责与状态对照，说明消除的重复控制逻辑。用相同的嵌入式 KRaft Broker 场景对比逐分区提交位点、业务处理集合和死信身份。覆盖 C04、C07、C12、C13、C14 及 `auditProbe1/1b/1c`，验证暂停生效后无新消息被误处理、恢复后无分区饥饿、重平衡不跳过健康记录。运行 `:infra-queue:test` 和 `:postmaster:test`，以行为与维护职责的变化验收，不设代码行数目标。

<a id="acceptance"></a>

## 4. 容量模型与生产准入实验

### 4.1 负载模型

以下数字是首轮工程目标，待以匿名业务分布校准。按日活 100 万、人均日发 m 条、峰均比 10、普通群消息占比 g、按消息量加权的普通群人数 F 估算。假设每条消息均需投递，其他为单聊。超级群、回执、通知、重试和多设备另加负载。

- 入口峰值每秒消息数 = 1,000,000 × m × 10 ÷ 86,400。
- 当前实现的 DELIVERY 每秒记录数 = 入口峰值 × (1 − g + g × F)。
- 记录数用于估算当前实现的内网成本。优化聚合后继续按相同的业务应收集合比较，不能强求生成同样多的队列记录。

| 场景 | m | g | F | 入口消息/秒 | DELIVERY 记录/秒 | 判定用途 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| A 单聊为主 | 30 | 10% | 20 | 3,472 | 10,069 | 对照组，拆出连接与入口成本 |
| B 混合社交 | 60 | 20% | 80 | 6,944 | 116,667 | 首轮主验收，按约 7,000 入口、12 万目标投递/秒规划 |
| C 高活跃社区 | 60 | 20% | 300 | 6,944 | 422,222 | 独立容量结论。若 C 未通过，发布范围不得覆盖该流量分布 |

首轮按峰值在线率 12%、人均在线设备 1.2 计算为 14.4 万连接，测试取整到 15 万，30 秒一次心跳约 5,000 次/秒。另按[架构评估的高在线目标](../ASSESSMENT.md)单测 26 万、39 万连接和每秒 5 万次重连。低在线高扇出与高在线低扇出应各自测量。若产品要求两者同时出现，追加组合测试，禁止按独立结果外推。

**部署取值。** 按[百万 DAU 覆盖配置](../../../../distro/helm/cheeseim/values-million-dau.yaml)及[部署模板](../../../../distro/helm/cheeseim/templates/deployment.yaml#L12)，网关 12 副本固定，开启 HPA 的服务以实际运行副本为准。postman 最少 8 实例、每实例 8 个消费线程时，B 平均每线程需完成约 1,823 条/秒。平均批量为 50 条时，整个消费循环预算约 27 ms，满批 200 条时约 110 ms。按实测批量和最慢分区复算，不能将最大批量当成均值。[HPA 模板](../../../../distro/helm/cheeseim/templates/hpa.yaml)仅使用 CPU，需同时观察积压年龄、外部等待和可利用分区数。

### 4.2 执行矩阵

按 1.3 选定签收场景。下表以 B 为主验收示例，A、C 与高在线档分别记录适用范围。仅当业务峰值同时出现时才组合施压。单项故障修复只运行相关回归与针对性实验。

使用独立压测机与隔离的生产规格环境，测试账号和模拟厂商。保存有效配置、机器规格、JVM 参数、资源限额、数据库数据量、索引、Kafka 副本和最小 ISR、Redis 拓扑、客户端版本、网络时延和随机种子。记录压测机 CPU、端口、文件描述符和实际发压速率，发压端达不到目标时本轮无效。

| 顺序 | 工况与操作 | 观察与判定 |
| --- | --- | --- |
| 1 正确性小流量 | 对 P0 每项制造成功、失败、重试，再执行一次重放。覆盖 TCP、WS 和双端交叉发送 | 源记录、历史、成员、设备和回执可逐条核账，负例必然暴露 |
| 2 连接阶梯 | 1 万、5 万、10 万、15 万，分别测纯 TCP、纯 WS 和实际混合比例。每档稳定 15 分钟 | 记录节点最大连接数、分布偏斜、单连接内存、认证 P99、断连、慢写。高在线档单列 |
| 3 持续发送 | A、B、C 分别从 25%、50%、75% 提升至目标，每档预热 10 分钟，目标稳态 60 分钟 | 每档均报告实际发送、预期设备、实际接收和失败。记录达到首个瓶颈时的负载和限制原因 |
| 4 热点与冷启动 | 500 人活跃群、万人静默群、冷群权限、大量新会话、大小消息混合。覆盖多端、撤回、已读和媒体授权 | 监控单聊独立 P99、最慢成员发现时间、字节放大、冷未读差异和热点分区积压 |
| 5 故障演练 | 在 B 稳态逐项执行第 5 节。每轮恢复到基线后再注入下一故障 | 对比健康与故障节点，记录最早异常、告警、止损、业务恢复、对账完成五个时刻 |
| 6 峰值与长稳 | B 的 150% 持续 15 分钟，降回 B 并观察恢复。另以 B 持续 24 小时，预置已到期数据触发清理 | 额外积压应在 10 分钟内消除，检查是否存在持续内存增长、清理欠账、WAL 或磁盘失控 |

### 4.3 建议验收门槛

以下为待评审阈值。稳态按连续 5 分钟窗口和整轮分别报告，预热、故障与恢复分开统计。超时、拒绝、未完成及无样本窗口均单列。若样本缺失无法解释，该项不得通过。

| 指标 | 分母或口径 | 首轮通过条件 |
| --- | --- | --- |
| 业务正确性 | 故障恢复、补偿和对账完成后，按唯一业务身份核对 | 无故丢失、重复展示、错误收件、同会话序号复用、未解释差异均为 0 |
| 合法请求受理 | 所有预设可发送的请求，含系统拒绝和超时。权限负例独立统计 | 稳态受理率 ≥ 99.99%，同地域受理耗时 P99 ≤ 150 ms |
| 在线接收 | 发送前独立确定的在线健康收件设备，发送者同步另计。不得事后剔除慢设备 | 单聊与普通群分别达到 2 秒内接收率 ≥ 99.9%，P99 ≤ 500 ms，最终缺失为 0 |
| 历史可读 | 被受理且承诺持久化的消息，在授权端经正常补拉读取 | 稳态 P99 ≤ 2 秒，恢复后无永久缺口 |
| 超级群 | 在线订阅端的发现时延和离线端首次成功同步分别统计 | 建议在线活跃订阅端 P99 ≤ 5 秒，其他授权成员下次完整同步全部可发现 |
| 恢复能力 | 按分区的最老未处理年龄、待刷盘年龄和待修复数量 | 稳态无持续上升。负载回落后 10 分钟内回到故障前稳态范围，无法解释的待修复项为 0 |

**对账方法。** 负载器单独保存请求身份、首次受理 ID、发送时成员快照、应收设备、实际收到与补拉结果。按消息和设备做集合差，分别输出漏收、错收、原始重复、去重后重复。样本集合来源独立于服务端扇出结果。使用测试租户与脱敏标识，限制明细保存期限。报告首个失败样本的事件顺序与对应分区，附原始结果和汇总脚本版本。

<a id="recovery"></a>

## 5. 故障演练与存量数据修复

### 5.1 隔离环境故障清单

| 注入位置 | 故障操作 | 恢复后必须核对 |
| --- | --- | --- |
| 网关 | 14.4 万连接均匀分布时移出 3/12 个节点，约 3.6 万连接在 30 秒内重建，叠加冷补拉 | 约 1,200 次重连/秒，剩余节点平均 1.6 万连接。清除旧路由，核对多端策略、单聊延迟和设备游标 |
| 入口与 Kafka | Broker 确认后断开响应、入站收件箱冲突、死信写失败、提交前再均衡 | 逐分区检查原始下标、提交位置、业务结果和死信，重启后无前序遗漏 |
| postmaster | 分配后、绑定后、发布部分历史后、投递成功但收件箱未完成时分别中断 | 同一身份序号稳定，双方会话存在，无重复未读和重复用户可见消息 |
| PostgreSQL | 暂停历史消费、降低写入速度、构造映射冲突，后补中间消息 | 隔离坏记录，正常记录可收敛。已越过旧游标的设备可发现修复 |
| Redis | 冷键、旧段切换、租约过期、缓存失效延迟、异步队列未刷盘时重启 | 序号不复用，状态有重建来源，权限与成员版本一致 |
| postman 与 postbox | 慢网关、响应丢失、模拟厂商超时后迟到成功、恢复上线和已读竞争 | 健康目标不被拖住。重试有上界，未重复触达，不将厂商接受当设备收到 |

### 5.2 故障数据修复顺序（发生差异时适用）

1. **限定范围。** 记录故障时间窗、版本、租户、分区与 offset 区间、受影响会话及权限版本，优先在原始记录过期前保全核账证据。缺少可验证来源时列为未决，禁止推断已恢复。
2. **只读预演。** 生成脱敏差异清单，分别标记入口未处理、重复身份、历史缺口、会话视图缺失、个人水位过旧、未读不符。逐类统计，不把合法号段空洞认作丢消息。
3. **先修事实，再修视图。** 先确定业务身份和原序号，恢复缺失历史及变更覆盖，再恢复授权会话视图、个人可见进度和未读。已有历史仅缺视图时，不重走消息发送和通知链路。
4. **小批执行。** 修复任务包含唯一批次号、预期旧值、目标值、原因与检查点。并发出现新值时重新计算，禁止无条件覆盖。死信仅按 [DLT 运维手册](../../../../docs/DLT_RUNBOOK.md) 由 ops-cli 受控单条重放。跳过的正常记录另按原始来源核对，不直接重置整个消费组。
5. **复核与中止。** 相同输入再运行一遍应无新增变更。出现权限不明、重复推送、水位回退或差异增长时立即停批，保留已完成清单。对已对外可见数据使用补偿操作，禁止回退序号、批量删历史或清空整库缓存。灾备恢复按[恢复手册](../../../../docs/DISASTER_RECOVERY.md)执行。

<a id="release"></a>

## 6. 合并、灰度与回退

### 6.1 回归入口

代码整改合并时按变更范围运行。测试用 mock、H2 或嵌入式存储，真实集群故障演练与单测分离。

```bash
cd server
./gradlew :common-core:test :infra-state:test :infra-queue:test
./gradlew :postmaster:test :postbook:test :storage-postgres:test
./gradlew :postoffice:test :postman:test :postbox:test :postdesk:test :postdepot:test
```

涉及共享协议时补充 `:common-api:test` 与全部消费者同版本契约测试。修改共享 JDBC 或其他引擎实现时补跑对应存储模块测试。验证集合至少包括 `IngressCanonicalBatchTest`、`IngressDurabilityAndUnreadTest`、`KafkaQueueAdapterTest`、`PostgresMessageHistoryContractTest`、`ConversationSyncServiceImplTest`、`HistoryQueryServiceDurableSeqTest`、`SuperGroupSeqNudgeServiceTest`、`ConversationSeqAllocatorBatchTest`、`DeliveryEventListenerTest` 和本计划各项新增回归。

### 6.2 发布顺序与止损

1. **首次上线。** 统一服务、SDK 与客户端的契约版本，从空库初始化表结构，检查主题、消费组和监控配置。验证首次发送、重启重放及多端同步后再开放流量。
2. **影子核对。** 只读比较身份、可见序号和目标成员，不产生双份消息、回执、通知或位点提交。先通过测试租户，再选择可保持会话一致性的流量单元。
3. **灰度。** 建议按隔离租户或固定会话集合依次放量 1%、5%、25%、50%、100%。同一会话的分配、写入和恢复规则必须一致。若共享消费组无法稳定分流，改用隔离环境或确定性分区方案，不按随机请求切换。每档至少观察 30 分钟并覆盖重试窗口，关键档位跨越业务峰值。低流量无充分样本时延长观察。
4. **止损。** 数据错误、权限越界或序号复用一次即停止新流量并隔离受影响范围。性能指标连续两个 5 分钟窗口不达标、关键指标缺样、积压持续增长或修复队列失控时冻结扩量，退到最近验证通过的档位。
5. **恢复。** 首次上线出现阻断故障时，暂停受影响入口，保全在途记录和提交位点。修复后按第 5 节核账，通过后分批恢复流量。

### 6.3 单项验收记录

每个编号独立记录状态，建议使用“待实施、实施中、待验收、已通过、已回退”。单项通过不能替代整体验收。

| 字段 | 记录要求 |
| --- | --- |
| 责任与范围 | 编号、负责人、复核人、版本、变更模块、契约边界、依赖项状态 |
| 修复证据 | 修复前失败输入与输出、修复后断言、自动化用例、差异清单及适用的故障修复批次 |
| 容量证据 | 环境与有效配置、场景、时间窗、负载生成器版本、分位数、失败率、缺样率、资源余量、最热分区 |
| 恢复证据 | 故障时序、停止条件、恢复配置、未决数据量、恢复耗时、重放后的重复与遗漏 |
| 发布决定 | 通过的业务分布与容量边界、未通过的场景、遗留风险和再次验收条件 |

**完成条件。** 所有 P0 均有修复或排除风险的实验证据，目标场景的 P1 已达标，测试差异已核清，灰度与故障恢复演练完成。容量结论随版本、配置和业务分布归档到 [BENCHMARKS.md](../BENCHMARKS.md)，同步更新[架构评估](../ASSESSMENT.md)和[观测口径](../../../../docs/OBSERVABILITY.md)。

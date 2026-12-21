# CheeseIM Server 架构与并发机制收敛方案

评审基线为 `40fd51e5`，日期为 2026-12-21。实施顺序、依赖和放行状态统一见[百万 DAU 整改与验收计划](MILLION_DAU_REMEDIATION.md)。本方案记录取舍、责任边界与验证方法。

**开发期范围**　项目尚未正式上线，本方案及整改计划各项均可直接调整内部协议、存储结构与服务契约，无需保留历史版本兼容路径、迁移或混部方案。涉及共享契约时同步更新服务、SDK 和客户端。同版本的重放、故障恢复与安全性仍须完整验收。

**保留七服务边界，优先收敛重复的状态管理。** 当前最大的维护成本集中在群授权、消息恢复、消费位点和投递重试。同一个业务决定由多层分别作出，故障后很难判定哪份状态有效。先补齐消息身份、可见性和同步恢复的反例，再逐项移除重复控制。

## 1. 哪些复杂度值得保留

| 保留项 | 对应的 IM 负载或故障 | 收敛边界 |
| --- | --- | --- |
| postoffice、postmaster、postman 分工 | 长连接驻留、消息编排、跨节点扩散的资源峰值不同 | 保留按网关合帧和慢节点隔离。出现持续资源争用后再评估拆分进程 |
| postdesk、postbook、postbox、postdepot 分工 | HTTP 聚合、关系事务、厂商限额、媒体加工各有独立故障来源 | 厂商调用和媒体加工继续隔离。联调沿用 bootstrap-all |
| [网关有界执行器](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/BusinessMessageExecutor.java#L39) | 重连、状态回执可能挤占聊天处理能力 | 保留认证、状态、按连接分片的业务队列。按分片积压、拒绝率和聊天尾延迟调参 |
| [会话号段分配](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java#L69) | 热会话需要降低存储争用，切换后序号不能重复或回退 | 保留唯一分配路径。允许未使用空号，单独验证迟到历史 |
| 普通群写扩散、超级群读扩散 | 逐成员写入成本随群规模和发言频率相乘 | 保留分层。用群活跃度、成员数、设备数和单聊受影响程度复核 500 人阈值 |
| 存储契约与适配器 | 不同引擎的唯一约束、事务和批写行为有差异 | PostgreSQL 优先完成生产验收。MySQL、MongoDB 保留契约回归，各自验证容量 |

服务拓扑见[架构评估](ASSESSMENT.md)。新增队列、缓存层、独立进程或存储引擎前，先记录当前瓶颈、简化方案的对照结果及新增故障恢复责任。

## 2. 先确定每份状态能证明什么

| 状态 | 能证明的事实 | 不能据此推断的结果 | 恢复时的核对依据 |
| --- | --- | --- | --- |
| 发送端 Accepted | 入口消息已取得 Broker ACK，或已恢复既有受理结果 | 历史已落库、接收设备已收到 | 按发送身份核对受理记录与稳定消息映射 |
| 消费占用、已绑定 seq | 本轮处理权、已分配的会话位置 | 历史、会话视图和投递都已成功 | 重放复用原身份和已绑定序号，分别核对副作用 |
| 会话或个人最大水位 | 同步可能需要到达的上界 | 上界内消息均可读、用户仍有权限 | 结合成员资格、删除和清空边界、历史事实判断 |
| durableSeq | 已落库消息的最大序号 | 所有更小序号都已完成 | 区分未使用空号和迟到消息，验证旧游标补偿 |
| 网关直推结果、离线厂商响应 | 对应通道的处理结果 | 用户所有设备已收取或已读 | 按目标设备核对接收、补拉和已读进度 |

[发送入口](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L326)在 Broker ACK 后标记受理。[入站编排](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L411)依次发布历史事件、准备会话、推进水位并发布投递或扩散事件。历史写入异步完成，发布顺序不保证各下游完成顺序。

**重放验收**覆盖 ACK 后受理标记失败、绑定序号后发布失败、历史发布后建会话失败、投递发布后位点提交失败。每处分别测试立即重放和缓存过期后重放。按同一业务身份核对受理、历史、会话、目标设备和隔离记录。允许重复传输，禁止产生第二份可见消息或无记录地消失。关联 [P0-04](MILLION_DAU_REMEDIATION.md#p0-04) 与 [P0-06](MILLION_DAU_REMEDIATION.md#p0-06)。

## 3. 优先关闭影响用户的反例

### 3.1 有界扫描必须能继续前进

基线的[会话补建](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationSettingsMutationService.java#L515)先取 200 个候选，再过滤权限。若前 200 个持续不可访问，固定读取首页会反复跳过后面的合法单聊。

[P0-02](MILLION_DAU_REMEDIATION.md#p0-02) 回归分别放置 199、200、201 个不可访问群，再放置一个缺失视图的合法单聊。停止新消息，重复同步直到扫描完成。验证单次工作量有界、跨请求可续扫、合法视图最终出现，退群和已删除会话不被错误恢复。

### 3.2 最大落库序号与安全同步位置分开验证

[历史写入](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/BlockHistoryPersistenceService.java#L81)按批次最大序号推进水位，[历史查询](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/HistoryQueryService.java#L171)据此限制拉取上界。该限制能挡住尾部超前读取，无法单独证明中间没有迟到消息。

[P0-05](MILLION_DAU_REMEDIATION.md#p0-05) 使用两组相同的初始可见序号 101、103、104。第一组的 102 永不使用，客户端应能继续同步。第二组在客户端推进到 104 后写入 102，旧游标应能发现并补齐一次。两组均覆盖断线重连、重复补拉和删除边界。

### 3.3 群权限由一套版本规则决定

[postbook](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/group/GroupMessageSendPermissionServiceImpl.java#L88)按成员版本构造权限缓存键。[postmaster](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/listener/IngressEventListener.java#L845)另按群和发送人缓存允许结果 3 秒，合并命中与回源结果时取最大版本。A 在版本 10 的允许结果可能与 B 在版本 11 的结果一起标记为版本 11。源码可确认混用路径，实际权限影响取决于授权生效时点。

[P0-07](MILLION_DAU_REMEDIATION.md#p0-07) 先确定受理后、消费前发生禁言、退群或解散时的业务规则。由 postbook 统一解释版本和授权，禁止用最大版本替旧决策背书。对照关闭消费侧正授权缓存与同版本复用两种方案，记录权限结果、回源次数和入站 P99。覆盖全命中、部分命中、跨节点失效及重放。

### 3.4 超级群提示不能承担唯一发现责任

[超级群轮转提示](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/service/SuperGroupSeqNudgeService.java#L126)默认每轮最多 20 页，每页 200 人。10 万成员即使没有重复扫描，完整覆盖也至少需要 25 轮。这个下界不保证后续轮次一定发生。

[P0-03](MILLION_DAU_REMEDIATION.md#p0-03) 与 [P1-01](MILLION_DAU_REMEDIATION.md#p1-01) 分别验证可见水位和主动发现。只发一条消息后停发，丢弃尾部成员提示并重启提示节点，检查持续在线和重连设备能否通过同步发现消息。核对单查、批查、补拉、已读上限，并记录最长发现时间。

## 4. 减少并发控制层之间的重复责任

| 模块 | 基线行为与风险 | 收敛动作 | 验收证据 |
| --- | --- | --- | --- |
| infra-queue | [入站错误处理器](../../infra/infra-queue/src/main/java/com/cheeseocean/im/infra/queue/kafka/IngressBatchErrorHandler.java#L561)同时操作 Consumer、容器暂停和自有重试状态 | 保留安全提交、未知失败保护、死信确认。分别列明临时暂停、运维暂停、故障暂停由谁恢复，逐项验证框架能否接管 | 复用 [P0-01 故障用例](P0_01_ACCEPTANCE_REVIEW.md)对比逐分区位点、处理集合和死信身份，覆盖暂停期间重平衡和恢复后饥饿 |
| postmaster | 同一入站编排管理租约、批次位置、身份恢复和多次发布 | 保留一个编排入口。优先归并重复的位置转换、租约释放和失败定位，按独立故障点提取逻辑 | 同一输入的事件顺序、键、序号、失败下标与重放结果可对照 |
| common-core | [直推并发检查](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java#L265)与计数递增之间存在异步建连窗口，峰值可能越过检查值 | 明确软阈值或硬上限。需要硬上限时原子占用许可，明确半开探测预算，统一失败和超时释放 | 固定阈值，阻塞建连后并发提交再同时放行。记录峰值、拒绝和恢复后残留，验证断链与超时竞争只释放一次 |
| postman | [局部重投](../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java#L473)解析错误文本决定次数，直接写回 DELIVERY。已有退避计算未接入该路径 | 使用明确的失败类型。按目标统计直推、定向重投和整批回放，分清可重试失败与离线通知条件 | 单节点故障混入健康节点，对比每目标尝试次数、健康节点 P99、重复通知和积压排空时间，另测重投发布失败 |

错误处理器简化沿用 [P2-01](MILLION_DAU_REMEDIATION.md#p2-01)，投递治理沿用 [P1-02](MILLION_DAU_REMEDIATION.md#p1-02)。行为修复与等价重构分开提交。先复现目标问题，再改变一个控制点，保留可独立回退的提交边界。

## 5. 用同口径对照决定是否保留优化

[历史压测](BENCHMARKS.md)中，PG17 单机 1 万 TCP、500 至 2,000 条/s 阶梯的累计 ACK P99 为 100 ms，累计端到端 P99 为 14.1 s。两者衡量不同阶段。该结果支持继续定位排队，无法单独归因于某个组件，也不能外推到多机生产容量。

1. **固定输入。** 记录代码版本、有效配置、硬件、冷热状态、群规模与活跃度、设备分布、在线率、故障时间线和恢复窗口。使用同一负载回放基线与候选方案。
2. **先核账。** 分别统计请求、受理、唯一历史消息、应收设备、实时接收、补拉恢复和隔离结果。区分测试窗口内到达与停发后排空，单列不可解释差异。
3. **再比较成本。** 分档记录 ACK 与端到端 P99、队列积压、数据库写放大、Redis 操作量、CPU、内存和恢复时间。单聊、热点群、重连与慢网关分别出结果。
4. **作出取舍。** 出现漏消息、重复身份、越权或无法恢复时停止放量。两种方案均满足[验收矩阵](MILLION_DAU_REMEDIATION.md#acceptance)且性能差异落在重复运行波动范围内时，优先保留状态更少、恢复责任更清楚的实现。保留额外机制时记录它解决的故障或可重复测得的收益。

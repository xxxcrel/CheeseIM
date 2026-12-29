# CheeseIM 服务端架构全景与容量评估

> 范围：`server/` 全模块（23 个子模块，Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + PostgreSQL 主存储（可扩展 MySQL / MongoDB）+ S3 / Local 对象存储 + Redis + Kafka + Consul）
> 专题入口：存储与分片运维见 [STORAGE.md](STORAGE.md)，媒体与对象存储架构见 [MEDIA_STORAGE.md](MEDIA_STORAGE.md)，实测压测基线见 [BENCHMARKS.md](BENCHMARKS.md)，各模块边界见对应 `ARCH.md`，核心机制深度设计见各模块 `docs/DESIGN.md`。
> 错误码与恢复契约：公共错误码真源位于 `common-api` `ErrorCode` / `ErrorAction`（导出至 `contracts/errors/error-codes.json`，参考手册见 [website/docs/reference/error-codes.mdx](../../../website/docs/reference/error-codes.mdx)），边缘层经 `HttpErrorMapper` / `GatewayErrorMapper` / `OpsErrorMapper` 统一映射并填充安全英文默认提示，客户端按 `ErrorAction` 恢复并本地化展示。

---

**架构判断**　保留七服务分工。持久消息的身份、序号与内容由同一历史事务裁决，网关仍可在队列受理后返回。代价是历史库锁等待和提交延迟直接影响入站积压及在线投递。数据库降速时，发送 ACK 延迟正常也可能伴随收件端延迟上升。

## 一、七服务拓扑与职责边界

```mermaid
flowchart LR
    Client["Client (TCP/WS/HTTP)"] -->|HTTP JSON| API["postdesk\n前台柜台 / 鉴权 / 限流"]
    Client -->|TCP:5148 / WS:5147\nBinary Protobuf| PO["postoffice\n长连接网关 / 路由 / 本地发送"]
    PO -->|INGRESS| K1[("Kafka / Chronicle")]
    K1 --> PM["postmaster\n历史事务定序 / 群扇出"]
    PM -->|history tx| DB[("PostgreSQL (Pluggable Storage)")]
    PM -->|GROUP_FANOUT| GF[("Kafka / Chronicle")]
    GF --> FW["postmaster · 普通群分页扩散"]
    FW -->|DELIVERY| K2
    PM -->|DELIVERY| K2[("Kafka / Chronicle")]
    K2 --> PMN["postman\n纯内网在线投递 / 控制事件补偿"]
    PMN -->|DirectPush:5149\nBinary Protobuf| PO
    PMN -->|OFFLINE_PUSH| K3[("Kafka / Chronicle")]
    K3 --> PB["postbox\n离线推送 / 五厂商舱壁"]
    API -.Dubbo.-> BIZ["postbook\n名录账簿 / 好友 / 群 / 会话 / 权限"]
    API -.Dubbo.-> DEP["postdepot\n包裹仓 / 媒体对象 / 缩略图"]
    DEP --> OBJ[("Object Storage (S3 / Local)")]
    DEP --> DB
    API -.S2S.-> PM
    BIZ -.历史查询.-> PM
    PM -.Dubbo.-> BIZ
    PO -.Dubbo.-> BIZ
    BIZ --> DB
    PO <--> R[("Redis Cluster")]
    PM <--> R
    PMN <--> R
    PB <--> R
    BIZ <--> R
```

| 模块 | 定位 | 持久化域 | 深度设计 |
| --- | --- | --- | --- |
| `postdesk` | 前台柜台：C 端 HTTP REST + `/api/server/**` S2S 管理面、本地 HS256 验签、两级限流与展示聚合 | 无（Redis + Dubbo） | [postdesk/docs/DESIGN.md](../../services/postdesk/docs/DESIGN.md) |
| `postbook` | 名录账簿：用户、好友、黑名单、群、会话同步、送达/已读高水位与访问/发送权限 | `business` | [postbook/docs/DESIGN.md](../../services/postbook/docs/DESIGN.md) |
| `postdepot` | 包裹仓：对象存储封装（S3 / Local）、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理 | `business` + ObjectStorage | [MEDIA_STORAGE.md](MEDIA_STORAGE.md) |
| `postoffice` | 邮局大厅：TCP/WS 长连接网关、本地发送接入、在线路由、登录租约、直连推流接收端（`:5149`） | 无（Redis + Queue） | [postoffice/docs/DESIGN.md](../../services/postoffice/docs/DESIGN.md) |
| `postmaster` | 邮局局长：`INGRESS` 跨会话批处理、历史事务内批量定序提交（`commitBatch`）、已提交读视图查询、群写/读扩散分级、撤回叠加层 | `business,history` | [postmaster/docs/DESIGN.md](../../services/postmaster/docs/DESIGN.md) |
| `postman` | 邮递员：纯内网在线投递、多通道合帧直连推流、控制事件分片批补偿、`OFFLINE_PUSH` 生产 | `business` | [postman/docs/DESIGN.md](../../services/postman/docs/DESIGN.md) |
| `postbox` | 信箱：独立离线推送服务、纯 Redis 租约状态机、五厂商并发舱壁与设备 Token 治理 | 无（Redis + Queue） | [postbox/docs/DESIGN.md](../../services/postbox/docs/DESIGN.md) |
| `infra-state` | Redis Cluster 状态运行时、零 `CROSSSLOT` 批处理、类型化缓存与集群启动守卫 | — | [infra-state/docs/DESIGN.md](../../infra/infra-state/docs/DESIGN.md) |
| `infra-queue` | Kafka / Chronicle 双队列适配、单条毒消息隔离、`.DLT` 快路径与 `SmartLifecycle` 排空 | — | [infra-queue/docs/DESIGN.md](../../infra/infra-queue/docs/DESIGN.md) |

---

## 二、消息确认与故障恢复

| 边界 | 能确认的事实 | 失败与恢复 |
| --- | --- | --- |
| 发送受理 | `postoffice` 收到 INGRESS 发布确认后返回受理 ACK。消费端仍需复核群权限 | ACK 丢失时沿用原 `clientMsgId` 重试。ACK 后群权限拒绝由 `postmaster` 持久化 `ControlEventType=7` 并尽力直推 `ContentType=7004` 向发送方收敛。受理量、持久提交量与拒绝量分别核账 |
| 持久化 | `postmaster` 对持久消息按会话、发送者、客户端消息 ID 核对指纹。同一事务提交序号上界、消息、映射和附件元数据 | 提交前失败回滚。提交后建会话或发布失败，由入站重放恢复原序号、快照与成员版本。同身份不同指纹按冲突处理 |
| 投递 | 单聊准备会话后发布 DELIVERY。普通群由 postmaster 消费 GROUP_FANOUT，按原成员版本与现行授权交集分页投递。超级群按序号拉取 | 历史事务不覆盖队列发布。下游发布确认后完成对应入站 inbox，重放可能重复传输。网关写成功、设备送达 ACK 与用户已读分别记录 |
| 同步 | `postbook` 管理会话与用户水位，`postmaster` 在已提交上界内按可见范围查询历史 | 在线提示丢失后由授权端同步补拉。用户水位异步回写，需单独验证进程退出后最后一条消息仍可发现 |

瞬时消息按策略跳过历史提交。批次失败定位、会话就绪令牌和权限重放见 [postmaster](../../services/postmaster/ARCH.md)，分区暂停与恢复见 [infra-queue](../../infra/infra-queue/ARCH.md)。

### 核心能力矩阵

| 能力域 | 核心实现与不变量 |
| --- | --- |
| **历史事务内原子 `seq` 与提交** | `IngressEventListener` 调用 `MessageHistoryRepository.commitBatch`（11 项必需端口契约，无静默默认实现），在历史库本地事务内按会话升序锁定 `im_conversation_sequence`（或 Mongo `conversation_sequence`），经无状态 `ConversationSeqAllocator` 依据已提交上界批量分号并同事务提交消息历史、附件与带 `payload_fingerprint` 的幂等映射；`MessageSlotSnapshotSupport` 统一快照还原与防御拷贝，允许未提交空洞，禁止重复、回退与提前暴露 |
| **可扩展存储与一致读视图** | PostgreSQL 主实现通过 `storage-jdbc` + `storage-postgres` 提供，`cheeseim.storage.type` + `enabled-domains` 支持 MySQL 8.0+、MongoDB（副本集多文档事务）与关系型物理拆库。`HistoryQueryService` 依据同一历史读视图的 `findCommittedMaxSeq` 钳制分页上界，并与 `postbook` 共享 `MessagePullBudget` 执行字节与条数预算裁剪 |
| **群扩散分层与超大群通知** | `NORMAL_GROUP` 上限 500（超限事务内自动升 `SUPER_GROUP`），走 `GROUP_FANOUT` + `group_member_epoch` 不可变页缓存、`advanceUserMaxSeqBatch` 先于 `DELIVERY` 1,000 条合批写扩散；`SUPER_GROUP` 走读扩散 + `SuperGroupSeqNudgeService` 节流与游标轮转提示 |
| **统一二进制协议与连接隔离** | TCP/WS 共享 `message_protocol.proto`；`MessageHandlerRegistry` 启动期重复命令 fail-fast；`ConnectionManager` 四阶段提升与 `LocalConnectionRegistry` 1024 分片锁；`BusinessMessageExecutor` 三池隔离（独立 `authExecutor`、`statusExecutor` 默认 `clamp(CPU*4, 16, 128)`、按连接分片有序池）；`MessageSendPipeline.forGateway` / `forDurableRecovery` 双工厂与在线路由 TTL 600s + `RouteHeartbeatBuffer` 分片抖动批刷 |
| **无状态鉴权、限流与权限分离** | HS256 IM Token（双密钥轮换）+ Redis `HMGET` 单 RTT 撤销校验；`ApiRateLimitFilter` 验签后才放宽共享出口 IP 限额；`postdesk` 全部 Dubbo 引用禁自动重试并对只读热查询设 `actives=100`；`ConversationPermissionServiceImpl` 保持实时 fail-closed 零正授权缓存（`canAccess` 零冗余查库），`IngressEventListener` 批量复核群发送权限并通过 `IngressSendRejectionNotifier` 收敛 ACK 后群拒收，版本化授权缓存归 `postbook` |
| **会话同步、高水位与控制流** | `ConversationVersionCursor` + `appendBatch` 批量版本日志；`ConversationVisibilityResolver.resolveAckWatermark` 热态直读 Redis 支撑 `ReadSeq`/`DeliverySeq` + `ShardedAsyncBatchWriter` 微批合写（单 writer 停机上限 5s 匹配 30s 优雅停机）；`PostCommitCacheInvalidator` 依赖最小 `CacheInvalidationRegion` 契约；活跃群部分已读免扫历史库；`ControlEventDeliveryScheduler` 16 桶并发批量 `claimBatch`/`markDeliveredBatch` 并复用预加载路由 |
| **直连推流与离线信箱舱壁** | `NettyGatewayPushTransport` 支持多连接、64 条二进制合帧与断链、超时分离熔断。`DeliveryEventListener.deliverBatch` 六阶段拆解并经 `RequeueDecision` 与深拷贝重试元数据按目标键定向重投，重试项可能晚于后续消息到达。`postbox` 使用独立双池，按厂商限制并发，处理结果不确定的尝试并摘除失效 Token |
| **队列与构建门禁** | Kafka 集群 `64/128` 分区、`CooperativeStickyAssignor`、`BatchMessageProcessingException(index)` 单条入 `.DLT`、`IdGenerator` 混入 Pod 熵；Gradle 9 项架构边界、代码规范与错误契约门禁 |

### 核心架构决策（ADR）

| 决策 | 结论 | 理由与边界 |
| --- | --- | --- |
| 会话身份与分区路由 | **采用** | 复用规范 `ConversationId`（`s:`/`g:`/`n:`/`ng:`）作为逻辑流身份与 `INGRESS` 分区键，不另建独立 Channel 表或身份模型 |
| Kafka 调度 + 历史事务定序 | **保留** | 分离可靠接入调度与最终持久化裁决；`commitBatch` 本地事务为唯一序号与内容真相源 |
| `postmaster` 无状态部署 | **保留** | 无本地权威状态，简化水平扩缩、重启与故障切换 |
| 物理 Channel Leader / 内存权威 `seq` / 自研 Raft | **不采用** | 与历史事务定序模型重复，显著增加选主、脑裂与一致性维护成本 |
| 跨会话微批、分级群扩散与历史库幂等 | **保留** | 移除按消息粒度的 Redis `send-inbox` / `ingress-inbox` / `delivery-dedup` 临时键；由 `postmaster` `commitBatch` + `im_message_idempotency` 唯一裁决幂等与冲突，`postoffice` 进程内 `LocalDeliveryDedupStore` 去重 |
| `DELIVERY_ADVANCED` 微批直推 | **保留** | 仅适用于规范单聊 `s:`（群聊与通知不上报设备送达，网关直接以 `INVALID_PARAM` 拒绝）；退出 `im_control_event` Outbox，改为 `DeliveryNotificationBatchDispatcher` 50ms 微批合并 + 尽力在线直推；权威送达水位由 `uc:s:<uid>:<cid>`（字段 `d:<deviceId>`）与 `im_device_conversation_delivery` 保存，离线发件人通过 `/read-snapshots` 聚合的 `peerDeliveredSeq` 收敛 |
| Transactional Outbox / 热点隔离 | **条件性** | 先实测提交后耗时、锁等待与 `INGRESS` lag；缺乏瓶颈证据前不提前引入 |
| 物理历史分片 / 在线 Logical Slot 扩分区 | **按需演进** | 优先验证 PostgreSQL 单集群与分区/Citus 容量，再决定是否实施跨分片路由或在线迁移协议 |

### 状态与链路治理铁律

1. **四层状态归属模型**：
   - **L0 连接/进程本地态**：如 `connectionId` 级投递去重，严禁写入 Redis。
   - **L1 集群路由与会话热态**：采用单槽紧凑 Key/Hash（如 `uc:s:<uid>:<cid>`），禁止按消息线性新增 Key。
   - **L2 持久权威真相源**：主存储 `im_message_history`、`im_message_idempotency`、`im_user_conversation_delivery_state` 等。
   - **L3 跨节点低频协调态**：登录 lease、Token 撤销、定时任务锁，严禁放入每条普通消息同步必经路径。
2. **唯一幂等裁决点**：持久消息幂等与指纹冲突由 `postmaster` 历史库事务内 `im_message_idempotency`（配合确定性 `serverMsgId`）唯一裁决；严禁在网关或消费端叠加热路径分布式两阶段租约状态机。
3. **数据面与控制面语义三分法**：
   - **持久消息流**：历史事务 + `DELIVERY` / `OFFLINE_PUSH`。
   - **必达控制事件 Outbox**：`im_control_event`，仅用于撤回、踢人、ACK 后群拒收、会话删除等不可丢状态跃迁。
   - **单调状态水位**：只有同时满足四项前提，才允许移除可靠 Outbox 改为尽力在线直推：（1）最新水位已可靠持久化；（2）接收方具备主动查询最新水位的接口；（3）正常同步/重连流程会触发该读取；（4）接收方仅凭最新水位即可恢复完整业务语义。当前边界：`DELIVERY_ADVANCED`（单聊对端送达水位）已通过 `/read-snapshots` 返回 `peerDeliveredSeq` 满足四前提，退出 `im_control_event` Outbox；超级群 `SEQ_NUDGE` 通过重连同步/历史补拉满足四前提；`CHAT_READ` 现阶段保留 `ReadStateAsyncEventWriter` + `im_control_event` Outbox 支撑多端已读恢复，待完整核验离线多端/对端已读同步闭环后再决定是否退出。
4. **性能回归预算基线（CI/压测防回退红线）**：消息发送 / 入站 / 在线投递主热路径每消息新增临时 Redis Key 为 `0`（不混淆 HTTP 写接口幂等 `idem:api:*` 与 `postbox` 离线推送状态机 `push_state:*`）；单聊纯收发 Redis 命令 `≤ 14 cmds/msg`（实测 `12.34`）；含 `CHAT_DELIVERY` `≤ 20 cmds/msg`（实测 `17.92`）；`CHAT_DELIVERY` 写入 `im_control_event` 为 `0` 行。

---

## 三、百万 DAU 容量模型与生产拓扑基线

**验收状态**　下表为高在线率规划目标。副本范围取自 [Helm 百万 DAU 配置](../../../distro/helm/cheeseim/values-million-dau.yaml)，[部署模板](../../../distro/helm/cheeseim/templates/deployment.yaml#L12)对开启 HPA 的服务省略固定副本数。实际容量需按部署时的有效配置验收。

网关接收时间经内部 `ProtoQueueMessage` 传递，独立于客户端协议和发送指纹。集群采样与核账口径见[观测指标](../../../docs/OBSERVABILITY.md#受理与端到端样本)。

| 维度 | 百万 DAU 目标 | 集群基线配置 |
| --- | --- | --- |
| 日活 / 峰值在线 | 100 万 DAU / 20–30 万 PCU（26–39 万长连接） | `postoffice` `StatefulSet` 12 副本，HPA 关闭，单节点接入上限配置为 10 万 |
| 消息上行 / 投递 | 2k–5k msg/s 上行 / 1w–5w delivery/s | `postmaster` 6–8 副本（`ingress`/`group-fanout` 各 64 分区），`postman` 8–16 副本（`delivery` 128 分区），集群配置中各监听器默认并发 8 |
| 离线推送 | 3k–15k push/s（~30% 离线） | `postbox` 4–8 副本（`offlinepush` 64 分区，监听器并发 8），[每实例单厂商默认 64 个许可](../../infra/config/src/main/resources/modules/postbox.yml#L17) |
| 控制面与业务 | 5w/s 重连风暴 / 1w–3w 控制事件/s | `postdesk` 6–16 副本，`postbook` 6–16 副本，`postdepot` 4–12 副本，`ControlEventDeliveryScheduler` 16 桶并发批处理 |
| Redis Cluster | 约 12–18 GB 活跃内存（`uc:s:<userId>:<conversationId>` 单 HASH 合并 `r`/`m`/`u` + 送达/路由；单消息零临时 `idem:*` 键） | 建议 32–64 GB 级 Redis Cluster（全仓零 `CROSSSLOT`） |
| 数据库与代理 | 日增 5,000 万条消息 / 月增 15 亿行 | PostgreSQL 前置 PgBouncer Transaction Pooling + 32 路分区或 Citus（见 [STORAGE.md](STORAGE.md)）；扩展存储引擎按对应分片/分区基线部署 |

**实测边界**：当前已完成单机 **100,000 TCP** `bootstrap-all` 摸底压测（1,000/s E2E P99 `79–172ms`）、**50,000 TCP** 全本地 6 微服务（2,000/s E2E P99 `187ms`）、架构减负后 **2,000→5,000 msg/s 含完整 `CHAT_DELIVERY` 阶梯**（`419,980 / 419,980` 100% 守恒，5,000/s 稳态 E2E P99 `50–62ms`，Redis 峰值 `75,676 ops/s` / RSS `13 MB`）、减负后单 JVM **T5 500 人普通群 `19,940 delivery/s`**（`598,301 / 598,301` 100% 守恒，稳态 E2E P99 `72–82ms`，`im_control_event(type=5)=0`）、**3 项真机故障注入验收**（离线 `peerDeliveredSeq` 无 Outbox 恢复、Redis `FLUSHALL` 冷未读精确重算、同 `clientMsgId` 100 次重发单行幂等）、10,000 TCP 双模式阶梯、T4 30 分钟持续高负载（2,000/s）、T6 超级群（5,000 人）、T7 热点会话（50%/90%）、T8 混合业务、T9 1w 重连风暴、T10 故障恢复、P0-2 ACK 后群拒收收敛及分布式集群 Chaos 演练（详见 [BENCHMARKS.md](BENCHMARKS.md)）；独立多机 Linux Epoll 10w–30w/1M 混合长压待生产硬件环境验收。

### 热路径资源预算基线

| 预算项 | 上限 | 减负后实测 |
| --- | ---: | ---: |
| 单消息新增临时 Redis Key | `0` 个（禁止按消息线性写入 `idem:*` 临时键） | `0` 个 |
| 单聊纯收发 Redis 命令 | `≤ 14 cmds/msg` | `12.34 cmds/msg` |
| 含 `CHAT_DELIVERY` Redis 命令 | `≤ 20 cmds/msg` | `17.92 cmds/msg` |
| `CHAT_DELIVERY` 写入 `im_control_event` 行数 | `0` 行 | `0` 行 |

---

### 集群验收范围

入站消费位点与会话跨页恢复已通过专项复验。跨页恢复依赖持久同步点、持续同步和有效访问权限。单机 PostgreSQL 下，保留授权单聊视图、同步点滞后或缺行且 Redis 热状态丢失时，新会话和旧游标均已通过[末条恢复专项](BENCHMARKS.md#local-52032257)。多页、群聊、真实集群和各端 SDK 自动同步仍待验。

- **负载与长稳**　分别验证高在线和高扇出。按实际 TCP / WS 比例阶梯加压，记录目标稳态、峰值回落和 24 小时持续运行结果。将普通群规模和多设备数纳入投递量估算。
- **故障恢复**　在隔离集群逐项演练 Kafka 多 Broker 切主与分区重平衡、Redis Cluster 切换、历史库降速和网关中断。恢复后核对消费位点、重复发布、积压消退与水位回写。
- **业务对账**　压测端独立保存消息身份、发送时成员快照与应收设备，分别核对队列受理、历史可读、设备接收和已读。按场景报告漏收、越权、重复可见、序号复用及未解释差异。

## 四、待验项与演进条件

| 风险 | 验证方法 | 判断依据 |
| --- | --- | --- |
| 热会话拖慢同批冷会话 | 分别以集中、分散和混合流量压测，注入历史库降速再恢复 | 同时观测锁等待、实际批大小、INGRESS lag 与端到端 P99。`history_persist` 已包含在 `postmaster_orchestrate` 内。先核对批大小与连接预算 |
| 提交后中断或重复发布 | 在历史提交后、下游发布后分别中断消费者并重放，覆盖群成员变更 | 同一身份只有一条可见历史，序号和原成员版本不变，越权用户无法补拉 |
| 最后一条消息无法通过同步发现 | 禁用在线提示，停止后续发送，在用户水位回写前中断进程，分别测试保留和清空 Redis 后的重连 | 授权端能通过正常同步发现并拉取末条。若仅指定会话查询成功，仍须排查会话发现路径 |
| 跨引擎事务差异 | 在真实 MySQL 和 MongoDB 副本集复跑并发重放、冲突回滚与拆分存储适用场景 | 各引擎分别记录证据；单机隔离 PostgreSQL 回归不能外推为多机容量 |

运维端仍保留旧 Redis 序号键的查询与删除入口，详见 [OPS_CENTER.md](OPS_CENTER.md)。该键不参与分号，无法修复历史上界。新增广播索引、独立重试主题或读副本前，需先复现现有路径的瓶颈并验证故障恢复。

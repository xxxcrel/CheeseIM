# CheeseIM 服务端架构全景与容量评估

> 范围：`server/` 全模块（20 个子模块，Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + PostgreSQL 主存储 + S3 / Local 对象存储 + Redis + Kafka + Consul）
> 专题入口：存储与分片运维见 [STORAGE.md](STORAGE.md)，媒体与对象存储架构见 [MEDIA_STORAGE.md](MEDIA_STORAGE.md)，实测压测基线见 [BENCHMARKS.md](BENCHMARKS.md)，各模块边界见对应 `ARCH.md`，核心机制深度设计见各模块 `docs/DESIGN.md`。
> 错误码与恢复契约：公共错误码真源位于 `common-api` `ErrorCode` / `ErrorAction`（导出至 `contracts/errors/error-codes.json`，参考手册见 [website/docs/reference/error-codes.mdx](../../../website/docs/reference/error-codes.mdx)），边缘层经 `HttpErrorMapper` / `GatewayErrorMapper` / `OpsErrorMapper` 统一映射并填充安全英文默认提示，客户端按 `ErrorAction` 恢复并本地化展示。

---

**架构判断**　保留六服务分工。持久消息的身份、序号与内容由同一历史事务裁决，网关仍可在队列受理后返回。代价是历史库锁等待和提交延迟直接影响入站积压及在线投递。数据库降速时，发送 ACK 延迟正常也可能伴随收件端延迟上升。

## 一、六服务拓扑与职责边界

`standalone` 由 `posthub` 在单 JVM 内装配六服务，使用 Chronicle 和 Dubbo injvm。`standard` 与 `cluster` 复用六个独立入口，使用远程 Dubbo 和 Consul。后者激活 cluster profile，副本数由部署决定。ops-center 与 ops-cli 独立运行。

```mermaid
flowchart LR
    Client["Client (TCP/WS/HTTP)"] -->|HTTP JSON| API["postdesk\n前台柜台 / 鉴权 / 限流"]
    Client -->|TCP:5148 / WS:5147\nBinary Protobuf| PO["postoffice\n长连接网关 / 路由 / 本地发送"]
    PO -->|INGRESS| K1[("Kafka / Chronicle")]
    K1 --> PM["postmaster\n历史事务定序 / 群扇出 / 在线合帧直推"]
    PM -->|history tx| DB[("PostgreSQL")]
    PM -->|GROUP_FANOUT| GF[("Kafka / Chronicle")]
    GF --> FW["postmaster · 普通群分页扩散"]
    PM -->|DirectPush:5149\nBinary Protobuf| PO
    FW -->|DirectPush:5149\nBinary Protobuf| PO
    PM -->|OFFLINE_PUSH| K3[("Kafka / Chronicle")]
    FW -->|OFFLINE_PUSH| K3
    K3 --> PB["postman\n离线推送 / 五厂商舱壁"]
    API -.Dubbo.-> BIZ["postbook\n名录账簿 / 好友 / 群 / 权限\npostbox 收件箱 / 会话与回执"]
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
    PB <--> R
    BIZ <--> R
```

| 模块 | 定位 | 持久化域 | 深度设计 |
| --- | --- | --- | --- |
| `postdesk` | 前台柜台：C 端 HTTP REST + `/api/server/**` S2S 管理面、本地 HS256 验签、两级限流与展示聚合 | 无（Redis + Dubbo） | [postdesk/docs/DESIGN.md](../../services/postdesk/docs/DESIGN.md) |
| `postbook` | 名录账簿：用户、好友、黑名单、群、收件箱（`postbox`）的会话同步、送达/已读高水位与访问/发送权限 | `business` | [postbook/docs/DESIGN.md](../../services/postbook/docs/DESIGN.md) |
| `postdepot` | 包裹仓：对象存储封装（S3 / Local）、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理 | `business` + ObjectStorage | [MEDIA_STORAGE.md](MEDIA_STORAGE.md) |
| `postoffice` | 邮局大厅：TCP/WS 长连接网关、本地发送接入、在线路由、登录租约、直连推流接收端（`:5149`） | 无（Redis + Queue） | [postoffice/docs/DESIGN.md](../../services/postoffice/docs/DESIGN.md) |
| `postmaster` | 邮局局长：`INGRESS` 跨会话批处理、历史事务内批量定序提交（`commitBatch`）、已提交读视图查询、群写/读扩散分级、撤回叠加层、多通道合帧直推 `postoffice` 与 `OFFLINE_PUSH` 生产 | `business,history` | [postmaster/docs/DESIGN.md](../../services/postmaster/docs/DESIGN.md) |
| `postman` | 邮递员：独立离线推送服务、纯 Redis 租约状态机、五厂商并发舱壁与设备 Token 治理 | 无（Redis + Queue） | [postman/docs/DESIGN.md](../../services/postman/docs/DESIGN.md) |
| `infra-state` | Redis Cluster 状态运行时、零 `CROSSSLOT` 批处理、类型化缓存与集群启动守卫 | — | [infra-state/docs/DESIGN.md](../../infra/infra-state/docs/DESIGN.md) |
| `infra-queue` | Kafka / Chronicle 双队列适配、单条毒消息隔离、`.DLT` 快路径与 `SmartLifecycle` 排空 | — | [infra-queue/docs/DESIGN.md](../../infra/infra-queue/docs/DESIGN.md) |

---

## 二、消息确认与故障恢复

| 边界 | 能确认的事实 | 失败与恢复 |
| --- | --- | --- |
| 发送受理 | `postoffice` 收到 INGRESS 发布确认后返回受理 ACK。消费端仍需复核群权限 | ACK 丢失时沿用原 `clientMsgId` 重试。ACK 后群权限拒绝由 `postmaster` 尽力直推 `MESSAGE_SEND_REJECTED`（`ContentType=7004`）向发送方收敛。受理量、持久提交量与拒绝量分别核账 |
| 持久化 | `postmaster` 对持久消息按会话、发送者、客户端消息 ID 核对指纹。同一事务提交序号上界、消息、映射和附件元数据 | 提交前失败回滚。提交后建会话或直推/发布失败，由入站重放恢复原序号、快照与成员版本。同身份不同指纹按冲突处理 |
| 投递 | 单聊提交后经 `OnlineDeliveryDispatcher` 与 `NettyGatewayPushTransport` 合帧直推 `postoffice`，离线目标批量发布 `OFFLINE_PUSH`。普通群由 `postmaster` 消费 `GROUP_FANOUT`，逐页读取群主存储状态与成员版本，NORMAL 且正版本匹配时沿用不可变页，否则拒绝非正常群或与当前成员取交集。超级群按序号拉取 | 历史事务不覆盖直推与队列发布。重放可能重复传输。网关写成功、设备送达 ACK 与用户已读分别记录 |
| 同步 | `postbook` 管理会话与用户水位，`postmaster` 在已提交上界内按可见范围查询历史 | 在线提示丢失后由授权端同步补拉；`deleteConversation` 基于 `deleted_seq` 逻辑隐藏，新消息 `seq > deleted_seq` 自动重现 |

瞬时消息按策略跳过历史提交。批次失败定位和权限重放见 [postmaster](../../services/postmaster/ARCH.md)，分区暂停与恢复见 [infra-queue](../../infra/infra-queue/ARCH.md)。

### 核心能力矩阵

| 能力域 | 核心实现与不变量 |
| --- | --- |
| **历史事务内原子 `seq` 与提交** | `IngressEventListener` 调用 `MessageHistoryRepository.commitBatch`（11 项必需端口契约，无静默默认实现），在历史库本地事务内按会话升序锁定 `im_conversation_sequence`，经无状态 `ConversationSeqAllocator` 依据已提交上界批量分号并同事务提交消息历史、附件与带 `payload_fingerprint` 的幂等映射；`MessageSlotSnapshotSupport` 统一快照还原与防御拷贝，允许未提交空洞，禁止重复、回退与提前暴露 |
| **PostgreSQL 主存储与一致读视图** | PostgreSQL 主存储（19 张业务表 + 5 张历史表 = 24 张生成表）通过 `storage-jdbc` + `storage-postgres` 提供，支持关系型物理拆库。`HistoryQueryService` 依据同一历史读视图的 `findCommittedMaxSeq` 钳制分页上界，并与 `postbook` 共享 `MessagePullBudget` 执行字节与条数预算裁剪 |
| **群扩散分层与超大群通知** | `NORMAL_GROUP` 上限 500（超限事务内自动升 `SUPER_GROUP`），走 `GROUP_FANOUT` + `group_member_epoch` 不可变页缓存与合帧直推；`SUPER_GROUP` 走读扩散 + `SuperGroupSeqNudgeService` 节流与游标轮转提示 |
| **统一二进制协议与连接隔离** | TCP/WS 共享 `message_protocol.proto`；`MessageHandlerRegistry` 启动期重复命令 fail-fast；`ConnectionManager` 四阶段提升与 `LocalConnectionRegistry` 1024 分片锁；`BusinessMessageExecutor` 三池隔离（独立 `authExecutor`、`statusExecutor` 默认 `clamp(CPU*4, 16, 128)`、按连接分片有序池）；`MessageSendPipeline.forGateway` / `forDurableRecovery` 双工厂与在线路由 TTL 600s + `RouteHeartbeatBuffer` 分片抖动批刷 |
| **群拒收收敛** | 消费侧复核群发送权限。拒收结果按发送者写入 Redis HASH，每次写入续期 7 天。发送方通过 `POST /api/im/conversations/{conversationId}/send-status` 核对，历史与拒收记录均未命中时保持 `PENDING`。 |
| **无状态鉴权、限流与权限分离** | HS256 IM Token（双密钥轮换）+ Redis `HMGET` 单 RTT 撤销校验；`ApiRateLimitFilter` 验签后才放宽共享出口 IP 限额；`postdesk` 全部 Dubbo 引用禁自动重试并对只读热查询设 `actives=100`；`ConversationPermissionServiceImpl` 保持实时 fail-closed 零正授权缓存（`canAccess` 零冗余查库），`IngressEventListener` 批量复核群发送权限并通过 `IngressSendRejectionNotifier` 收敛 ACK 后群拒收；拒收记录按 sender 存入 Redis HASH（7 天 TTL），历史查询按 ID 批量补回，版本化授权缓存归 `postbook` |
| **会话同步、高水位与消息变更** | `ConversationVersionCursor` + `appendBatch` 批量版本日志；单聊仅在 `seq == 1` 建行，普通群建群/入群事务内建行，`deleteConversation` 基于 `deleted_seq` 逻辑隐藏；`uc:s:<uid>:<cid>` 单 HASH 仅维护 `r`/`d`（7 天 TTL），未读数按会话级 `conv:pubState` 与 `max(0, maxSeq - max(readSeq, minSeq))` 计算；`ReadSeq`/`DeliverySeq` 走 `ShardedAsyncBatchWriter` 微批合写（单 writer 停机上限 5s 匹配 30s 优雅停机）；`PostCommitCacheInvalidator` 依赖最小 `CacheInvalidationRegion` 契约 |
| **直连推流与离线推送舱壁** | `postmaster` 内置 `OnlineDeliveryDispatcher` 与 `NettyGatewayPushTransport`，支持多连接、64 条二进制合帧与断链、超时分离熔断，按路由直推 `postoffice`，瞬态/熔断失败按 `needOfflinePush` 门控直接转 `OFFLINE_PUSH` 兜底。`postman` 使用独立双池，按厂商限制并发，处理结果不确定的尝试并摘除失效 Token |
| **队列与构建门禁** | Kafka 集群 3 主 + 3 DLT = 6 个 topic（`ingress`/`group-fanout`/`offlinepush` 各 64 分区）、`CooperativeStickyAssignor`、`BatchMessageProcessingException(index)` 单条入 `.DLT`、`IdGenerator` 混入 Pod 熵；Gradle 9 项架构边界、代码规范与错误契约门禁 |

### 核心架构决策（ADR）

| 决策 | 结论 | 理由与边界 |
| --- | --- | --- |
| 会话身份与分区路由 | **采用** | 复用规范 `ConversationId`（`s:`/`g:`/`n:`/`ng:`）作为逻辑流身份与 `INGRESS` 分区键，不另建独立 Channel 表或身份模型 |
| Kafka 调度 + 历史事务定序 | **保留** | 分离可靠接入调度与最终持久化裁决；`commitBatch` 本地事务为唯一序号与内容真相源 |
| `postmaster` 无状态部署 | **保留** | 无本地权威状态，简化水平扩缩、重启与故障切换 |
| 物理 Channel Leader / 内存权威 `seq` / 自研 Raft | **不采用** | 与历史事务定序模型重复，显著增加选主、脑裂与一致性维护成本 |
| 跨会话微批、分级群扩散与历史库幂等 | **保留** | 移除按消息粒度的 Redis `send-inbox` / `ingress-inbox` / `delivery-dedup` 临时键；由 `postmaster` `commitBatch` + `im_message_id_mapping` 唯一裁决幂等与冲突，`postoffice` 进程内 `LocalDeliveryDedupStore` 去重 |
| 在线控制通知与离线恢复 | **采用** | 已读和单聊送达从 `read-snapshots` 恢复，撤回按会话拉取 `mutations`，受理后状态用 `send-status` 核对。 |
| `DELIVERY_ADVANCED` 微批直推 | **保留** | 仅适用于规范单聊 `s:`（群聊与通知不上报设备送达，网关直接以 `INVALID_PARAM` 拒绝）；`DeliveryNotificationBatchDispatcher` 50ms 微批合并 + 尽力在线直推；热水位写入 `uc:s:<uid>:<cid>` 的 `d` 字段，恢复下界异步写入 `im_user_conversation_sync_point.delivered_seq`，离线发件人通过 `/read-snapshots` 聚合的 `peerDeliveredSeq` 收敛 |
| Transactional Outbox / 热点隔离 | **条件性** | 先实测提交后耗时、锁等待与 `INGRESS` lag；缺乏瓶颈证据前不提前引入 |
| 物理历史分片 / 在线 Logical Slot 扩分区 | **按需演进** | 优先验证 PostgreSQL 单集群与分区/Citus 容量，再决定是否实施跨分片路由或在线迁移协议 |

### 状态与链路治理铁律

1. **四层状态归属模型**：
   - **L0 连接/进程本地态**：如 `connectionId` 级投递去重，严禁写入 Redis。
   - **L1 集群路由与会话热态**：采用单槽紧凑 Key/Hash（如 `uc:s:<uid>:<cid>`），禁止按消息线性新增 Key。
   - **L2 持久权威真相源**：主存储 `im_message_history`、`im_message_id_mapping`、`im_user_conversation_sync_point`（含 `delivered_seq`）等。
   - **L3 跨节点低频协调态**：登录 lease、Token 撤销、定时任务锁，严禁放入每条普通消息同步必经路径。
2. **唯一幂等裁决点**：持久消息幂等与指纹冲突由 `postmaster` 历史库事务内 `im_message_id_mapping`（配合确定性 `serverMsgId`）唯一裁决；严禁在网关或消费端叠加热路径分布式两阶段租约状态机。
3. **数据面与控制面语义**：
   - **持久消息流**：历史事务 + `postmaster` 直推 `postoffice` / `OFFLINE_PUSH`。
   - **撤回变更叠加层**：`im_message_mutation` 提供离线增量同步与历史覆盖；撤回通知尽力在线直推。
   - **单调状态水位与控制通知**：`CHAT_READ` / `CHAT_DELIVERY` / `CHAT_REVOKE` / `MESSAGE_SEND_REJECTED` 均改为尽力在线直推；`uc:s:<uid>:<cid>` 单 HASH 仅维护 `r`（`readSeq`）与 `d`（会话级单值 `deliveredSeq`），统一 7 天 TTL；未读数统一读取会话级 `conv:pubState`（群校验成员版本区间，冷态回源历史 `findMaxPersistedSeq`）按 `max(0, maxSeq - max(readSeq, minSeq))` 计算。
   - **单聊送达恢复边界**　Redis 推进成功后异步写库至 `im_user_conversation_sync_point.delivered_seq`。默认 15ms 是聚批等待，停机时每个 writer 最多等待 5s 排空。排队、慢库和重试均可延长落库时间。进程在提交前崩溃且 Redis 热态随后丢失时，快照只能恢复到已提交水位。同水位重试可补写，未重试时可能持续低估。
   - **授权与路由时点**　群接收校验独立于发送权限缓存，每次扇出页校验直接查群。校验后至网关写出仍有并发变更窗口。`RedisOnlineRouteService` 不保留进程内正向路由缓存，所有路由读写直连 Redis 单一真相。
4. **性能回归预算基线（CI/压测防回退红线）**：消息发送 / 入站 / 在线投递主热路径每消息新增临时 Redis Key 为 `0`（不混淆 HTTP 写接口幂等 `idem:api:*` 与 `postman` 离线推送状态机 `push_state:*`）；单聊纯收发 Redis 命令 `≤ 14 cmds/msg`；含 `CHAT_DELIVERY` `≤ 20 cmds/msg`。

---

## 三、百万 DAU 容量模型与生产拓扑基线

**验收状态**　下表为高在线率规划目标。副本范围取自 [Helm 百万 DAU 配置](../../../distro/helm/cheeseim/values-million-dau.yaml)，[部署模板](../../../distro/helm/cheeseim/templates/deployment.yaml#L12)对开启 HPA 的服务省略固定副本数。实际容量需按部署时的有效配置验收。

网关接收时间经内部 `ProtoQueueMessage` 传递，独立于客户端协议和发送指纹。集群采样与核账口径见[观测指标](../../../docs/OBSERVABILITY.md#受理与端到端样本)。

| 维度 | 百万 DAU 目标 | 集群基线配置 |
| --- | --- | --- |
| 日活 / 峰值在线 | 100 万 DAU / 20–30 万 PCU（26–39 万长连接） | `postoffice` `StatefulSet` 12 副本，HPA 关闭，单节点接入上限配置为 10 万 |
| 消息上行 / 投递 | 2k–5k msg/s 上行 / 1w–5w delivery/s | `postmaster` 6–12 副本（`ingress`/`group-fanout` 各 64 分区，集群配置中各监听器默认并发 8） |
| 离线推送 | 3k–15k push/s（~30% 离线） | `postman` 4–8 副本（`offlinepush` 64 分区，监听器并发 8），[每实例单厂商默认 64 个许可](../../infra/config/src/main/resources/modules/postman.yml#L17) |
| 控制面与业务 | 5w/s 重连风暴 / 1w–3w 控制面请求/s | `postdesk` 6–16 副本，`postbook` 6–16 副本，`postdepot` 4–12 副本 |
| Redis Cluster | 约 12–18 GB 活跃内存（`uc:s:<userId>:<conversationId>` 单 HASH 仅含 `r`/`d` + `conv:pubState`/路由；单消息零临时 `idem:*` 键） | 建议 32–64 GB 级 Redis Cluster（全仓零 `CROSSSLOT`） |
| 数据库与代理 | 日增 5,000 万条消息 / 月增 15 亿行 | PostgreSQL 前置 PgBouncer Transaction Pooling + 32 路分区或 Citus（见 [STORAGE.md](STORAGE.md)） |

**实测边界**：Linux Epoll 环境下的 **5w / 10w** `bootstrap-all` 单机基线已登记，**5w → 10w → 20w → 30w → 50w** `standard` / `cluster` 阶梯及完整复杂业务混合场景待实测，详见 [BENCHMARKS.md](BENCHMARKS.md) 与 [CAPACITY_PLAN.md](../../perf/CAPACITY_PLAN.md)。

### 热路径资源预算基线

| 预算项 | 上限 | Linux 实测（`bootstrap-all` 单机，`4f497b01`） |
| --- | ---: | --- |
| 单消息新增临时 Redis Key | `0` 个（禁止按消息线性写入 `idem:*` 临时键） | **`0` 个**（仅用户/会话常驻键，见 [BENCHMARKS.md](BENCHMARKS.md)） |
| 单聊纯收发 Redis 命令 | `≤ 14 cmds/msg` | **`3.77 cmds/msg`**（`S0_nodeliv`） |
| 单聊含 `CHAT_DELIVERY` Redis 命令 | `≤ 20 cmds/msg` | **`7.26 cmds/msg`**（`S0_deliv`） |

---

### 集群验收范围

入站消费位点、会话跨页恢复与离线末条发现按 [CAPACITY_PLAN.md](../../perf/CAPACITY_PLAN.md) 执行独立验收（覆盖单聊、普通群零送达、超级群读扩散、多页同步与真实集群）。

- **负载与长稳**　分别验证高在线和高扇出。按实际 TCP / WS 比例阶梯加压，记录目标稳态、峰值回落和 24 小时持续运行结果。将普通群规模和多设备数纳入投递量估算。
- **故障恢复**　在隔离集群逐项演练 Kafka 多 Broker 切主与分区重平衡、Redis Cluster 切换、历史库降速和网关中断。恢复后核对消费位点、重复发布、积压消退与水位回写。
- **业务对账**　压测端独立保存消息身份、发送时成员快照与应收设备，分别核对队列受理、历史可读、设备接收和已读。按场景报告漏收、越权、重复可见、序号复用及未解释差异。

## 四、待验项与演进条件

| 风险 | 验证方法 | 判断依据 |
| --- | --- | --- |
| 热会话拖慢同批冷会话 | 分别以集中、分散和混合流量压测，注入历史库降速再恢复 | 同时观测锁等待、实际批大小、INGRESS lag 与端到端 P99。`history_persist` 已包含在 `postmaster_orchestrate` 内。先核对批大小与连接预算 |
| 提交后中断或重复发布 | 在历史提交后、下游发布后分别中断消费者并重放，覆盖群成员变更 | 同一身份只有一条可见历史，序号和原成员版本不变，越权用户无法补拉 |
| 最后一条消息无法通过同步发现 | 禁用在线提示，停止后续发送，在用户水位回写前中断进程，分别测试保留和清空 Redis 后的重连 | 授权端能通过正常同步发现并拉取末条。若仅指定会话查询成功，仍须排查会话发现路径 |
| PostgreSQL 拆库与故障恢复 | 在隔离环境验证业务库与独立历史库同一 PITR 时间点恢复、跨库恢复顺序与故障切换 | 记录两域恢复证据；单机隔离 PostgreSQL 回归不能外推为多机容量 |

新增广播索引、独立重试主题或读副本前，需先复现现有路径的瓶颈并验证故障恢复。

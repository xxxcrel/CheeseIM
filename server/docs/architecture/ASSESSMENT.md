# CheeseIM 服务端架构全景与容量评估

> 范围：`server/` 全模块（20 个子模块，Java 25 + Spring Boot 4.2 + Dubbo 3 + Gradle 9 + PostgreSQL 主存储（可扩展 MySQL / MongoDB）+ S3 / Local 对象存储 + Redis + Kafka + Consul）
> 专题入口：存储与分片运维见 [STORAGE.md](STORAGE.md)，媒体与对象存储架构见 [MEDIA_STORAGE.md](MEDIA_STORAGE.md)，实测压测基线见 [BENCHMARKS.md](BENCHMARKS.md)，各模块边界见对应 `ARCH.md`，核心机制深度设计见各模块 `docs/DESIGN.md`。

---

**本轮重构**　[S3/S2 执行单](MESSAGE_CONVERGENCE_PLAN.md) 已完成发送身份收敛与历史本地事务原子提交切换：`INGRESS` 消费直接在同一历史事务内锁定序列表并原子提交消息历史、附件与映射，已移除独立 `HISTORY` 队列及 Redis 号段缓存。历史压测基线数据与此前独立验收结论均按原版本口径保留。

## 一、七服务拓扑与职责边界

```mermaid
flowchart LR
    Client["Client (TCP/WS/HTTP)"] -->|HTTP JSON| API["postdesk\n前台柜台 / 鉴权 / 限流"]
    Client -->|TCP:5148 / WS:5147\nBinary Protobuf| PO["postoffice\n长连接网关 / 路由 / 本地发送"]
    PO -->|INGRESS| K1[("Kafka / Chronicle")]
    K1 --> PM["postmaster\n历史事务定序 / 群扇出"]
    PM -->|history tx| DB[("PostgreSQL (Pluggable Storage)")]
    PM -->|DELIVERY / GROUP_FANOUT| K2[("Kafka / Chronicle")]
    K2 --> PMN["postman\n纯内网在线投递 / 控制事件补偿"]
    PMN -->|DirectPush:5149\nBinary Protobuf| PO
    PMN -->|OFFLINE_PUSH| K3[("Kafka / Chronicle")]
    K3 --> PB["postbox\n离线推送 / 五厂商舱壁"]
    API -.Dubbo.-> BIZ["postbook\n名录账簿 / 好友 / 群 / 会话 / 权限"]
    API -.Dubbo.-> DEP["postdepot\n包裹仓 / 媒体对象 / 缩略图"]
    DEP --> OBJ[("Object Storage (S3 / Local)")]
    DEP --> DB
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

## 二、已落地核心能力矩阵

| 能力域 | 核心实现与不变量 |
| --- | --- |
| **历史事务内原子 `seq` 与提交** | `IngressEventListener` 调用 `MessageHistoryRepository.commitBatch`，在历史库本地事务内按会话升序锁定 `im_conversation_sequence`（或 Mongo `conversation_sequence`），经无状态 `ConversationSeqAllocator` 依据已提交上界批量分号并同事务提交消息历史、附件与带 `payload_fingerprint` 的幂等映射；允许未提交空洞，禁止重复、回退与提前暴露 |
| **可扩展存储与一致读视图** | PostgreSQL 主实现通过 `storage-jdbc` + `storage-postgres` 提供，`cheeseim.storage.type` + `enabled-domains` 支持 MySQL 8.0+、MongoDB（副本集多文档事务）与关系型物理拆库。`HistoryQueryService` 依据同一历史读视图的 `findCommittedMaxSeq` 钳制分页上界，消除异步落盘滞后与伪缺口猜测 |
| **群扩散分层与超大群通知** | `NORMAL_GROUP` 上限 500（超限事务内自动升 `SUPER_GROUP`），走 `GROUP_FANOUT` + `group_member_epoch` 不可变页缓存与 1,000 条合批写扩散；`SUPER_GROUP` 走读扩散 + `SuperGroupSeqNudgeService` 节流与游标轮转提示 |
| **统一二进制协议与连接隔离** | TCP/WS 共享 `message_protocol.proto`；`LocalConnectionRegistry` 1024 分片锁 + 锁外远端 I/O；`BusinessMessageExecutor` 三池隔离（独立 `authExecutor` 隔离重连风暴、`statusExecutor` 隔离状态命令、按连接分片有序池保序 `CHAT_SEND`）；在线路由 TTL 600s + `RouteHeartbeatBuffer` 分片抖动批刷 |
| **无状态鉴权、限流与权限分离** | HS256 IM Token（双密钥轮换）+ Redis `HMGET` 单 RTT 撤销校验；`ApiRateLimitFilter` 验签后才放宽共享出口 IP 限额；`postdesk` 全部 Dubbo 引用禁自动重试并对只读热查询设 `actives=100`；`ConversationPermissionServiceImpl` 保持实时 fail-closed 零正授权缓存，`GroupMessageSendPermissionServiceImpl` 与 `IngressEventListener` 提供短 TTL 发送权限 L1/L2 缓存 |
| **会话同步、高水位与控制流** | `ConversationVersionCursor` + `appendBatch` 批量版本日志；`ReadSeq`/`DeliverySeq`/`UserMaxSeq` 走 Redis Lua + `ShardedAsyncBatchWriter` 微批合写（单 writer 停机上限 5s 匹配 30s 优雅停机）；活跃群部分已读免扫历史库；`ControlEventDeliveryScheduler` 16 桶并发批量 `claimBatch`/`markDeliveredBatch` 并复用预加载路由 |
| **直连推流与离线信箱舱壁** | `NettyGatewayPushTransport` 支持多连接、64 条二进制合帧与断链、超时分离熔断。`DeliveryEventListener` 将可重试失败项按目标键重新追加到投递队列，重试项可能晚于后续消息到达。`postbox` 使用独立双池，按厂商限制并发，处理结果不确定的尝试并摘除失效 Token |
| **队列与构建门禁** | Kafka 集群 `64/128` 分区、`CooperativeStickyAssignor`、`BatchMessageProcessingException(index)` 单条入 `.DLT`、`IdGenerator` 混入 Pod 熵；Gradle 依赖图、包所有权与边界门禁 |

---

## 三、百万 DAU 容量模型与生产拓扑基线

**验收状态**　下表为高在线率规划目标。副本范围取自 [Helm 百万 DAU 配置](../../../distro/helm/cheeseim/values-million-dau.yaml)，[部署模板](../../../distro/helm/cheeseim/templates/deployment.yaml#L12)对开启 HPA 的服务省略固定副本数。实际容量需按部署时的有效配置验收。

**优先整改**　P0-01 入站消费位点与 P0-02 会话创建/恢复已通过专项验收；[第三轮独立复验](P0_02_ACCEPTANCE_REVIEW.md) §11 解除 S01 候选饥饿阻断。原始同步点 keyset 与持久 CAS 续扫替代动态优先级提案，单请求至多 400 项/200 补建，仍有全轮扫描与检查点成本；专项通过不代表生产容量通过。P0-06、P0-03、P0-04、P0-05、P0-07 在原链路的本地结果与集群待验项分别记录。详见[百万 DAU 整改与验收计划](MILLION_DAU_REMEDIATION.md#work)。

P0-06 网关接收时间通过内部 queue.proto 封装传递，客户端协议及发送指纹独立于内部元数据。已有本地回归，实际集群采样与对账待验收。编码和采集边界见 [观测指标](../../../docs/OBSERVABILITY.md#受理与端到端样本)。

| 维度 | 百万 DAU 目标 | 集群基线配置 |
| --- | --- | --- |
| 日活 / 峰值在线 | 100 万 DAU / 20–30 万 PCU（26–39 万长连接） | `postoffice` `StatefulSet` 12 副本，HPA 关闭，单节点接入上限配置为 10 万 |
| 消息上行 / 投递 | 2k–5k msg/s 上行 / 1w–5w delivery/s | `postmaster` 6–8 副本（`ingress`/`group-fanout` 各 64 分区），`postman` 8–16 副本（`delivery` 128 分区），集群配置中各监听器默认并发 8 |
| 离线推送 | 3k–15k push/s（~30% 离线） | `postbox` 4–8 副本（`offlinepush` 64 分区，监听器并发 8），[每实例单厂商默认 64 个许可](../../infra/config/src/main/resources/modules/postbox.yml#L17) |
| 控制面与业务 | 5w/s 重连风暴 / 1w–3w 控制事件/s | `postdesk` 6–16 副本，`postbook` 6–16 副本，`postdepot` 4–12 副本，`ControlEventDeliveryScheduler` 16 桶并发批处理 |
| Redis Cluster | 28–38 GB 活跃内存（`uc:*` ~18 GB + 送达/路由/去重） | 建议 64–96 GB 级 Redis Cluster（6–8 主分片 × 16 GB，全仓零 `CROSSSLOT`） |
| 数据库与代理 | 日增 5,000 万条消息 / 月增 15 亿行 | PostgreSQL 前置 PgBouncer Transaction Pooling + 32 路分区或 Citus（见 [STORAGE.md](STORAGE.md)）；扩展存储引擎按对应分片/分区基线部署 |

**实测边界**：当前已完成单机 10,000 TCP（PostgreSQL 17 `bootstrap-all` 与 6 微服务 MongoDB）及单机分布式集群 4 项 Chaos 演练（详见 [BENCHMARKS.md](BENCHMARKS.md)）；独立多机 Linux Epoll 10w–30w/1M 混合长压待生产硬件环境验收。

---

## 四、面向千万 DAU 的增量扩展路径

以下扩展点均预留在既有接口边界内，升级无需推翻六服务拓扑或线协议：

1. **万人超级群 O(网关数) 广播**：在 `LocalConnectionRegistry` 新增 `groupId -> Set<connectionId>` 本地订阅索引，`SuperGroupSeqNudgeService` 切换为向在线网关节点广播单帧 `GROUP_NUDGE`，将通知复杂度从 `O(成员数)` 降至 `O(网关数)`。
2. **Redis 三域物理隔离与键压缩**：按 Route/Lease、Seq/Inbox、ConversationState 拆分为三套独立 Redis Cluster；将单用户单会话 3 个独立 `uc:*` key 合并为单 Hash 降低约 60% 键元数据开销。
3. **读写分离与冷历史对象存储归档**：在 `StorageJdbcDataSourceFactory` 接入只读副本 `RoutingDataSource` 承接重连全量同步与历史回溯；按 `conversation_id` 横向扩 Citus 分片，并经离线归档任务将超期不可变历史沉降对象存储（Parquet/S3）。
4. **独立延迟重试主题**：Kafka 分区扩至 128/256 并新增独立 `DELIVERY_RETRY` 延迟主题，进一步隔离异常网关恢复期对主 `DELIVERY` 队列尾延迟的影响。

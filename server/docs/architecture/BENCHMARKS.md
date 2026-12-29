# CheeseIM 服务端压测基线与测试计划

> 执行计划与验收口径见 [server/perf/CAPACITY_PLAN.md](../../perf/CAPACITY_PLAN.md)，Go TCP 压测套件见 [server/perf/tcp-1w/README.md](../../perf/tcp-1w/README.md)，k6 与 Chaos 入口见 [server/perf/README.md](../../perf/README.md)。
> 口径：本账本仅收录 Linux Epoll 环境下 5w / 10w 及以上实测数据；单机或受限形态实测结果不得线性外推为多机集群容量。

---

## 一、测试口径与热路径预算

主存储为 PostgreSQL + Redis + Kafka / Chronicle：

- **单聊（`s:<min>:<max>`）**：支持设备送达回执 `CHAT_DELIVERY` 与已读回执 `CHAT_READ`。送达水位写入单槽 HASH `uc:s:<uid>:<cid>`（字段 `d:<deviceId>`）与 `im_device_conversation_delivery`，在线经 50ms 微批尽力直推，离线发件人通过 `/read-snapshots` 返回 `peerDeliveredSeq` 收敛，不写入 `im_control_event`。
- **普通群（`g:`）**：写扩散投递、授权历史补拉、缺口修复与按活跃读者比例合并上报的前台 `CHAT_READ`；无设备送达回执（网关对非单聊 `CHAT_DELIVERY` 返回 `1001 INVALID_PARAM`，`im_device_conversation_delivery` 群行数为 `0`）。
- **超级群（`ng:`）与通知（`n:`）**：超级群采用读扩散、`SEQ_NUDGE` 游标轮转提示与授权补拉；均无设备送达回执。

### 热路径资源预算红线

| 预算项 | 上限 | Linux 实测 |
| --- | ---: | --- |
| 单消息新增临时 Redis Key（不含 HTTP `idem:api:*` 与 `postbox` `push_state:*`） | **`0` 个** | 待实测 |
| 单聊纯收发 Redis 命令 | **`≤ 14 cmds/msg`** | 待实测 |
| 单聊含 `CHAT_DELIVERY` Redis 命令 | **`≤ 20 cmds/msg`** | 待实测 |
| `CHAT_DELIVERY` 写入 `im_control_event` 行数 | **`0` 行** | 待实测 |
| 群会话写入 `im_device_conversation_delivery` 行数 | **`0` 行** | 待实测 |

---

## 二、Linux 5w / 10w 实测基线汇总

| 档位 | 部署形态 | 环境与拓扑（Linux Epoll） | 负载模型（单聊 / 混合） | 吞吐与守恒 | AUTH / ACK / E2E P99 | 资源与极限备注 |
| --- | --- | --- | --- | --- | --- | --- |
| **5w TCP** | `bootstrap-all` | Linux x86_64，单 JVM + Chronicle 8p + PG + Redis | 待测（纯连接心跳 + 单聊阶梯 + 复杂混合） | 待实测 | 待实测 | 若触及单 JVM 内存/GC 或队列上限须注明极限值 |
| **5w TCP** | `standalone` | Linux x86_64，7 独立单实例 JVM + 单节点 Kafka / PG / Redis / Consul | 待测（纯连接心跳 + 单聊阶梯 + 复杂混合） | 待实测 | 待实测 | 记录单实例 Redis/PG/直推/单机 RSS 瓶颈 |
| **5w TCP** | `cluster` | 多机 Linux Epoll，独立压测机 + 多副本集群 + PgBouncer + Redis Cluster + 3-Broker Kafka | 待测（纯连接心跳 + 单聊阶梯 + 复杂混合） | 待实测 | 待实测 | 作为集群多档扩容起点基线 |
| **10w TCP** | `bootstrap-all` | Linux x86_64，单 JVM + Chronicle 8p + PG + Redis | 待测（连接上限探测 + 稳态单聊/混合） | 待实测 | 待实测 | 达单节点 `max-connections=100,000` 物理上限，注明极限吞吐与首超线指标 |
| **10w TCP** | `standalone` | Linux x86_64，7 独立单实例 JVM（服务端与压测端拆机）+ 单节点中间件 | 待测（单实例连接上限探测 + 稳态单聊/混合） | 待实测 | 待实测 | 达单 `postoffice` 节点上限，注明单线程 Redis / 单库 PG 瓶颈 |
| **10w TCP** | `cluster` | 多机 Linux Epoll，独立压测集群 + 多副本集群 | 待测（稳态单聊 + 群扩散 + 复杂混合） | 待实测 | 待实测 | 记录单节点容量与集群横向扩展效率 |

---

## 三、三部署形态能力边界与瓶颈说明

三种运行形态（`cheeseim.runtime.mode`）的架构差异决定了各自的容量天花板与有效测试档位：

| 部署形态 | 内部通信与中间件 | 适用阶梯档位 | 理论连接上限 | 核心瓶颈与停测注明要求 |
| --- | --- | --- | ---: | --- |
| **`bootstrap-all`**（`all-in-one`） | 单 JVM 装配 7 服务、Chronicle Queue（默认 8 分区）、Dubbo `injvm`、单 PG（默认池 32）+ 单 Redis | **5w → 10w**（20w+ 不适用） | **10w**（单网关默认上限） | 1. 单 `LocalConnectionRegistry` 默认上限 `100,000`，单 JVM 共享堆/堆外内存与 GC 停顿域；<br>2. Chronicle 绑定单机本地盘且 8 分区无法水平扩容，无跨节点 `DirectPush` 与 Kafka 重平衡路径；<br>3. 单会话写入与投递受单分区串行化及单连接 Lettuce 约束。<br>**注明规则**：压测到任一极限（连接上限、延迟越线、GC 停顿或队列积压）时停止升档，显式记录实测极限连接数、极限吞吐与首个超线组件。 |
| **`standalone`**（拆分单实例） | 7 独立 JVM 各 1 实例、Consul 单节点、远程 Dubbo、跨进程 Netty `DirectPush`（`:5149`）、单 Broker Kafka（`RF=1`）、单 PG（默认 `postmaster=20` / `postbook=16` / `postman=12`）+ 单 Redis | **5w → 10w**（20w+ 转 `cluster`） | **10w**（单 `postoffice` 上限） | 1. **单网关天花板**：单 `postoffice` 受 `max-connections=100,000`、单 JVM 内存与心跳批刷（60s / `20,000` 批）约束；<br>2. **单线程 Redis 瓶颈**：无 Redis Cluster 分片，路由批查（`findByUsers`）、`uc:s` 更新、单聊送达与群前台已读全部汇集单线程 Redis 与共享 Lettuce 连接，高扇出群与混合已读场景下最先饱和；<br>3. **单实例 PG 与连接池**：无 PgBouncer/分片，多进程共享单库 `max_connections`、WAL 与热点行锁；<br>4. **单节点 Kafka / Consul 与单进程消费**：单 Broker 吞吐、单 `postman -> postoffice` 直推吞吐与单 IP Consul `http_max_conns_per_client` 限流；同机部署时 7 JVM 底噪与压测端争抢 CPU/内存。 |
| **`cluster`**（生产多副本集群） | 多机 Linux Epoll、多副本无状态服务 + `postoffice` StatefulSet（单节点建议 `5w–8w` 稳态预算）、3+ Broker Kafka（`RF=3`，`64/128` 分区）、Redis Cluster（多主分片、零 `CROSSSLOT`）、PostgreSQL + PgBouncer + 业务/历史拆库 + 32 路分区或 Citus | **5w → 10w → 20w → 30w → 50w** | **按节点水平扩展**（本计划验证至 **50w**） | 重点观测 20w→50w 扩容拐点：Redis Cluster 单槽热点与跨节点路由查询、PostgreSQL 历史表 WAL/分区锁争用（30w–50w 切 Citus 或多历史分片）、Kafka 热点会话分区偏斜、`postoffice` 跨节点重连风暴与 `postdesk` 增量同步放大。 |

---

## 四、Linux 阶梯式测试计划总览（5w → 10w → 20w → 30w → 50w）

详细环境准入、资源采样、中止线、核账命令与分场景参数见 [CAPACITY_PLAN.md](../../perf/CAPACITY_PLAN.md)。

| 阶梯档位 | `bootstrap-all` | `standalone` | `cluster` | 核心验证维度 |
| --- | --- | --- | --- | --- |
| **5w 连接** | 执行（单机基线） | 执行（单实例基线） | 执行（集群起步基线） | 纯连接心跳、单聊稳态/阶梯、普通群无送达写扩散+前台已读、超级群读扩散、复杂业务混合（C-5w） |
| **10w 连接** | 执行至极限并注明上限 | 执行至瓶颈并记录瓶颈分解 | 执行（双网关起） | 10w 建连与心跳内存模型、单聊/群扇出稳态、单实例极限边界定位、复杂业务混合（C-10w） |
| **20w 连接** | 不适用（超单 JVM 上限） | 不适用（超单 `postoffice` 上限） | 执行（4–6 网关） | 多网关路由均衡、30min 长稳、单节点故障切换、复杂业务混合（C-20w） |
| **30w 连接** | 不适用 | 不适用 | 执行（6–8 网关） | 高在线 + 高扇出并发、重连风暴（2w–3w conn/s）、历史大底表混合读写、复杂业务混合（C-30w） |
| **50w 连接** | 不适用 | 不适用 | 执行（8–12 网关） | 峰值连接与线性扩容效率、5w/s 重连风暴、长稳（6h+）、故障恢复与复杂业务混合（C-50w） |

---

## 五、复杂业务混合测试覆盖概要

各有效档位均须覆盖**复杂业务混合场景（Complex Mixed-Business）**，完整配比与验收口径见 [CAPACITY_PLAN.md §4](../../perf/CAPACITY_PLAN.md#complex-mixed)：

1. **多协议接入**：TCP + WebSocket 双协议并发（基准比例 70% TCP / 30% WS），叠加不同载荷尺寸（64B–16KiB）。
2. **多端与离在线混合**：单设备与双端多设备用户（30% 用户同时在线双端，核对跨端回显与同端互踢）；25% 目标离线，触发 `postman -> OFFLINE_PUSH -> postbox`（模拟厂商端，零 DB 依赖）及重连增量同步恢复。
3. **全会话类型与回执语义**：
   - 单聊（含 10% 热点会话）：开启 `CHAT_DELIVERY`（验证单槽 `uc:s` `d:<deviceId>`、在线直推、离线 `peerDeliveredSeq` 收敛与 `im_control_event(type=5)=0`）+ 单聊已读；
   - 普通群（50–500 人写扩散）：强制 `groupDeliveryAckAttempted=0`、`pg_group_delivery_rows=0`，叠加 10%–30% 前台活跃读者合并 `CHAT_READ`；
   - 超级群（1,000–5,000+ 人读扩散）：零写扩散帧、零设备送达，验证 `SEQ_NUDGE` 全覆盖 + 分页补拉 + 授权已读。
4. **控制面与状态跃迁叠加**：压测期间并发穿插消息撤回（`im_control_event` 必达 Outbox）、加群/退群/踢人（`membership_version` 递增、已踢成员 fail-closed 及 L1 缓存窗内 ACK 后群拒收 `7004` 收敛）、媒体附件预签名元数据链路（`postdepot`）、历史深分页补拉与局部（5%–10%）断线重连扰动。
5. **统一验收红线**：发送达成率 ≥ 99%、AUTH ≥ 99.9%、Broker ACK P99 ≤ 200ms、在线 E2E P99 ≤ 500ms、PostgreSQL 历史与映射 100% 双向守恒、`dup_seq=0`、`groupDeliveryAckAttempted=0`、`pg_group_delivery_rows=0`、越权/重复可见/未知响应均为 `0`、Redis 零淘汰且满足热路径命令预算。

---

### 20.3 P0-1 / P0-2 优化后同口径复测（2026-12-29）

在隔离本地 PostgreSQL 17.4 + Redis 7.4.2 + `bootstrap-all-1.0.0.jar`（`-Xms2g -Xmx4g -XX:MaxDirectMemorySize=1g -XX:+UseG1GC -XX:MaxGCPauseMillis=50`、Chronicle 8 分区、64B 载荷）下，对 **P0-1**（群前台 `CHAT_READ` 单次 Redis RTT `advanceReadWithinHotMax` + 实时 open-epoch 授权跳过 `im:conv:detail`）与 **P0-2**（`RedisOnlineRouteService.findByUsers` 2s 有界正向 L0 路由缓存 + `DeliveryEventListener` 失效自愈）执行同口径回归复测：

| 批次 | 状态 | 送达 / 预期 | ACK P99 (ms) | E2E P99 (ms) | 最差 5s E2E P99 | Redis `cmds/deliv` | Redis `HGETALL` | PG 守恒 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `warmup` (2k direct, 4k/s) | FAIL (冷启动) | 59,520 / 59,520 | 1,460 | 2,650 | 2,800 | 12.46 | 12,686 | PASS |
| `S0` (2k direct, 10k/s) | FAIL (ACK 260ms) | 219,900 / 219,900 | 260 | 470 | 605 | 12.31 *(原 14.24)* | 22,008 | PASS |
| `G3_10` (10×500 @ 10/s) | **PASS** | 2,989,010 / 2,989,010 | 22–36 | 108–330 | 480 | 5.14 *(原 6.10)* | 149,331 | PASS |
| `G4_r10` (10×500 @ 10/s, r=0.10) | FAIL (4/10 >500ms) | 2,989,010 / 2,989,010 | 40–48 | **197–570** *(原 19,650，-34.5×)* | 610 | 5.37 | 151,125 | PASS (`read=500`, `[599,599]`, unauth=0, overflow=0) |
| `G4_8_r10` (10×500 @ 8/s, r=0.10) | **PASS** | 2,390,210 / 2,390,210 | 27–42 | 115–480 | 590 | 5.43 | 146,109 | PASS (`read=500`, `[479,479]`, unauth=0, overflow=0) |
| `G5_12` (10×500 @ 12/s) | FAIL (5/10 >500ms) | 3,590,804 / 3,590,804 | 35–39 | **113–565** *(原 12,200，-21.6×)* | 658.96 | 5.13 | **150,171** *(原 3.59M，-23.9×)* | PASS |
| `G5_rampdown` (12:30s,4:120s) | FAIL (stage 1 尖峰) | 4,186,111 / 4,186,111 | 27–34 | 104–2,149.58 | 2,149.58 | 5.18 | 356,545 | PASS |
| `G7_2k` (2k mixed, 500/s) | **PASS** | 84,961 / 84,961 | 24 | 186 | 345 | 10.39 | — | PASS (`superGroup` 1000/1000 nudged, 20/20 pullOK) |
| `reconnect_100` (100 conns, 1 round) | **PASS** | — | — | — | — | — | — | PASS |

**核心结论**：
- **P0-1 (`G4_r10`)**：群前台已读 E2E P99 下降 **34.5×**（`19,650ms → 197–570ms`）；98,978 条 `CHAT_READ` 全部收敛且 `readUnauth=0`、`readOverflow=0`；当前 500ms 门禁下稳定已读档位为 `G4_8_r10`（`8/s`，**PASS**）。
- **P0-2 (`G5_12`)**：Redis `HGETALL` 下降 **23.9×**（`3.59M → 150,171`），E2E P99 下降 **21.6×**（`12,200ms → 113–565ms`）。
- **新暴露瓶颈**：`G5_12` 中 `delivery_queue_wait` 占主导，Redis 热点已从 `HGETALL` 转移至逐投递状态操作（`evalsha` 3.65M、`expire` 3.64M、`hset` 3.64M、`get` 3.63M、`hmget` 3.60M）；经源码核对，3.63M 次 `GET` 中 `99.8%`（3.60M）来自 `GroupFanoutEventListener.processPage` 逐成员查询 `group:send-permission:v2:*`，而非 `conv:view_ready`（仅 ~7.2k 次）。
- **守恒与稳定性**：全部批次 PostgreSQL 100% 双向守恒、零 `1902` 错误、零丢消息、Redis 零淘汰。

### 20.4 群扇出版本匹配权限快路径同口径复测（2026-12-29）

在 `GroupMessageSendPermissionRequest` 新增 `snapshotMembershipVersion`（仅由 `GroupFanoutEventListener.processPage` 针对不可变成员页快照携带；发送侧校验恒为 `0L` 不短路）。当 `metadataCache` 确认群存在、状态 `NORMAL` 且 `metadata.membershipVersion == snapshotMembershipVersion` 时，说明快照以来未发生任何成员增删，`GroupMessageSendPermissionServiceImpl.check` 直接 O(1) 放行，跳过每条群消息 500 次 `group:send-permission:v2:*` Redis `GET`；版本变化或解散/封禁仍回退原有成员交集校验。

沿用 §20.3 完全相同的本地环境（PG 17.4、Redis 7.4.2、`bootstrap-all-1.0.0.jar`、`-Xms2g -Xmx4g`、Chronicle 8 分区、64B 载荷）执行同口径复测：

| 批次 | 配置（理论扇出） | Redis `GET` | Redis `HGETALL` | Redis `EVALSHA` | `cmds/deliv` | ACK P99 (ms) | E2E P99 范围 (ms) | 最差 5s (ACK / E2E) | 停发待收 | PG 守恒 | 结论 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- | ---: | --- | --- |
| `G3_10` | `10×500 @ 10/s×60s` (`49,900 d/s`)，无已读 | **30,317** *(原 3.03M)* | 148,980 | 3,045,655 | **4.14** | 15–22 | **85–183** | 44.5 / 370.0 | 0 | PASS | **PASS** |
| `G4_r10` | `10×500 @ 10/s×60s`，前台已读 `10%` (`250ms`) | **30,436** *(原 3.02M)* | 150,683 | 3,141,927 | **4.37** | 24–30 | **107–142** *(原 19,650)* | 63.9 / 186.0 | 2,043 | PASS (`read=500`, `[599,599]`, unauth=0) | **PASS** |
| `G4_r30` | `10×500 @ 10/s×60s`，前台已读 `30%` (`250ms`) | 30,508 | 252,024 | 3,195,966 | 4.68 | 76–86 | 245–640 | 124.2 / 685.0 | 15,883 | PASS (`read=1500`, `[583,599]`, unauth=0) | **FAIL** (`104,860` `1902`) |
| `G5_12` | `10×500 @ 12/s×60s` (`59,880 d/s`)，无已读 | **36,311** *(原 3.63M，-99.0%)* | 150,082 | 3,651,536 | **4.13** | 24–39 | **76–107** *(原 12,200，-114×)* | 56.4 / 146.0 | 0 | PASS | **PASS** |
| `G5_15` | `10×500 @ 15/s×60s` (`74,850 d/s`)，无已读 | **45,341** | 150,035 | 4,557,152 | **4.11** | 34–51 | **93–146** | 59.6 / 179.0 | 4,111 | PASS | **PASS**（新最高通过档） |
| `G5_20` | `10×500 @ 20/s×60s` (`99,800 d/s`)，无已读 | 59,264 | 153,512 | 5,877,345 | 3.97 | 44–50 | 215–14,050 | 58.5 / 14,028.4 | 430,985 | PASS | **FAIL**（首超线档） |
| `G5_rampdown` | `20:30s → 4:120s` | 54,324 | 356,381 | 5,411,118 | 4.10 | 38–43 | 峰值 10,550 → 112–146 | `+20s` 首窗达标 | 0 | PASS | **`+30s` 连续 3 窗恢复** |
| `G7_2k` | `2,000` 混合，`500/s×30s`，送达+已读开 | 41,447 | 24,893 | 167,135 | 9.59 | **11** | **55** | 24.0 / 97.0 | 17 | PASS (`SG pull 20/20`) | **PASS** |

**收益与下一瓶颈**：
- **收益**：Redis `GET` 减少 **99.0%**（`3.63M → 36.3k`），单次投递 Redis 命令由 `6.07 → 5.13 → 4.11`；`G4_r10`（`107–142ms`）、`G5_12`（`76–107ms`）、`G5_15`（`74,850 d/s`，`93–146ms`）全部 **PASS**，单 JVM 普通群稳态通过上限提升 **+50%**（`49.9k → 74.85k d/s`）；`G7_2k` 混合 E2E P99 降至 `55ms`。全部批次 PG 100% 守恒、零 Redis 淘汰。
- **下一瓶颈（5 份 `jstack` + Prometheus）**：
  1. `G5_20`（`99,800 d/s`）：`delivery_queue_wait` 均耗由 `50.6ms` 升至 `2,420ms`；单线程 Redis 接近上限（60s 内 `5.88M` `evalsha` + `5.87M` `expire` + `5.85M` `hset` + `5.83M` `hmget` ≈ `23.7M` 命令），`cq` 线程主要等待 `DeliveryEventListener.collectReceiverOutcomes`（17 命中）。
  2. `G4_r30`（30% 活跃读者，`104,860` 次 `1902`）：`postoffice-status-*` 阻塞在 `advanceReadWithinHotMax` 同步 Lettuce 等待（207 命中）、`ControlNotificationDispatcherImpl.dispatch` 同步 `findByUser`（82 命中）及已读 Outbox / 版本日志写库（25 命中）。

### 20.5 控制通知路由缓存统一与批量幂等版本日志复测（2026-12-29）

针对 §20.4 `G4_r30` 暴露的两处写入热点依次收口：
1. `ControlNotificationDispatcherImpl` 删除单条 `dispatch` 短路，统一走 `findByUsers`（命中 2s L0 正向路由缓存）+ `AsyncGatewayPushTransport` 异步推流与陈旧路由自愈（单步即令 `G4_r30` Redis `HGETALL` 降 **-36.3%**、`G7_2k` E2E P99 降至 `47ms`）。
2. 为 `ConversationVersionLogRepository.VersionLogEntry` 增加可选 `idempotencyKey` 并在 JDBC / Mongo `appendBatch` 实现单事务批量幂等查重与落库，`ReadStateAsyncEventWriter` 将每批 64 次逐条 PG 事务收敛为 **1 次批事务**（失败回退逐条隔离）。

同口径复测（PG 17.4、Redis 7.4.2、`bootstrap-all-1.0.0.jar`，466 项模块单测与 9 项 Gradle 门禁全通过）：

| 批次 | `sync_backpressure` | `1902` 拒绝 | `readAck` 处理 | `HGETALL` | `cmds/deliv` | ACK P99 | E2E P99 范围 | PG 守恒与已读 | 结论 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |
| `G4_r10` (`10×500 @ 10/s, r=0.10`) | **0** | **0** | `99,331 / 99,331` | 149,469 | 4.37 | 46–50ms | **189–495ms** | PASS (`rows=500`, `[599,599]`, unauth=0) | **PASS** |
| `G4_8_r30` (`10×500 @ 8/s, r=0.30`) | **0** *(原 115,580)* | **0** *(原 75,048)* | `285,830 / 285,830` | 146,857 | 4.94 | 36–48ms | **120–215ms** *(worst 5s 285ms)* | PASS (`rows=1,500`, `[479,479]`, unauth=0) | **PASS**（30% 读者新稳定档） |
| `G4_r30` (`10×500 @ 10/s, r=0.30`) | **0** *(原 99,800)* | **0** *(原 92,618)* | `263,304 / 263,304` | 153,975 *(原 252,024)* | 4.28 | 119–135ms | 550–14,500ms | PASS (`rows=1,500`, `[596,599]`, unauth=0) | FAIL（单机单连接 Redis 饱和） |
| `G7_2k` (`2,000` 混合 `500/s`) | **0** | **0** | `36,389 / 36,389` | 32,076 | 9.79 | **13ms** | **52ms** | PASS (`SG pull 20/20`) | **PASS** |

- **结论**：`read_state_event_writer` 同步反压（`99.8k–115.6k → 0`）与 `1902` 拒绝（`75k–92.6k → 0`）彻底清零；`G4_8_r30`（`39,920 d/s` + 1,500 活跃读者 30% 前台已读）以 **`120–215ms` PASS**。`G4_r30`（`49.9k d/s` 叠加 `4.4k+ CHAT_READ/s`）的 391/400 `postoffice-status-*` 线程均等待单共享 Lettuce 连接 `AsyncCommand.await`，已触及单机单实例 Redis 物理边界，需转入集群 Redis 分片与多机验证。

# CheeseIM Linux 阶梯容量与复杂业务混合测试计划

> 压测基线账本见 [BENCHMARKS.md](../docs/architecture/BENCHMARKS.md)，架构与验收约束见 [ASSESSMENT.md](../docs/architecture/ASSESSMENT.md#集群验收范围)，部署拓扑与端口见 [DEPLOYMENT.md](../../docs/DEPLOYMENT.md)。
> 范围：Linux Epoll 环境下 **5w → 10w → 20w → 30w → 50w** 阶梯容量、三部署形态边界与复杂业务混合压测计划。`CHAT_DELIVERY` 仅适用于规范单聊 `s:<min>:<max>`，群聊与通知会话零设备送达。

---

## 1. 测试目标、部署形态与执行总表

覆盖 `bootstrap-all`、`standalone` 与 `cluster` 三种运行形态，各形态按其架构边界执行，到达上限即停测并记录瓶颈：

| 阶段 | 档位 | 覆盖形态 | 核心目标与交付 | 状态 |
| --- | --- | --- | --- | --- |
| **S0 准入与工具验证** | 冒烟（200–2k 连） | `bootstrap-all` / `standalone` | 压测器单测、PG 核账反例、群零送达校验、离线末条恢复回归 | 待执行 |
| **S1 5w 阶梯基线** | **50,000** 连接 | `bootstrap-all`、`standalone`、`cluster` | 建立 Linux 5w 三形态同口径基线（纯连接、单聊阶梯、群扩散、复杂混合 C-5w） | 待执行 |
| **S2 10w 阶梯与单机摸顶** | **100,000** 连接 | `bootstrap-all`（上限探测）、`standalone`（瓶颈探测）、`cluster` | 测出 `bootstrap-all` 与 `standalone` 在 10w 档的极限与首要瓶颈并注明；建立 `cluster` 10w 基线（含 C-10w） | 待执行 |
| **S3 20w 集群扩容** | **200,000** 连接 | 仅 `cluster` | 多网关路由均衡、30min 长稳、单节点故障切换与复杂混合 C-20w | 待执行 |
| **S4 30w 集群扩容** | **300,000** 连接 | 仅 `cluster` | 高在线 + 高扇出并发、重连风暴（2w–3w conn/s）、2,000 万+ 历史存量读写混合与复杂混合 C-30w | 待执行 |
| **S5 50w 集群峰值** | **500,000** 连接 | 仅 `cluster` | 50w 峰值连接、5w/s 重连风暴、6h+ 长稳、多类故障注入与复杂混合 C-50w，评估扩容线性度 | 待执行 |

> **登记规则**：**5w** 与 **10w** Linux 实测核账通过后回填 [BENCHMARKS.md](../docs/architecture/BENCHMARKS.md)；20w / 30w / 50w 集群档位按多机环境就绪顺序推进并单独归档完整报告。

---

## 2. 三部署形态边界、上限注明规范与瓶颈模型

### 2.1 `bootstrap-all`（`cheeseim.runtime.mode=all-in-one`）

- **形态构成**：单 JVM 装配全部 7 服务，内部采用 Chronicle Queue（默认 `8` 分区，本地磁盘映射）、Dubbo `injvm` 与本地 `AsyncOnlineDispatcher` 零网络直推；外部仅依赖单实例 PostgreSQL（默认 Hikari `32`）与单实例 Redis。
- **适用档位**：**5w → 10w**（20w / 30w / 50w 不适用）。
- **结构性上限与瓶颈**：
  1. **单网关连接天花板（10w）**：`LocalConnectionRegistry` 默认上限 `100,000` 连接（含未认证连接）；单 JVM 同时承载 7 服务业务对象、Netty DirectBuffer 与 Chronicle 内存映射，内存按约 `19–22 KB/连接` 估算且共享同一 GC 停顿域。
  2. **本地队列与无水平扩展**：Chronicle Queue 绑定单机本地存储且默认 8 分区，无法跨机分担负载；单会话严格顺序语义在单分区内形成吞吐上限，且无法覆盖跨节点 `DirectPush`、Consul 服务发现与 Kafka 重平衡路径。
  3. **单实例依赖与单机内核边界**：同机 loopback 双端同时消耗 CPU、`tcp_mem` 与网卡软中断；单实例 Redis 与单连接池 PG 在高扇出或高已读占比下与单 JVM 争抢宿主机核心。
- **达到极限值时的强制注明项**：当 `bootstrap-all` 在 5w 或 10w 档任一子用例触及极限（连接数达 `100,000`、ACK/E2E P99 超线、Young/Full GC 停顿超线、Chronicle 积压无法在停发前消化或宿主机触及资源中止线）时，**必须立即停止升档，并在报告与 `BENCHMARKS.md` 中显式注明**：
  - 实际稳定通过的最大连接数与最大持续吞吐（`msg/s` 与 `delivery/s`）；
  - 首个越线指标（例如 E2E P99、队列积压斜率、JVM RSS/GC、Redis ops/s 或 PG 锁等待）；
  - 定位到的首要瓶颈组件与线程快照证据；
  - 明确声明“`bootstrap-all` 已达单进程形态极限，不继续推至 20w/30w/50w，高阶档位由 `cluster` 承接”。

### 2.2 `standalone`（`cheeseim.runtime.mode=standalone`）

- **形态构成**：7 个独立 JVM 进程（`postdesk`/`postbook`/`postdepot`/`postoffice`/`postmaster`/`postman`/`postbox`）各启动 **1 个实例**，经 Consul 单节点注册发现、远程 Dubbo RPC、跨进程 Netty `DirectPush`（`:5149`）与单 Broker Kafka（`RF=1`，12–32 分区）协作；连接单实例 PostgreSQL（默认每服务连接池 `postmaster=20`、`postbook=16`、`postman=12`，合计 ≥ 48）与单实例 Redis。
- **适用档位**：**5w → 10w**（10w 建议服务端与压测机物理分离；20w / 30w / 50w 超出单实例边界，转入 `cluster`）。
- **核心瓶颈清单（实测时逐项量化记录）**：

| 瓶颈层 | 瓶颈机制 | 典型先触发场景 | 可观测信号 |
| --- | --- | --- | --- |
| **1. 单 `postoffice` 接入上限** | 单网关默认 `max-connections=100,000`，单进程承载 TCP/WS 编解码、路由心跳批刷（60s / `20,000` 批）、鉴权与状态线程池 | 10w 连接建连、重连风暴、大载荷下行 | `postoffice` RSS、DirectMemory、Netty EventLoop CPU、`auth/status` 队列深度 |
| **2. 单实例 Redis 单线程与单连接** | 无 Redis Cluster 分片；在线路由批查（`findByUsers`）、单槽 `uc:s` 更新、单聊送达、群前台已读、限流全部落单主线程与单共享 Lettuce 连接 | 500 人多群高扇出（`>4w–5w delivery/s`）、叠加群前台已读 | Redis CPU 达 100% 单核、ops/s 封顶、Lettuce 事件循环高占用、`status` 线程等待 `AsyncCommand.await` |
| **3. 单实例 PostgreSQL 与连接池** | 无 PgBouncer 事务池、无业务/历史拆库、无 Citus 分片；多进程独立连接池争抢 `max_connections`，历史写与群权限/同步点/已读共用单库 WAL 与行锁 | 热点会话、高并发群已读/同步、存量千万行混合读写 | `pg_stat_activity` 锁等待、Hikari 借用等待、WAL 写入速率、检查点抖动 |
| **4. 单节点 Kafka / Consul 与单进程直推** | 单 Broker `RF=1` 磁盘刷盘与分区并行度受限；单 `postmaster`/`postman` 消费线程与跨进程 `DirectPush` 单点吞吐封顶；多进程共用单 IP 访问 Consul 易触发连接限流 | 持续高吞吐（`>5k msg/s` 或高扇出）、多服务高频路由/发现 | Kafka Partition Lag、`route_and_direct_push` 均耗/P99、Consul `429` 计数 |
| **5. 多 JVM 同机底噪（仅同机压测时）** | 7 独立 JVM 基础 RSS + 4 中间件 + 压测器共享单机内存与 CPU 调度，在 5w–10w 档提前挤压可用内存 | 单机同驻 5w/10w 长稳 | `MemAvailable < 3 GiB`、Swap 增长、整机上下文切换与尾延迟毛刺 |

- **停测与结论规范**：`standalone` 报告必须给出单实例形态下**连接上限、纯单聊稳态上限、普通群扇出上限、混合业务稳态上限**四个数值，并标明各自首个瓶颈属于上表第几项；不强行在单实例形态下硬冲 20w+。

### 2.3 `cluster`（`cheeseim.runtime.mode=cluster`）

- **形态构成**：多机 Linux Epoll 独立部署（压测集群、业务集群、中间件集群物理分离，启用 `cluster` profile、`redis-cluster`、PgBouncer Transaction Pooling、3+ Broker Kafka `RF=3` / `min.insync.replicas=2`、Consul 集群与本地 Agent）。
- **适用档位**：**5w → 10w → 20w → 30w → 50w** 全阶梯验证。
- **按档位推荐集群基线拓扑**（每档固定副本验收后，再做横向扩容效率对比）：

| 阶梯档位 | `postoffice`（StatefulSet，按 5w–8w/节点预算） | `postmaster`（64p `ingress`/`group-fanout`） | `postman`（128p `delivery`） | `postbook` / `postdesk` / `postdepot` / `postbox` | 中间件基线 |
| --- | ---: | ---: | ---: | --- | --- |
| **5w** | 2 节点 | 2 副本 | 2 副本 | 2 / 2 / 2 / 2 | PG + PgBouncer、Redis Cluster 3M3S、Kafka 3 Broker |
| **10w** | 2–3 节点 | 3–4 副本 | 4 副本 | 4 / 4 / 2 / 2 | 同上，按需开启历史库物理分离 |
| **20w** | 4–5 节点 | 4–6 副本 | 6–8 副本 | 6 / 6 / 4 / 4 | PG 业务/历史分离 + 32 路 HASH 分区、Redis Cluster 3M3S–6M6S |
| **30w** | 6–8 节点 | 6–8 副本 | 8–12 副本 | 8 / 8 / 4 / 6 | PG 32 路分区或 Citus、Redis Cluster 6M6S（32–64 GB） |
| **50w** | 8–12 节点 | 8–12 副本 | 12–16 副本 | 12 / 12 / 6 / 8 | PG Citus 水平分片 + PgBouncer、Redis Cluster 6M6S+（64 GB+）、Kafka 3–6 Broker |

---

## 3. Linux 阶梯式压测矩阵（5w / 10w / 20w / 30w / 50w）

每档位按以下 6 类子场景递增验证（每次只改变一个负载维度，前序子场景通过后再进入后续高强度场景）：

### 3.1 基础与单维能力矩阵

| 编号 | 场景 | 覆盖档位 | 核心施压模型 | 持续时长与排空 | 通过判据 |
| --- | --- | --- | --- | --- | --- |
| **L1** | **纯连接与心跳基线** | 5w / 10w / 20w / 30w / 50w | 分多源 IP / 多压测机爬坡建连（5w: 35s；10w: 60s；20w–50w: 2–5min），心跳周期 30s，验证路由续期批刷与零异常断连 | 稳态 5min（高档 15min） | 建连与 AUTH ≥ 99.9%，AUTH P99 ≤ 200ms，心跳 100%，记录每连接 RSS、Redis 每在线用户内存、0 Full GC |
| **L2** | **单聊阶梯吞吐（含 `CHAT_DELIVERY`）** | 5w / 10w / 20w / 30w / 50w | 固定当前档位连接数，阶梯施加单聊上行（5w: 1k→3k→5k/s；10w: 2k→5k→8k/s；20w–50w: 3k→6k→10k→15k/s），分别测逐条送达与 250ms 合并送达，覆盖回落恢复 | 初筛每档 60s + 回落 120s；候选稳态 5min × 3 | 达成率 ≥ 99%，ACK P99 ≤ 200ms，E2E P99 ≤ 500ms，PG 100% 守恒，单聊 Redis ≤ 20 cmds/msg，`im_control_event(type=5)=0` |
| **L3** | **普通群写扩散 + 前台已读（零群送达）** | 5w / 10w / 20w / 30w / 50w | 10–100 个 500 人普通群并行（总扇出 2w → 5w → 10w → 20w `delivery/s`），**强制关闭群送达**，前台活跃读者占比分档 `0%` / `10%` / `30%`（`250ms` 合并 `CHAT_READ`） | 初筛 60s；候选稳态 5min × 3 | `groupDeliveryAckAttempted=0`，`pg_group_delivery_rows=0`，应收 = 唯一实收，已读零越权/零溢出，E2E P99 ≤ 500ms |
| **L4** | **超级群读扩散与拉取** | 5w / 10w / 20w / 30w / 50w | 5,000 / 10,000 / 50,000 在线成员超级群，50–500 msg/s，1% / 10% / 30% 成员并发执行 `/max-seqs` + `/sync/pull` + 授权后 `CHAT_READ` | 稳态 5min + 全量核验 | 写扩散帧 `0`，`SEQ_NUDGE` 游标全覆盖（100% 成员触达），补拉无重无漏且 P99 达标 |
| **L5** | **断线重连风暴与增量同步** | 5w / 10w / 20w / 30w / 50w | 活跃组保持当前档位稳态 60% 流量；风暴组按档位施加 5k → 1w → 2w → 5w conn/s 集中断连重连，AUTH 后带游标调用 `/sync/incremental` + `/max-seqs` + `/sync/pull` | 2–3 轮风暴叠加活跃流量 10min | 重连 AUTH ≥ 99.9%，活跃组零断连、零丢消息、延迟不雪崩，离线末条 100% 发现并补齐 |
| **L6** | **长稳、存量底表与故障恢复** | 5w–10w（单机/单实例 30min）；20w–50w（集群 6h / 24h） | 在 2,000 万 / 5,000 万历史存量库上执行稳定档 60%–70% 长稳混合读写；集群档逐项注入 `postoffice` / `postmaster` / `postman` 重启、Kafka 切主、Redis 故障转移、PG 慢写/切主与厂商推送 5s 慢抖 | 长稳 30min → 6h → 24h；故障逐项恢复后切换 | 无内存泄漏/GC 恶化/FD 增长，恢复后零丢消息、零重复可见、零越权，120s 内积压与位点回到基线 |

---

<a id="complex-mixed"></a>

## 4. 复杂业务混合测试覆盖方案（Complex Mixed-Business）

每个有效阶梯档位均须执行对应的**复杂业务混合场景（`C-5w` / `C-10w` / `C-20w` / `C-30w` / `C-50w`）**，覆盖状态池、路由缓存、数据库连接池、控制事件 Outbox、离线推送舱壁与 HTTP 控制面的并发竞争。

### 4.1 混合业务构成模型（基准配比）

| 维度 | 基准配比 / 设定 | 覆盖的系统链路与验证重点 |
| --- | --- | --- |
| **接入协议** | **70% TCP + 30% WebSocket**（Binary Protobuf） | 验证双通道 Netty 编解码、帧限流、心跳批刷与多网关路由一致性 |
| **设备与在离线** | **70% 单设备 + 30% 双端多设备**（`IOS` + `WEB`）；**75% 在线 + 25% 离线目标** | 验证多端同时收件、发件人跨端回显、同端互踢；25% 离线目标触发 `postman -> OFFLINE_PUSH -> postbox`（连模拟厂商端，注入 5% 慢响应验证单厂商舱壁隔离） |
| **单聊业务（`s:`）** | 占总上行 **~70%**（含 **10%** 集中到少数热点会话对）；载荷 64B(70%) / 1KiB(25%) / 8–16KiB(5%) | 开启单聊 `CHAT_DELIVERY`（250ms 水位合并为主，抽样 20% 逐条）+ 40% 单聊 `CHAT_READ`；核对 `uc:s` `d:<deviceId>`、在线直推、离线 `peerDeliveredSeq` 与 `im_control_event(type=5)=0` |
| **普通群业务（`g:`）** | 占总上行 **~20%**（混合 50 人 / 200 人 / 500 人群写扩散） | **严格零群设备送达**（`groupDeliveryAckAttempted=0`，`pg_group_delivery_rows=0`）；**15%–20%** 固定前台活跃读者以 `250ms` 合并上报 `CHAT_READ`，核对跨端已读、未读清零与零越权 |
| **超级群业务（`ng:`）** | 占总上行 **~8%**（混合 1,000 人 / 5,000 人+ 超级群） | **零写扩散帧、零设备送达**；核对 `SEQ_NUDGE` 游标全覆盖、10% 活跃成员并发 `/max-seqs` + `/sync/pull` 与授权后 `CHAT_READ` |
| **控制面与状态跃迁** | 占总操作 **~2%** 并发穿插：<br>• 消息撤回（`MESSAGE_REVOKED`）<br>• 群成员变更（加群 / 退群 / 踢人）<br>• 媒体附件预签名上传元数据（`postdepot`）<br>• 离线用户深分页历史拉取与 `/read-snapshots` 批量查询 | 验证 `im_control_event` 必达 Outbox 补偿收敛、群踢人后 `membership_version` fail-closed、网关 L1 15s 缓存窗内 ACK 后群拒收（`7004` / `type=7`）收敛、`postdepot` 不拖垮消息主链路 |
| **局部重连扰动** | 稳态期间每分钟随机 **2%–5%** 连接平滑断连并重连（AUTH + `/sync/incremental` + `/max-seqs` + `/sync/pull`） | 验证动态路由切换、离线期间漏收消息 100% 补齐、对稳态在线消息 E2E P99 无明显劣化 |

### 4.2 各阶梯档位复杂混合目标参数表

> 上行速率与扇出为初始校准基线；`bootstrap-all` 与 `standalone` 按第 2 节边界在到达极限时记录实际稳态吞吐并停止升档。

| 场景编号 | 并发连接 | 适用形态 | 目标总上行 | 预期总投递（`delivery/s`，含多端与普通群扇出） | 离线推送目标（`push/s`） | 混合控制面 QPS（同步/拉取/撤回/群管/媒体） | 稳态时长 |
| --- | ---: | --- | ---: | ---: | ---: | ---: | --- |
| **C-5w** | **50,000** | `bootstrap-all`、`standalone`、`cluster` | `1,500–2,500 msg/s` | `~15,000–25,000 /s` | `~2,000–4,000 /s` | `~1,000–2,000 req/s` | 初筛 5min；正式 30min |
| **C-10w** | **100,000** | `bootstrap-all`（摸顶）、`standalone`（摸顶）、`cluster` | `3,000–5,000 msg/s` | `~30,000–50,000 /s` | `~4,000–8,000 /s` | `~2,000–4,000 req/s` | 初筛 5min；正式 30min |
| **C-20w** | **200,000** | `cluster` | `5,000–8,000 msg/s` | `~50,000–80,000 /s` | `~8,000–15,000 /s` | `~4,000–6,000 req/s` | 正式 30min；长稳 2h |
| **C-30w** | **300,000** | `cluster` | `8,000–12,000 msg/s` | `~80,000–120,000 /s` | `~12,000–20,000 /s` | `~6,000–10,000 req/s` | 正式 30min；长稳 6h |
| **C-50w** | **500,000** | `cluster` | `12,000–20,000 msg/s` | `~120,000–200,000 /s` | `~20,000–35,000 /s` | `~10,000–15,000 req/s` | 正式 1h；长稳 6h–24h |

### 4.3 压测工具现状与复杂混合编排补齐项

- **当前已具备能力（`server/perf/tcp-loadgen` + `tcp-1w/verify-postgres.sh`）**：
  - 原生支持 `--scenario direct`（含 `--hot-ratio`）、`normal-group`（强制零群送达，支持 `--group-read-ratio` / `--group-read-ack-interval`）、`super-group`（`SEQ_NUDGE` + HTTP 抽样补拉）、`reconnect-storm`、`mixed`（单设备 + 双端多设备 + 普通群 + 超级群 + 已读）；
  - 支持 `--local-ips` 多源 IP 突破单 IP 临时端口限制、512 分片磁盘落盘核账、逐档达成率与 P99 门禁、PostgreSQL 双向历史/映射/群零送达/已读越权核账。
- **执行完整复杂混合场景前需补齐的编排项**（在工具补齐前，对应子项须在报告中标记为“未覆盖”而非默认通过）：
  1. **TCP + WS 混合编排**：并行拉起 `tcp-loadgen`（70% TCP）与分布式 k6/Go WS 压测器（30% WS）共享同批次时间窗口并分别汇总分位数（禁止对多压测机 P99 取算术平均）；
  2. **离线目标与模拟推送端**：新增固定比例离线收件人集合，将 `postbox` 厂商通道指向本地/独立低延迟 Mock Push Server（支持按比例注入慢响应），并统计 `cheeseim_offline_push_total` 与重连后补拉收敛；
  3. **控制面事件注入器**：在主压测并行运行轻量 HTTP 编排器，按配置 QPS 触发消息撤回、群踢人/入群、附件元数据预签名请求与深分页历史查询，并将撤回与踢群事件纳入独立正确性断言。

---

## 5. 环境准入、采样、中止线与验收标准

### 5.1 环境准入与隔离要求

1. **Linux 内核与端口**：所有正式基线均在 Linux Epoll 下执行；压测前调优 `ulimit -n`（至少大于目标连接数 + 4096 冗余）、`net.core.somaxconn`、`net.ipv4.ip_local_port_range`、`net.ipv4.tcp_tw_reuse` 与 `tcp_mem`。5w 及以上连接使用多源 IP（`--local-ips`）或多压测机，避免单 IP 临时端口耗尽。
2. **数据隔离**：每轮使用独立 PostgreSQL 库（导入 `distro/postgres/schema-business.sql` 与 `schema-history.sql`；20w+ 启用 `schema-history-partitioned.sql` 或 `citus-sharding.sql`）、独立 Redis 命名空间/空实例、独立 Kafka/Chronicle 数据目录与唯一 `--user-prefix` / `--run-id`。
3. **版本与环境留痕**：每轮报告必须记录 Git Commit、工作区是否干净、部署形态（`bootstrap-all` / `standalone` / `cluster`）、OS/内核版本、CPU/内存/网卡规格、JDK 版本与 JVM 参数、PG/Redis/Kafka/Consul 版本与拓扑、连接池与分区数、完整命令行与停止原因。
4. **物理分离要求**：`bootstrap-all` 允许同机运行（结果标注“单机同驻”）；`standalone` 在 10w 档与 `cluster` 在全部档位必须将压测机与服务端/中间件物理分离并校时（记录 NTP 误差）。

### 5.2 监控采样与资源中止线

- **采样频率**：每 2–5s 采集宿主机 `MemAvailable`、Swap、`/proc/net/sockstat` TCP mem、CPU/软中断、各进程 CPU/RSS/GC/FD、磁盘剩余空间、Redis ops/内存/CPU/淘汰；每 5–15s 输出压测窗口发收增量与 P99；同步抓取各服务 `/actuator/prometheus`（分段耗时 `gateway_ingress` / `history_persist` / `postmaster_orchestrate` / `delivery_queue_wait` / `route_and_direct_push`、队列深度、批写器积压）、PG 锁等待/连接池/WAL/HOT 更新率与 Kafka 分区 Lag。保留开始、峰值、回落、排空四个关键时点快照，超线档抓取至少 5 份 `jcmd <pid> Thread.print`。
- **强制中止线**：宿主机 `MemAvailable` 低于总内存 15%（单机测试低于 3 GiB）、TCP mem 达高水位 80%、Swap 持续增长、磁盘余量低于预计剩余写入加 10 GiB，或出现**越权可见、序号复用、身份错配、PG 守恒失败、未知异常断连**时，立即停止发压并保留排空与核账证据。

### 5.3 统一验收门禁

| 维度 | 稳态通过门槛 | 过载与故障要求 |
| --- | --- | --- |
| **负载与连接** | 建连与 AUTH ≥ 99.9%，每档实际写出 / 目标 ≥ 99%，非预期断连 `= 0` | 未打满目标速率的档位不得宣称服务端上限 |
| **端到端延迟** | 各档及全量 Broker ACK P99 ≤ 200ms，在线设备解码 E2E P99 ≤ 500ms（调优参考 100 / 200ms） | 记录峰值与降压回落后连续 3 个 5s 窗口达标的恢复耗时（> 120s 记恢复超时） |
| **历史与身份守恒** | `verify-postgres.sh` 双向核账 100% 通过，`dup_seq=0`，`dup_identity=0` | 重试按唯一身份去重，ACK 后群拒收（`7004`）单列核验 |
| **投递与回执语义** | 预期在线设备集合 = 去重实收集合；单聊 `CHAT_DELIVERY` 水位覆盖设备已收上界；**群设备送达尝试数 `= 0`、PG 群送达行 `= 0`**；已读无越权/无溢出；超级群 `SEQ_NUDGE` 全覆盖且补拉无重无漏 | 禁止重复可见、越权可见、序号复用与已承诺历史静默丢失 |
| **热路径资源预算** | 稳态积压无持续增长、Redis `evicted_keys=0`、DLT 增量 `= 0`、0 Full GC；单消息新增临时 Redis Key `= 0`；单聊纯收发 ≤ 14 cmds/msg、含送达 ≤ 20 cmds/msg、`im_control_event(type=5)=0` | 故障注入恢复后观察至少两个最大重试窗口，核对积压、位点与末条消息 |

---

## 6. 参考执行命令模板

以下模板演示在 Linux 环境使用 `tcp-loadgen` 与 `verify-postgres.sh` 执行 5w 档基础单聊与混合用例（执行前先按 [tcp-1w/README.md](tcp-1w/README.md) 准备隔离 PG、Redis、Kafka/Consul 及运行时密钥 `CHEESEIM_TOKEN_SECRET`、`CHEESEIM_SERVER_API_SECRET`）：

```bash
set -euo pipefail
root="$PWD"
out="$root/server/perf/artifacts/$(git rev-parse --short HEAD)/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out/tmp"
export TMPDIR="$out/tmp"

# 1. 构建并校验压测器
(cd server/perf/tcp-loadgen && go test -count=1 ./... && go build -o "$out/load" .)

# 2. 示例：5w 纯连接心跳（4 源 IP）
"$out/load" --run-id "l1-5w" --user-prefix "l15w" --mode standalone \
  --addrs "127.0.0.1:5148" --local-ips "127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4" \
  --connections 50000 --ramp 35s --rate 0 --hold 5m --drain 10s \
  --heartbeat 30s --progress-interval 15s \
  --summary-out "$out/l1-5w.json" 2>&1 | tee "$out/l1-5w.log"

# 3. 示例：5w 单聊阶梯（含单聊 250ms 合并送达，群零送达）
"$out/load" --run-id "l2-5w" --user-prefix "l25w" --mode standalone \
  --addrs "127.0.0.1:5148" --local-ips "127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4" \
  --connections 50000 --ramp 35s --drain 20s --heartbeat 30s \
  --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=false \
  --rate-stages "1000:60s,2000:60s,3000:60s,5000:60s,1000:120s" \
  --progress-interval 5s --api-base "http://127.0.0.1:18079" \
  --summary-out "$out/l2-5w.json" 2>&1 | tee "$out/l2-5w.log"
bash server/perf/tcp-1w/verify-postgres.sh "$out/l2-5w.json" | tee "$out/l2-5w-audit.txt"

# 4. 示例：5w 混合基础负载（单聊 + 双端多设备 + 普通群零送达/前台已读 + 超级群）
"$out/load" --run-id "c-5w" --user-prefix "c5w" --mode cluster \
  --scenario mixed --addrs "gw1:5148,gw2:5148" \
  --local-ips "10.0.1.11,10.0.1.12,10.0.1.13,10.0.1.14" \
  --connections 50000 --ramp 45s --hold 5m --drain 30s --rate 2000 \
  --send-delivery-ack=true --delivery-ack-interval 250ms --send-read-ack=true \
  --mixed-multi-device-ratio 0.30 --mixed-normal-group-size 500 --mixed-normal-group-rate 20 \
  --mixed-super-group-size 5000 --mixed-super-group-rate 50 --mixed-read-ratio 0.20 \
  --progress-interval 10s --api-base "http://postdesk:18079" \
  --summary-out "$out/c-5w.json" 2>&1 | tee "$out/c-5w.log"
bash server/perf/tcp-1w/verify-postgres.sh "$out/c-5w.json" | tee "$out/c-5w-audit.txt"
```

> 10w 及以上阶梯按压测机网卡与多源 IP 拆分连接；每轮产物完整归档于 `server/perf/artifacts/`（Git 忽略），确认全部核账通过后再回填 [BENCHMARKS.md](../docs/architecture/BENCHMARKS.md)。

### 已验证优化项（2026-12-29 同口径复测）

- **P0-1 群前台 `CHAT_READ` 热路径收敛（已完成验证）**：`G4_r10` E2E P99 由 `19,650ms` 降至 `197–570ms`（**-34.5×**），`G4_8_r10`（`8/s`）**PASS**（`115–480ms`），全部 `CHAT_READ` `readUnauth=0`、`readOverflow=0`。
- **P0-2 投递消费端在线路由查找减负（已完成验证）**：`G5_12` Redis `HGETALL` 由 `3.59M` 降至 `150,171`（**-23.9×**），E2E P99 由 `12,200ms` 降至 `113–565ms`（**-21.6×**）；`G3_10` `cmds/deliv` `6.10 → 5.14`，`S0` `cmds/msg` `14.24 → 12.31`（ACK 260ms 为冷尾）。
- **P0-3 群扇出版本匹配权限快路径（已完成验证）**：源码核对确认 `G5_12` 3.63M `GET` 中 `99.8%` 来自 `GroupFanoutEventListener.processPage` 逐成员查 `group:send-permission:v2:*`（而非 `conv:view_ready`）。引入 `snapshotMembershipVersion` 版本一致 O(1) 放行后，Redis `GET` 下降 **99.0%**（`3.63M → 36.3k`），`cmds/deliv` 降至 **`4.11`**；`G4_r10`（`107–142ms`）、`G5_12`（`76–107ms`）、`G5_15`（`74,850 d/s`，`93–146ms`）全部 **PASS**，单 JVM 普通群稳态通过吞吐提升 **+50%**；`G5_20` 降压回落 **`+30s`** 恢复。
- **P0-4 控制通知路由缓存统一 + 批量幂等版本日志（已完成验证）**：`ControlNotificationDispatcherImpl` 统一走 `findByUsers` L0 路由缓存与异步推流（`G4_r30` `HGETALL` 降 `-36.3%`），`ConversationVersionLogRepository.appendBatch` + `ReadStateAsyncEventWriter` 将 64 次逐条 PG 事务收敛为 1 次批事务。`read_state_event_writer` `sync_backpressure`（`99.8k–115.6k → 0`）与 `1902` 拒绝（`75k–92.6k → 0`）全部清零；`G4_8_r30`（`39,920 d/s` + 30% 前台已读 / `285,830` 条已读）以 **`120–215ms` PASS**；`G4_r30`（`49.9k d/s` + 30% 已读）已触及单机单实例 Redis / 单共享 Lettuce 连接物理边界（391/400 状态线程等待 `AsyncCommand.await`），后续转入六微服务 + 集群 Redis 分片验证。

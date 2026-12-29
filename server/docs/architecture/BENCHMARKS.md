# CheeseIM 服务端压测基线与验证账本

> 压测工具手册：k6 与 Chaos 见 [server/perf/README.md](../../perf/README.md)，1w TCP 压测套件见 [server/perf/tcp-1w/README.md](../../perf/tcp-1w/README.md)。
> 口径约束：以下实测均为**单机环境**产物，用于衡量同口径优化收益与验证分布式正确性不变量，**不得直接线性外推为多机百万连接容量**。

---

## 一、核心压测基线汇总

| 场景 | 硬件与拓扑 | 存储 / 队列引擎 | 规模与速率 | 吞吐 / 送达率 | 延迟（Broker ACK / E2E） | 守恒与稳定性 |
| --- | --- | --- | --- | --- | --- | --- |
| **PG 5w TCP（全本地 6 微服务 T3 阶梯，2026-12-28）** | Linux x86_64（i5-14600KF 10C20T / 21 GiB RAM），JDK 25，6 独立 JVM + 4 本地中间件同机，Epoll | PostgreSQL 17.4（每服务 Hikari 16）+ Redis 7.4.2 + Kafka 4.2.2（KRaft 12p/RF=1）+ Consul 1.20.2 | **50,000 TCP**（4 源 IP），500→2,000/s × 45s（224,925 msgs） | 224,925 / 224,925 (**100%**) | AUTH P50/P99: **`0.7 / 6.8ms`**<br>ACK P50/P99: **`11 / 98ms`**<br>E2E P50/P99: **`38 / 187ms`** | 全轮 255,124 条 PG 精确守恒；0 错 0 重 0 断连；**0 Full GC**；6 JVM RSS `6.97 GB`（`postoffice` 5w 空载 `1,875 MB` ≈ `22 KB/连`）；Redis 峰值 `747.8 MB`（`evicted_keys=0`） |
| **PG 1w TCP（`all-in-one` T3 阶梯，2026-12-28）** | Linux x86_64（i5-14600KF 10C20T / 15 GiB RAM），JDK 25（`-Xms2g -Xmx3g`），Epoll；外置 PG + Redis | PostgreSQL（Hikari 32）+ Redis + Chronicle 8p | 10,000 TCP，500→2,000/s × 60s（299,930 msgs） | 299,930 / 299,930 (**100%**) | ACK P50/P99: **`4.1 / 27ms`**<br>E2E P50/P99: `29 / 685ms`（500/s 档 `37ms`） | 四轮 360,124 条 PG 精确守恒；0 错 0 重 0 断连；Peak RSS `2,907 MB`；0 Swap 增长 |
| **PG 1w TCP（6 微服务 T3 阶梯，2026-12-28）** | Linux x86_64（i5-14600KF 10C20T / 21 GiB RAM），JDK 25，6 独立 JVM，Epoll；外置 PG + Redis + Consul | PostgreSQL（每服务 Hikari 32）+ Redis + Kafka 4.2.2（KRaft 12p/RF=1） | 10,000 TCP，500→2,000/s × 60s（299,985 msgs） | 299,985 / 299,985 (**100%**) | ACK P50/P99: **`8.7 / 42ms`**<br>E2E P50/P99: **`35 / 137ms`**（1,500/s 档 `70ms`） | 四轮 360,129 条 PG 精确守恒；0 错 0 重 0 断连；6 JVM 合计 RSS `7.21 GB`；`0 MB` Swap |
| **PG P1 热点/普通群/超级群（6 微服务，2026-12-28）** | 同上，连接池收敛为 `20/16/12`（合计 48） | PostgreSQL + Redis + Kafka 4.2.2（KRaft 12p/RF=1） | T7 热点（2k 连 1,000/s，50%/90% 单会话）；T5 普通群（50/200/500 人）；T6 超级群（1,000/5,000 人） | T7 100% 守恒；T5 500 人群 **`9,963 delivery/s`**（298,901/298,901，**100%**）；T6 5,000 人群 `SEQ_NUDGE` **100%** 覆盖 | T7-50 热/冷 E2E P99 **`63 / 74ms`**；T7-90 **`122 / 122ms`**；T5-500 E2E P99 **`245ms`**；T6-5000 ACK P99 **`27ms`** | 8 组全量 PG 历史 100% 守恒；`history_persist` 均耗 **`5.44ms/批`**；6 JVM 合计 RSS `6.41 GB` |
| **PG17 1w TCP（`all-in-one` T2 稳态）** | macOS ARM64 (8c), JDK 25 (`-Xmx3g`), KQueue | PostgreSQL 17.12 (Hikari 32) + Redis 8.6 + Chronicle 8p | 10,000 TCP × 500/s × 60s（冷库） | 29,975 / 29,975 (**100%**) | ACK P50/P95/P99: `6.5 / 126 / 265ms`<br>E2E P50/P99: `29 / 8,750ms` | 100% 建连与 PG 守恒；0 错 0 重 |
| **PG17 1w TCP（`all-in-one` T3 阶梯）** | 同上（温态） | 同上 | 10,000 TCP，500→2000/s × 30s (149,845 msgs) | 149,845 / 149,845 (**100%**)；单机 E2E 拐点 ~1,200–1,400/s | ACK P50/P95/P99: `7.2 / 40 / 100ms`<br>500/s 档 E2E P99: **`127ms`**；全程 E2E P50/P99: `1,295 / 14,100ms` | 三轮 180,019 条全表精确守恒；**0 Full GC**（Young max 35ms）；Peak RSS `1,618 MB`；HOT 更新 `98.56%–100%` |
| **Mongo 1w TCP（6 微服务 T2 稳态）** | Linux x86_64 (20c/16GB)，6 微服务 + 4 中间件同机 | MongoDB + Redis + Kafka (32/16p) + Consul | 10,000 TCP × 500/s × 60s | **100%** 送达 | ACK P99: **`16ms`**<br>E2E P50/P99: **`29 / 49ms`** | 0 错 0 重，`direct_push` fallback `0` |
| **Mongo 1w TCP（6 微服务 T3 阶梯）** | 同上 | 同上 | 10,000 TCP，500→2000/s × 45s (224,930 msgs) | 224,930 / 224,930 (**100%**)；1,500/s 档实时 `99.7%`；2,000/s 档 8s drain 追平 | E2E P50/P99: `153ms / 10.05s` | 0 错 0 重；优化后 `business` Mongo ops 降低 `92.8%` |
| **分布式集群 k6 WS 基线** | macOS ARM64 (8c/16GB)，8 独立 JVM（双 `postoffice`，`-Xmx384m`） | Mongo 8.0 2 分片 + Redis 7.4 3M3S + Kafka 4.2 + Consul | 60 VU / 30 msg/s × 30s（含 `CHAT_DELIVERY` + `CHAT_READ`） | 868 / 868 (**100%**) | ACK med `21ms`, p95 `373ms`, max `1.00s` | 0 错 0 重；5 张分片集合 `explain` 零 `COLLSCAN` |

---

## 二、PG17 1w TCP 四阶段阶梯曲线（2026-12-13）

测试命令：`server/perf/tcp-1w/04-run-suite.sh`（每条消息完整覆盖 `CHAT_SEND` → `CHAT_SEND_ACK` → `CHAT_RECV` → `CHAT_DELIVERY` 与 PostgreSQL 落库守恒校验）。

| 阶段 | 目标速率 | 30s 发送 / 阶段实收 | 累计 Broker ACK P50 / P95 / P99 | 累计 E2E P50 / P95 / P99 | 观测 |
| --- | ---: | --- | --- | --- | --- |
| Stage 1 | 500 msg/s | 14,990 / 14,980 | 4.1 / 19 / **36ms** | **21 / 78 / 127ms** | 无堆积，延迟贴底 |
| Stage 2 | 1,000 msg/s | 29,940 / 29,939 | 4.2 / 25 / 195ms | **23 / 580 / 1,155ms** | 短暂抖动后回落 1,000/s 稳态 |
| Stage 3 | 1,500 msg/s | 44,955 / 42,421 | 6.6 / 34 / 104ms | 62 / 1,995 / 3,000ms | 抵达单机单 JVM + 本地 PG E2E 拐点 |
| Stage 4 | 2,000 msg/s | 59,960 / 36,520 | 7.2 / 40 / **100ms** | 855 / 11,200 / 13,500ms | 入口 2,000/s 零退化；20s drain 窗口 100% 追平 |

- **全表守恒（T0 + T2 + T3 合计 180,019 条）**：`im_message_history = 180,019`、`im_message_id_mapping = 180,019`、`im_conversation_sequence = 5,000`、`im_user_conversation = 10,000`、`im_device_conversation_delivery = 10,000`。
- **关键对比**：PG 17 在 T2（1w × 500/s）同机 `all-in-one` 对比中，ACK / E2E P99 由 Mongo 8.0 的 `1,565 / 1,695ms` 降至 `12 / 34ms`（热库）；熔断器拆分（断链快断 + 超时 AIMD + 单探针 `HALF_OPEN`）后，T3 20s 截断窗口完成率由 `83.39%` 提升至 `94.42%`（drain 峰值 `3,493 msg/s`，0 fallback，0 DLT）。

---

## 三、分布式集群 Chaos 故障演练基线

工具：`server/perf/chaos/run-chaos.sh`（双 `postoffice` + Mongo 2 分片副本集 + Redis 3M3S Cluster + Kafka 4.2，20 VU / 10 msg/s 活跃流量）：

| 场景 | 故障注入 | 发送 / 接受 / 落库去重 | 守恒与恢复结论 |
| --- | --- | --- | --- |
| `postoffice-restart` | `kill -9 postoffice-2`，5s 后重启（12s 就绪） | 171 / 171 / 171 | 零丢 ACK 消息、零重复；重启后跨节点投递与同端互踢自动恢复 |
| `redis-short-outage` | `kill -9` Redis Cluster 主节点，10s 内主从切换并拉回 | 340 / 298 / 298（42 显式失败） | `298 + 42 = 340` 快速失败，零假成功、零重复；集群恢复 16384 槽正常 |
| `kafka-broker-unavailable` | 停 Kafka Broker 8s 后重启 | 391 / 365 / 391 | 宕机期 26 条显式报错，恢复后 Producer 重试落盘并全部送达，零丢失零重复 |
| `mongo-primary-stepdown` | `shard1RS` 主节点 `rs.stepDown(15)` | 340 / 340 / 340 | 100% 接受/送达/ACK，零重复，`readSeq > maxSeq` 异常数 = 0，批写器积压归零 |

---

## 四、待补齐的多机生产级压测矩阵

当前单机套件仅覆盖纯单聊 TCP 与小规模双网关 WS，生产上线百万 DAU 前需在独立多机 Linux Epoll + PgBouncer/Mongo Sharded + Redis Cluster（64–96 GB）+ 3-Broker Kafka 环境下补齐：

1. **大规模长连接容量**：10w → 30w → 100w 长连接建连、心跳批刷与重连风暴（50,000 conn/s `AUTH` + 增量会话同步）；
2. **混合业务流量**：单聊 + 500 人普通群写扩散 + 5,000 人超级群读扩散（`SuperGroupSeqNudgeService` 游标轮转）+ `CHAT_DELIVERY` / `CHAT_READ` 并发；
3. **离线推送隔离**：30% 离线触发 `postbox`，注入单厂商 5s 慢抖验证 `Semaphore(24)` 舱壁与 `AMBIGUOUS` 15s 租约重试恢复；
4. **MySQL 8.4 同口径压测**：验证 32 路 KEY 分区与 InnoDB 并发批写下的 P99 与零死锁表现。

<a id="batch-write"></a>

## 五、批量分号与历史持久化对照（2026-12-21）

独立 JDBC 微基准。客户端为 Linux x86_64、i5-14600KF、JDK 25，远端 PostgreSQL 16.13、JDBC 42.7.14、同步提交开启，Redis 独立逻辑库。每批 100 条新消息，固定 256 字节正文、无附件，分别写同一会话和 100 个会话。每组重建初始数据，使用历史表和映射表的主键与二级索引，校验行数、身份关联、连续 seq 和会话上界。测试期间使用独立 schema 和有 TTL 的随机键，结束后清理。

**第一轮**　单连接、无并发竞争，三轮轮换顺序。A–D 每轮 6 批，预热 2 批，E–H 每轮 100 批，预热 12 批。表内为三轮各指标的中位数。耗时单位为毫秒，分号阶段含该组的锁和身份查询，写入阶段含历史和映射，提交另计。A–D 样本少，仅用于识别逐条往返成本。共 48 组、254,400 条计时消息核账通过。

| 组别 | 单会话 吞吐（条/s） | 分号 / 写入 / 提交 | 整批 P99 | 100 会话 吞吐（条/s） | 分号 / 写入 / 提交 | 整批 P99 |
| --- | ---: | --- | ---: | ---: | --- | ---: |
| A 逐条分号、写入、提交 | 719 | 44.70 / 40.27 / 55.37 | — | 679 | 45.93 / 42.94 / 56.99 | — |
| B 逐条分号与写入、整批提交 | 1,260 | 38.03 / 39.13 / 0.70 | — | 1,372 | 34.57 / 38.59 / 0.66 | — |
| C 仅批量分号、整批提交 | 2,452 | 0.65 / 39.34 / 0.61 | — | 2,519 | 1.58 / 37.53 / 0.60 | — |
| D 仅多行写入、整批提交 | 2,492 | 36.53 / 2.00 / 0.69 | — | 2,548 | 36.55 / 2.10 / 0.68 | — |
| E PG 批量分号与多行写入 | 32,853 | 0.52 / 1.90 / 0.62 | 5.23 | 24,660 | 1.44 / 1.99 / 0.63 | 5.90 |
| F PG 会话锁、批查身份、批量分号与多行写入 | 10,108 | 6.43 / 2.11 / 0.72 | 20.12 | 8,173 | 9.08 / 2.30 / 0.86 | 21.94 |
| G Redis 热号段与多行写入 | 31,401 | 0.44 / 2.03 / 0.73 | 7.11 | 24,367 | 1.47 / 2.08 / 0.63 | 8.01 |
| H 批查身份、Redis 热号段与多行写入 | 10,688 | 6.52 / 2.09 / 0.80 | 16.29 | 7,457 | 10.06 / 2.39 / 0.95 | 25.61 |

**解读**　整批提交后，批量分号和多行持久化分别消除一组逐条往返。F 相对 H 的吞吐在单会话低 5.4%，100 会话高 9.6%。两种分布的优劣方向相反，不能据此选定分号后端。E、G 均省略身份校验，仅用于拆分成本。

**口径限制**　逐条分号使用 UPDATE 后 SELECT，PG 批量分号按会话聚合 JDBC batch，F 直接利用有序行锁返回的旧上界。G、H 在计时外预留足量号段，计时内按会话流水线执行项目 Lua 的 EVALSHA。F、H 只查业务三元组，实际入站还有 serverMsgId 预查。未经过 jOOQ、Kafka、组批等待、Redis 换段或会话视图维护。单会话代表同批集中度，多写者争用仍需单测。不得将满批吞吐换算为整条链路容量。

**第二轮**　固定 F、H 两条路径，在各自路径内仅替换身份查询。以 100 个不同的业务三元组为参数，对照行值 IN 与 JOIN (VALUES ...) 匹配全部三列。每组预热 12 批，每轮 100 批，三轮轮换顺序。24 组、240,000 条计时消息核账通过。下表为吞吐中位数与整批 P99 中位数。

| 分号与查重 | 单会话（条/s） | P99（ms） | 100 会话（条/s） | P99（ms） |
| --- | ---: | ---: | ---: | ---: |
| PG 行锁 + IN | 11,354 | 15.51 | 8,963 | 19.64 |
| PG 行锁 + VALUES JOIN | 24,565 | 7.22 | 20,193 | 8.47 |
| Redis 热号段 + IN | 10,770 | 16.77 | 7,418 | 24.95 |
| Redis 热号段 + VALUES JOIN | 25,099 | 8.71 | 20,823 | 6.80 |

**取舍**　PG 锁内改用 VALUES JOIN 后吞吐分别为原来的 2.16 和 2.25 倍，同条件下较 Redis 热号段低 2.1% 和 3.0%。优先在 [JdbcMessageHistoryRepository.findMappingsByClientIdentities](../../infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/history/JdbcMessageHistoryRepository.java#L560) 验证查询形态。保持请求三元组去重，避免 JOIN 放大返回行。当前样本均为新消息，每轮从空表开始，尚需用大表、命中和混合重放验证执行计划及返回一致性。两轮结果独立比较。

本次独立探针和原始 CSV 保存在本地忽略目录 `server/perf/artifacts/batch-write-20261221/`。JDK 25 使用 PostgreSQL JDBC 42.7.14 运行 `CheeseBatchBench.java 100 6 12 2` 和 `CheeseIdentityBench.java 100 6 12 2`。连接参数由 `CHEESE_BENCH_JDBC_URL`、`CHEESE_BENCH_JDBC_USER`、`CHEESE_BENCH_JDBC_PASSWORD`、`CHEESE_BENCH_REDIS_HOST`、`CHEESE_BENCH_REDIS_PASSWORD`、`CHEESE_BENCH_REDIS_DB=8` 提供。

<a id="pg-contention"></a>

## 六、PostgreSQL 并发写入与大表身份查重（2026-12-21）

沿用第 5 节的客户端、远端 PostgreSQL 16.13 和同步提交。三项实验串行运行，使用合成数据和独立 schema。结果适用于本次 JDBC 原型。写入和大表查询分开测量，尚未覆盖已有百万行映射时的并发写入。

### 6.1 会话行锁与批量写入

每写者一条连接，预热后同步起跑。事务依次按会话 ID 升序锁行、用 VALUES JOIN 批查新身份、按会话更新序号、批写历史和映射、提交。每组重建数据，预建会话行，正文 256 字节。每批 100 条时每个写者预热 6 批、计时 50 批，每批 10 条时预热 8 批、计时 100 批。13 种组合各运行三轮，两档共 78 组、954,000 条计时消息。未出现 SQL 或提交错误，各会话 seq 连续、上界与预期行数一致，历史与映射关联核账全部通过。

下表为三轮中位数。吞吐按所有写者完成计时批次的墙钟时间计算，延迟是单批事务毫秒数。独立会话每个写者独占一个会话，同一热点指所有写者争用一行。少于 100 批的单轮 P99 实为该轮最大值。

| 每批条数 | 写者 | 独立会话条/s | 独立 P99 | 同一热点条/s | 热点 P99 | 热点 FOR UPDATE P99 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 1 | 26,489 | 7.29 | 24,407 | 12.28 | 0.53 |
| 100 | 2 | 46,801 | 10.55 | 25,980 | 11.49 | 7.20 |
| 100 | 4 | 78,331 | 12.78 | 18,359 | 39.95 | 33.14 |
| 100 | 8 | 109,774 | 19.03 | 12,899 | 265.24 | 259.43 |
| 10 | 1 | 4,509 | 3.47 | 4,191 | 7.27 | 1.41 |
| 10 | 2 | 10,837 | 4.27 | 5,380 | 6.23 | 3.54 |
| 10 | 4 | 17,385 | 4.22 | 3,278 | 23.64 | 19.27 |
| 10 | 8 | 30,943 | 4.90 | 2,891 | 108.99 | 106.81 |

**锁竞争**　FOR UPDATE 耗时包含网络、查询与读回。每 50 ms 仅采样本轮活跃写连接，8 写者争同一行时，100 条批中有 1,140/1,275 个活跃样本处于 Lock 等待，10 条批为 1,050/1,151。独立会话同档分别为 0/128、0/51。样本比例仅用于判断阻塞来源。

**冷热混合**　8 写者每批均含 80% 同一热点与 20% 各自独立会话时，100 条批吞吐 11,310 条/s，整批 P99 270.26 ms。10 条批为 3,503 条/s、89.37 ms。改用 4 个写者争同一热点、另 4 个各写独立会话，100 条批的热点与独立会话 P99 分别为 65.01、17.00 ms，10 条批分别为 27.22、3.53 ms。两组热点写者数量、负载比例不同，仅用于观察同事务牵连与独立写入的差异。

### 6.2 映射表查重

按现有映射表七列、复合主键与三个二级索引构建 UNLOGGED 表，填充后 ANALYZE。10 万行含索引约 45 MiB，100 万行约 480 MiB，实例 shared_buffers 为 128 MiB。半数记录属于同一热点，余下分布在 1,000 个会话。每次取 100 个不同身份，交替执行三元组 IN 与 VALUES JOIN，逐条比对七列和返回数量。每组预热 20 次、计时 150 次，24 组共 3,600 次计时查询通过。计时含参数绑定、执行与结果读取。未清操作系统缓存。

| 百万行查询 | 命中率 | IN 均值 / P99（ms） | VALUES JOIN 均值 / P99（ms） |
| --- | ---: | ---: | ---: |
| 同一热点 | 0% | 0.899 / 3.351 | 0.726 / 1.537 |
| 同一热点 | 50% | 1.287 / 2.156 | 1.157 / 1.612 |
| 同一热点 | 100% | 1.581 / 2.185 | 1.425 / 1.824 |
| 分散会话 | 0% | 1.135 / 1.508 | 1.016 / 1.305 |
| 分散会话 | 50% | 1.356 / 2.350 | 1.250 / 2.334 |
| 分散会话 | 100% | 1.587 / 2.340 | 1.468 / 3.037 |

百万行场景中 VALUES JOIN 的均值低 7.5%–19.2%，分散全命中时 P99 较高。10 万行分散全命中时也出现尾延迟波动，VALUES JOIN 均值 2.433 ms、P99 48.503 ms，IN 分别为 1.878、6.448 ms。代表性 EXPLAIN 显示 IN 通过 BitmapOr 合并主键索引，VALUES JOIN 通过 Nested Loop 逐键查主键。未命中键使用不同前缀，另用相同前缀复查执行计划影响。

### 6.3 执行计划复核与决策

重新生成 100 万行，固定 50% 命中。未命中键保留相同前缀和数字范围。每个模式和分布各交替执行两种 SQL，预热后每条语句计时 150 次，共 1,800 次，校验全部返回值及当前连接 pg_prepared_statements 计划计数。只设置测试连接的 plan_cache_mode。

| 模式 | 热点 IN / VALUES JOIN 均值（ms） | 分散 IN / VALUES JOIN 均值（ms） |
| --- | ---: | ---: |
| 默认自动选择 | 1.931 / 1.737 | 1.543 / 1.432 |
| 强制自定义计划 | 3.729 / 1.655 | 1.962 / 1.383 |
| 强制通用计划 | 1.563 / 1.408 | 1.487 / 1.392 |

自动选择下四条语句计时期均为 150 次通用计划、0 次自定义计划。查询形态对自定义计划的影响更大。第 5 节的两倍以上提升限定在当时的小表批写场景，不能归因于单一因素或推广到大表。保留 PostgreSQL 默认计划配置。

**架构取舍**　按会话分区、跨会话并行，复用 [IngressMessagePublisher](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/IngressMessagePublisher.java#L28) 的现有队列顺序。普通群以 groupId 分区，8 写者同时抢同一行是压力上界。通知需单独验证，[队列键](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/util/ConversationIdUtil.java#L38)使用发送人和接收人，个人通知的[持久身份](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/util/ConversationIdUtil.java#L56)使用 n:receiverId。多个发送人可能从不同分区并发推进同一行。优先对齐现有分区键和持久会话身份，无需新增锁服务或专用队列。

**复跑**　独立探针、CSV、代表性计划和汇总脚本在本地忽略目录 `server/perf/artifacts/pg-contention-20261221/`，仅需 JDK 25、PostgreSQL JDBC 42.7.14 和第 5 节的三个 JDBC 环境变量。使用有建 schema 权限的专用测试库，在该目录运行下列命令。各次仅清理本轮随机 schema。

```bash
java -cp "$PG_JAR" Lookup.java 100000,1000000 150 >lookup.csv 2>lookup-plans.log
java -Dbatch=100 -cp "$PG_JAR" Writers.java 50 6 3 all 0 >writers100.csv
java -Dbatch=10 -cp "$PG_JAR" Writers.java 100 8 3 all 0 >writers10.csv
java -cp "$PG_JAR" PlanMode.java 1000000 150 >plans.csv 2>plans.log
python3 writer_summary.py writers100.csv writers10.csv
```

<a id="tcp-940bb8c7"></a>

## 七、消息链路重构后 1 万 TCP 复测（2026-12-22）

基线提交 `940bb8c7`。Linux x86_64，20 逻辑核、15 GiB 内存，JDK 25，Redis 8.12.1，服务、中间件和 Go 压测器同机。使用独立空库和队列。原始记录位于本机 `server/perf/artifacts/tcp-1w/940bb8c7/`，按模式和用例保存 `summary.json`、Prometheus 快照、进程采样与落库计数。

沿用 `server/perf/tcp-1w/04-run-suite.sh` 的单聊负载。T0 为 20 连接冒烟。T1–T3 均在 10 秒内建立 10,000 条连接，心跳间隔 30 秒。T1 保持 75 秒，T2 以 500 条/秒发送 60 秒，T3 依次为 500、1,000、1,500、2,000 条/秒。T2、T3 开启送达回执、关闭已读回执，停止发送后分别等待 15、20 秒。阶段实收包含之前积压的消息，分位数从负载开始累计。最终 E2E 只统计窗口内收到的消息。

### PostgreSQL 单体

`bootstrap-all`，堆 2–3 GiB，Chronicle 每主题 8 分区，PostgreSQL 16.16，连接池上限 32，本地对象存储。顺序 T0 → T2 → T3 → T1。第二节的 macOS ARM64、PG 17 数据仅供参考。

| 用例或阶段 | 发送 | Broker ACK | 唯一实收 | ACK P99 (ms) | E2E P99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| T2 稳态含排空 | 29,995 | 29,995 | 29,995 | 22 | 122 |
| T3 500/s × 30s | 15,000 | 14,995 | 14,990 | 6.5 | 32 |
| T3 1,000/s × 30s | 30,000 | 29,995 | 29,988 | 8.1 | 35 |
| T3 1,500/s × 30s | 44,895 | 44,890 | 44,871 | 37 | 2,500 |
| T3 2,000/s × 30s | 59,480 | 59,488 | 20,024 | 675 | 19,250 |
| T3 全程含排空 | 149,375 | 149,375 | 139,550 | 675 | 24,000 |

T2 通过。T3 未通过，停止发送时积压 39,502 条，20 秒追回 29,677 条，仍缺 9,825 条，窗口送达率 93.42%。送达回执发出 139,550、处理 139,541。T0、T2、T3 共 179,569 条，历史表与映射表按会话、发送者、客户端消息 ID、服务端消息 ID 和 seq 全连接核验，未匹配 0 条，5,000 个会话的条数、最大 seq 和提交上界一致。未验证离线补拉。

### PostgreSQL 六微服务

postbook、postmaster、postbox、postman、postoffice、postdesk 各一个 JVM，PostgreSQL 16.16 独立空库，每池上限 32，数据库连接上限 240。Kafka 3.9.0 单节点，ingress、delivery、group-fanout、offlinepush 分别 32、32、16、64 分区，副本数 1。Consul 1.20.2。用例顺序、发送速率、阶段和排空时长与单体一致。

| 用例或阶段 | 发送 | Broker ACK | 唯一实收 | ACK P99 (ms) | E2E P99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| T2 稳态含排空 | 29,830 | 29,830 | 29,830 | 795 | 1,865 |
| T3 500/s × 30s | 14,985 | 14,975 | 14,965 | 71 | 230 |
| T3 1,000/s × 30s | 29,880 | 29,880 | 29,870 | 123 | 370 |
| T3 1,500/s × 30s | 44,955 | 44,950 | 44,930 | 260 | 505 |
| T3 2,000/s × 30s | 59,860 | 59,756 | 59,320 | 530 | 585 |
| T3 全程含排空 | 149,680 | 149,680 | 149,680 | 530 | 585 |

T2、T3 均通过。T3 停发时差 595 条，排空期收齐，送达回执处理 149,680 条。14:10:00 postman 记录一次批量投递瞬态失败（`remote_failed`），直推失败计数增加 1，收端无缺失、无重复。两组 T2、T3 均为 10,000 连接鉴权成功，无非预期断连。微服务 T3 期间主机 4 GiB 交换空间接近用满。每种拓扑各跑一轮，T3 最高档仅持续 30 秒，长期稳态容量与重构前后性能差值未测定。

微服务 T0、T2、T3 共 179,709 条，历史表和映射表逐条核验，未匹配 0 条，5,000 个会话的条数、最大 seq 和提交上界一致。两组 T0 均收齐 199 条，T1 均保持 10,000 个连接且无非预期断连，单体心跳收发均为 26,581 次，微服务均为 26,604 次。八个用例中仅单体 T3 未通过。

<a id="tcp-20261228"></a>

## 八、PostgreSQL 双模式 1 万 TCP 阶梯压测（2026-12-28）

基线提交 `9bf7017a`。应用与压测节点为 Linux x86_64（Intel Core i5-14600KF，10 核 20 线程，JDK 25，Netty Epoll），单体模式可用内存 15 GiB，六微服务模式可用内存 21 GiB；PostgreSQL（独立空库 `cheese_im_perf`）、Redis（独立逻辑库 DB 9）与 Consul 部署在独立局域网主机，Kafka 4.2.2（KRaft 单节点，8 个 Topic 各 12 分区 / RF=1，堆 `-Xms512m -Xmx1g`）与 Go `tcp-loadgen` 运行于应用节点。

沿用 `server/perf/tcp-1w/04-run-suite.sh` 单聊负载，双模式采用完全一致的测试曲线：
- **T0**：20 连接，10 msg/s × 20s，开启 `CHAT_DELIVERY` 与 `CHAT_READ`；
- **T1**：10,000 连接（15s 爬坡），纯心跳 30s 间隔 × 2m；
- **T2**：10,000 连接（15s 爬坡），500 msg/s × 2m（排空 15s），开启 `CHAT_DELIVERY`；
- **T3**：10,000 连接（15s 爬坡），500 → 1,000 → 1,500 → 2,000 msg/s 各持续 1m（排空 20s），开启 `CHAT_DELIVERY`。

### 8.1 双模式汇总对比

| 用例 / 指标 | 模式 A：`bootstrap-all`（Chronicle 8p + injvm） | 模式 B：6 独立微服务（Kafka 12p + Dubbo + DirectPush） |
| --- | --- | --- |
| **T0 冒烟（20 连）** | 199 / 199 / PG `199`，ACK P99 `106ms`，E2E P99 `255ms` | 199 / 199 / PG `199`，ACK P99 `460ms`，E2E P99 `1,200ms`（冷启动预热） |
| **T1 纯心跳（1w 连 × 2m）** | 10,000/10,000，AUTH P99 `12.0ms`，快心跳 `176,158` 次，JVM RSS `2,113 MB` | 10,000/10,000，AUTH P99 `5.6ms`，快心跳 `176,101` 次，Swap `0 MB` |
| **T2 稳态（1w 连 × 500/s × 2m）** | 59,995 / 59,995 / PG `59,995`，ACK P50/P99 `3.2 / 21ms`，E2E P50/P99 `20 / 95ms` | 59,945 / 59,945 / PG `59,945`，ACK P50/P99 `11.0 / 540ms`，E2E P50/P99 `36 / 1,195ms`（首秒预热抖动） |
| **T3 阶梯（1w 连 × 500→2,000/s × 4m）** | 299,930 / 299,930 / PG `299,930`，ACK P50/P99 **`4.1 / 27ms`**，E2E P50/P99 `29 / 685ms`（max `1,454ms`） | 299,985 / 299,985 / PG `299,985`，AUTH P99 **`3.1ms`**，ACK P50/P99 **`8.7 / 42ms`**，E2E P50/P99 **`35 / 137ms`**（max `518ms`） |
| **T3 峰值内存（RSS）** | 单 JVM `2,907 MB` + loadgen `414 MB`（0 Swap 增长） | 6 JVM 合计 `7,214 MB`（`postoffice` 1,796 / `postmaster` 1,311 / `postbook` 1,272 / `postman` 1,256 / `postbox` 767 / `postdesk` 642 MB），Swap `0 MB` |
| **正确性与守恒** | 合计 360,124 条 100% 守恒；0 错、0 重、0 乱序、0 丢失、0 断连 | 合计 360,129 条 100% 守恒；0 错、0 重、0 乱序、0 丢失、0 断连 |

### 8.2 T3 分阶梯延迟对比（10,000 连接，每档 60s）

| 阶段（速率） | 单体 ACK P99 | 微服务 ACK P99 | 单体 E2E P50 / P99 | 微服务 E2E P50 / P99 |
| --- | ---: | ---: | --- | --- |
| Stage 1（500 msg/s） | 9.6 ms | 15 ms | 20 / 37 ms | 32 / 48 ms |
| Stage 2（1,000 msg/s） | 28 ms | 16 ms | 24 / 240 ms | 32 / **49 ms** |
| Stage 3（1,500 msg/s） | 34 ms | 22 ms | 26 / 960 ms | 33 / **70 ms** |
| Stage 4（2,000 msg/s，全程累计） | **27 ms** | 42 ms | 29 / 685 ms | 35 / **137 ms** |

### 8.3 分段耗时与关键结论

1. **高吞吐尾延迟由队列并行度与直推隔离决定**：在 1,500–2,000 msg/s 下，单体模式 `delivery_queue_wait` max 达 `1,373 ms`、`route_and_direct_push` max 达 `1,282 ms`；拆分为 6 独立微服务 + Kafka 12 分区后，`postman` 的 `route_and_direct_push` 均耗降至 **`3.58 ms/批`**（max `109.5 ms`），`gateway_direct_push_total{result="delivered"} = 720,258` 零降级，T3 E2E P99 由 `685 ms` 降至 **`137 ms`**（5× 改善）。
2. **PostgreSQL 历史事务远未触及瓶颈**：2,000 msg/s 下，`postmaster` `history_persist`（`commitBatch`）均耗仅 `3.5 ms/批`（单体）与 `4.56 ms/批`（微服务），所有 write-behind writer `backlog_oldest_age = 0`，`drop / sync_failed = 0`。
3. **PostgreSQL 连接池与 PgBouncer 必要性验证**：六微服务中 `postbook`、`postmaster`、`postman` 各配置默认 Hikari 上限 32（合计 96 连接），在 PostgreSQL 默认 `max_connections = 100` 下几乎占满连接配额，导致压测期间额外直连核账触发 `too many clients already`；生产拆分部署必须前置 PgBouncer Transaction Pooling 或按服务收紧连接池上限。

---

<a id="p1-hotspot-group-20261228"></a>

## 九、P1 热点会话、普通群写扩散与超级群读扩散实测（2026-12-28）

- **测试环境**：Linux x86_64（Intel Core i5-14600KF 10C/20T，21 GiB 内存），JDK 25，Linux Epoll；6 独立微服务（`postbook` / `postmaster` / `postbox` / `postman` / `postoffice` / `postdesk`）+ 本地单节点 KRaft Kafka 4.2.2（12 分区 / RF=1）+ 外置 PostgreSQL + Redis + Consul。
- **连接池基线**：采用按服务收敛后的默认 Hikari 配额（`postmaster=20`、`postbook=16`、`postman=12`，合计 48 连接）。
- **压测工具**：扩展后的 `server/perf/tcp-loadgen`（支持 `--scenario direct --hot-ratio`、`--scenario normal-group`、`--scenario super-group` 与 `--delivery-ack-interval 250ms` 批量送达水位确认）。

### 9.1 T7 热点会话对比（2,000 连接 / 1,000 会话对，1,000 msg/s × 30s）

| 场景 | 热点占比 | 受理 / 送达 / PG 历史 | ACK P50 / P99 | 热会话 E2E P50 / P99 / Max | 冷会话 E2E P50 / P99 / Max | 观测 |
| --- | ---: | --- | --- | --- | --- | --- |
| **T7-00** | 0%（均匀基线） | 29,940 / 29,940 / 29,940 | 12 / 180 ms | — | 58 / 570 / 682 ms | 首轮为 1,000 对新会话建 2,000 条视图与版本日志 |
| **T7-50** | 50%（1 对 500/s） | 30,000 / 30,000 / 30,000 | **7.2 / 16 ms** | **31 / 63 / 103 ms** | **30 / 74 / 104 ms** | 0 错 0 漏 0 重；冷会话未被热点显著拖慢 |
| **T7-90** | 90%（1 对 900/s） | 29,230 / 29,230 / 29,230 | **6.8 / 76 ms** | **32 / 122 / 174 ms** | **35 / 122 / 161 ms** | 单发件人 450/s 触发网关 `1006 RATE_LIMITED` 760 条；已受理 100% 送达且冷热 P99 持平 |

### 9.2 T5 普通群写扩散实测（50 / 200 / 500 人群，每档 30s）

采用 250ms 按会话批量送达水位 ACK（对齐真实 SDK 语义），逐成员精确核账 `(成员数 - 1) × 受理数`：

| 场景 | 群人数（放大倍数） | 上行速率 / 受理 / PG 历史 | 应收 / 实收（送达率） | 有效投递吞吐 | ACK P50 / P99 | E2E P50 / P99 / Max | 水位 ACK 处理 |
| --- | --- | --- | --- | ---: | --- | --- | --- |
| **T5-50** | 50（49×） | 100/s · 2,999 / 2,999 | 146,951 / 146,951 (**100%**) | 4,898 delivery/s | 7.0 / 69 ms | 44 / 154 / 207 ms | 5,888 / 5,890 |
| **T5-200** | 200（199×） | 40/s · 1,199 / 1,199 | 238,601 / 238,601 (**100%**) | 7,953 delivery/s | **8.9 / 34 ms** | **54 / 118 / 201 ms** | 22,877 / 22,877 (**100%**) |
| **T5-500** | 500（499×） | 20/s · 599 / 599 | 298,901 / 298,901 (**100%**) | **9,963 delivery/s** | **15 / 44 ms** | **77 / 245 / 368 ms** | 54,404 / 54,404 (**100%**) |

> 对比说明：首轮未启用批量送达 ACK 时，T5-500 在 30s 内向网关产生 298,883 次逐条 `CHAT_DELIVERY`（~10,000 ACK/s），触发 `postoffice` 状态池背压（`1902 SERVICE_UNAVAILABLE`），但期间聊天消息仍保持 `298,901 / 298,901`（100%）零丢失且 E2E P99 仅 `131 ms`，直接验证了网关三池隔离的有效性；开启 250ms 批量水位 ACK 后，T5-200 与 T5-500 均零报错、100% 通过。

### 9.3 T6 超级群读扩散与节流水位提示实测（1,000 / 5,000 在线成员，50 msg/s × 20s）

| 场景 | 在线成员数 | 受理 / PG 历史 | 写扩散消息帧 | ACK P50 / P99 | `SEQ_NUDGE` 总数 | 触达去重成员（覆盖率） | 最高提示 seq | HTTP 抽样补拉（含尾成员） |
| --- | ---: | --- | ---: | --- | ---: | --- | ---: | --- |
| **T6-1000** | 1,000 | 1,000 / 1,000 | 0 | 9.7 / 76 ms | 12,000 | 1,000 / 1,000 (**100%**) | 1,000 | 20 / 20 收敛（首轮 P99 `204 ms`） |
| **T6-5000** | 5,000 | 1,000 / 1,000 | 0 | **9.5 / 27 ms** | 30,000 | **5,000 / 5,000 (100%)** | 1,000 | 游标轮转覆盖至尾成员 `#4999` |

### 9.4 阶段耗时与实测发现

1. **实测捕获并修复微服务专属 Dubbo 序列化缺陷**：首轮 T6 压测中 `SuperGroupSeqNudgeService` 经 `ControlNotificationDispatcher` 下发携带多态 `DispatchPayload` 的 `ServerEnvelope` 时被 Dubbo 3 `STRICT` 序列化安全检查拦截，导致集群模式所有 `SEQ_NUDGE` 静默失败；在 `common-api` 新增 `security/serialize.allowlist` 后，二轮 T6-1000 与 T6-5000 均实现 100% 成员触达。
2. **热点会话批锁与群扇出开销可控**：全程 28,275 批 `history_persist` 均耗 **`5.44 ms/批`**（max `484 ms`），4,099 批 `group_fanout` 均耗 **`12.78 ms/批`**（max `75.8 ms`），54,010 批 `route_and_direct_push` 均耗 **`6.13 ms/批`**（max `82.9 ms`）；6 个微服务稳态合计 RSS 为 **`6.41 GB`**。
3. **单 IP 共享外置 Consul 限流观测**：6 个 JVM 同机共用单 IP 访问外置 Consul 时触发 Consul `429 Too Many Requests` 并发连接限流，导致压测尾段 `postbook -> postmaster` 服务发现短暂清空；生产多机独立 Pod 部署或本地 Agent 转发可消除该瓶颈。

---

<a id="t10-fault-injection-20261228"></a>

## 十、T10 消息链路故障注入演练（PostgreSQL + Kafka 6 微服务，2026-12-28）

- **测试环境**：Linux x86_64（Intel Core i5-14600KF 10C/20T，21 GiB 内存），JDK 25，Linux Epoll；6 独立微服务 + 本地 KRaft Kafka 4.2.2（12 分区 / RF=1）+ 本地 Consul 1.20.2（`http_max_conns_per_client=2000`）+ 外置 PostgreSQL + Redis。
- **验证目标**：活跃 TCP 流量下注入核心进程强杀（`kill -9`）、Redis 全量清空（`FLUSHDB`）、客户端重放相同 `clientMsgId` 及群成员踢出后旧版本重放，核对恢复时间、PostgreSQL 历史守恒、零重复序号/身份与越权 fail-closed。

| 场景 | 故障注入 | 恢复耗时 | 受理 / 实收 / PG 历史 | 守恒与不变量结论 |
| --- | --- | --- | --- | --- |
| **T10-A（`postmaster` 强杀）** | 200 连 200/s × 35s，T=13s `kill -9 postmaster`，停 5s 后重启 | Readiness UP **12s**（max E2E `13.29s`） | 6,994 / 6,994 / 6,994 (**100%**) | 0 丢 0 重 0 断连，`dup_seq=0`、`dup_identity=0`；Kafka `INGRESS` 缓冲全量自动追平 |
| **T10-B（`postman` 强杀）** | 200 连 200/s × 35s，T=13s `kill -9 postman`，停 5s 后重启 | Readiness UP **10s**（max E2E `13.57s`） | 7,000 / 7,000 / 7,000 (**100%**) | 0 丢 0 重 0 断连，`dup_seq=0`、`dup_identity=0`；历史写入零中断，`DELIVERY` 全量追平 |
| **T10-C（Redis 全量清空）** | 200 连 200/s × 25s，T=13s 执行 `FLUSHDB` 清空路由、幂等键与热水位 | 路由清空后在线直推降级（1,996/5,000），HTTP 同步即时 **100%** | 5,000 / 1,996（在线）/ 5,000 PG (**100%**) | `dup_seq=0`、`dup_identity=0`；抽样 8 对会话（400/400 条）经 `/sync/incremental` + `/max-seqs` + `/sync/pull` 100% 补齐 |
| **T10-D（`postoffice` 强杀 + 重放 + 踢群隔离）** | `kill -9 postoffice` 重启后重放单聊 5 条 + 群聊 3 条相同 `clientMsgId`；踢出成员 `t10d_b`（`v1→v2`）后发 `g4(v2)` 并重放 `g3(v1)` | Readiness UP **7.26s** | 单聊 5/5、群聊 4/4（重放 0 新增） | 相同 `clientMsgId` 返回原 `serverMsgId`，`g3` 维持 `membership_version=1`、`g4` 为 `v=2`；已踢出成员 `max-seqs` 与 `pull` 均返回 0 条（fail-closed），在群成员完整拉取 `[1,2,3,4]` |

---

<a id="t9-reconnect-storm-20261228"></a>

## 十一、T9 断线重连风暴与离线同步隔离实测（PostgreSQL + Kafka 6 微服务，2026-12-28）

- **测试环境**：Linux x86_64（Intel Core i5-14600KF 10C/20T，21 GiB 内存），JDK 25，Linux Epoll；6 独立微服务 + 本地 KRaft Kafka 4.2.2（12 分区 / RF=1）+ 本地 Consul 1.20.2 + 外置 PostgreSQL + Redis。
- **并发叠加设计**：总计 **11,000** 并发 TCP 连接同落单节点 `postoffice`——**活跃组**（1,000 连接 / 500 对以 500 msg/s 持续发送 60s）与**风暴组**（10,000 连接执行 2 轮集中全量断开并在 3s 内重连鉴权，每轮重连后以 64 并发执行 500 路 HTTP `/sync/incremental` + `/max-seqs`，合计 2,000 次 HTTP 同步请求）同时运行。

| 组别 | 规模与负载 | 成功率 / 守恒 | 关键吞吐 | 关键延迟（P50 / P95 / P99 / Max） | 结论 |
| --- | --- | --- | --- | --- | --- |
| **活跃基线（无风暴）** | 1,000 连，500/s × 30s | 14,995 / 14,995 / PG 14,995 (**100%**) | 500 msg/s | ACK `8.1 / 34 / 69 / 141 ms`<br>E2E `36 / 196 / 310 / 390 ms` | 0 丢 0 重 0 断连（首次建 1,000 条新会话视图） |
| **风暴组（TCP 重连）** | 10,000 连 × 2 轮集中断连重连（3s 爬坡） | 20,000 / 20,000 (**100%**) | **`3,329 conn/s`** AUTH | Reconnect AUTH **`2.5 / 8.4 / 21 / 41 ms`** | 0 建连失败、0 鉴权失败、0 异常断连 |
| **风暴组（HTTP 同步）** | 每轮 500 用户 × 2 轮（64 并发，`/sync/incremental` + `/max-seqs`） | 1,000 / 1,000 (**100%**, 0 条 `429`) | 2,000 HTTP 次 | HTTP 同步 **`101 / 660 / 700 / 715 ms`** | `postdesk` → `postbook` 同步零失败、零限流误伤 |
| **活跃组（风暴期间）** | 1,000 连，500/s × 60s（与 10k 重连风暴并发） | 29,995 / 29,995 / PG 29,995 (**100%**) | 500 msg/s | ACK **`7.1 / 13 / 26 / 66 ms`**<br>E2E **`31 / 61 / 94 / 174 ms`** | 0 丢 0 重 0 断连；三池隔离下 1w 重连风暴未拖垮正常活跃消息（6 JVM RSS `6.55 GB`） |

---

<a id="p02-rejection-convergence-20261228"></a>

## 十二、P0-2 ACK 后群权限拒绝收敛实网验证（6 微服务，2026-12-28）

- **链路契约（零 `.proto` 变更）**：`IngressEventListener` 对已通过网关 L1 缓存受理（`CHAT_SEND_BROKER_ACCEPTED`）但权威群权限拒绝且无持久历史映射的消息，在进入 `INGRESS.DLT` 前先幂等落盘 `ConversationControlEvent(type=7 / MESSAGE_SEND_REJECTED)`，再尽力在线直推 `CHAT_RECV(contentType=7004)`；离线或直推失败由 `postman` `ControlEventDeliveryScheduler` 与客户端 `/api/im/conversations/control-events` 兜底收敛，Go/TS SDK 仅将当前发送者未提交的本地消息收敛为 `FAILED`。

| 演练场景 | 操作步骤 | 实测结果 |
| --- | --- | --- |
| **Drill A（15s L1 缓存窗内踢群 + 在线直推）** | `p02_u1` 发 `m1` 预热网关 L1 缓存 → S2S 踢出群 → 立即发 `m2` | `m2` 77ms 内获 `BROKER_ACCEPTED`；**83 ms** 收到在线 `CHAT_RECV(contentType=7004)`（`code=1103 / NOT_MEMBER`，`clientMsgId/serverMsgId` 精确匹配）；`/control-events` 查到持久化 `type=7`；PG 历史保持 1 条（`m2` 0 落库） |
| **Drill B（ACK 后立即离线）** | 踢群后发 `m2` 获 `BROKER_ACCEPTED` 立即断开 TCP，2s 后调用 `/control-events` | 2s 内返回持久化 `type=7`（`code=1103 / NOT_MEMBER`），离线发送方可靠收敛 |
| **Drill C（已提交重放回归）** | `m3` 提交落盘后踢出发送者，重放相同 `clientMsgId` + 同内容 | 返回原 `serverMsgId`、0 条误拒事件（在线/离线均为 0）、PG 保持 1 条 |

---

<a id="t8-mixed-business-20261228"></a>

## 十三、T8 混合业务压测与状态 ACK 热路径优化（全本地 6 微服务，2026-12-28）

- **测试环境**：Linux x86_64（Intel Core i5-14600KF 10C/20T，21 GiB 内存），JDK 25，Linux Epoll；6 独立微服务 + 本地 PostgreSQL 17.4（`max_connections=200`）+ 本地 Redis 7.4.2 + 本地 KRaft Kafka 4.2.2（12 分区 / RF=1）+ 本地 Consul 1.20.2。
- **混合负载配置（3,000 并发连接，90s 稳态 + 25s 排空）**：单设备单聊（`CHAT_DELIVERY` + `CHAT_READ`）+ 双平台多设备单聊（450 用户 × 2 端 `IOS(1)` + `WEB(5)`，校验双端收件与跨端回显）+ 200 人普通群（10 msg/s，250ms 批量水位 ACK + 已读）+ 1,000 人超级群（5 msg/s，`SEQ_NUDGE` + 抽样 HTTP 补拉）。
- **定位并修复的两项真实瓶颈**：
  1. **状态 ACK 同步冗余查库**：优化前远端中间件下 `postoffice-status-*` 40 线程打满触发 `41,231` 次 `1902 (business_queue_full)`；根因是 `ConversationPermissionServiceImpl.canAccess` 每次无谓查询 `getMinSeq/getDeletedSeq`、`DeliveryStateServiceImpl/ReadStateServiceImpl` 热态下重复查询 `sync_point`，且 `statusThreads` 默认仅 `cores×2`。改为 `canAccess` 零冗余查询 + `ConversationVisibilityResolver.resolveAckWatermark` 热态直读 Redis + `statusThreads = clamp(cores×4, 16, 128)` 后，`1902` 降至 **0**。
  2. **群扩散水位更新竞态**：`GroupFanoutEventListener.fanoutBatch` 原先先 `publishForTargets` 再 `advanceUserMaxSeqBatch`，低延迟下导致 `49 / 122,831` 条群 `CHAT_DELIVERY` 被旧 `uc:max` 截断；调整为先更新热态 `uc:max` 再发布 `DELIVERY` 后，协议误差降至 **0**。

| 维度 | 优化前（远端中间件） | 优化后（全本地 + 状态 ACK / 群水位修复） |
| --- | ---: | ---: |
| 综合判定 / 错误数 | `passed=false`（`1902`=41,231） | **`passed=true`**（`serverErrors=0`，`protocolErrors=0`，`forceLogouts=0`，`disconnects=0`） |
| 发送 / Broker ACK | 45,000 / 45,000 | **44,909 / 44,909（100%）** |
| 在线投递（单设备 + 双端多设备 + 200 人普通群） | 100% | **244,090 / 244,090（100%，0 丢 0 重，跨端回显 66,286）** |
| 送达 / 已读回执 | 96,337 / 124,084 处理 | **`CHAT_DELIVERY` 121,847 / 121,847（100%）**；`CHAT_READ` 53,350 |
| 1,000 人超级群 | 20/20 拉取 | **1,000/1,000 `SEQ_NUDGE` 触达**（44,000 提示）；抽样 20/20 补拉 P50/P99 `27 / 186 ms` |
| 延迟（累计 / 稳态窗口 #6） | ACK P99 92ms / E2E P99 285ms | 累计 ACK P50/P99 `21 / 510 ms`、E2E `123 / 1195 ms`；**稳态窗口 ACK `12 / 46 ms`、E2E `81 / 183 ms`** |
| PG 历史守恒 | 100% | **44,909 / 44,909**（单聊 43,562 + 普通群 898 + 超级群 449，`dup_seq=0, dup_identity=0`） |
| 资源占用 | 0 Full GC | 6 JVM RSS **`6.02 GB`**，**0 Full GC**，PG 连接 `47/200`，Redis 峰值 **`248.3 MB`**，Kafka Lag `0` |

---

<a id="t4-sustained-load-20261228"></a>

## 十四、T4 单聊持续高负载实测（10,000 连接 × 2,000/s × 30 分钟，2026-12-28）

- **测试环境**：同上全本地 Linux x86_64 单机（10C/20T、21 GiB 内存、JDK 25、6 微服务 + 本地 PostgreSQL 17.4 + 本地 Redis 7.4.2 + 本地 Kafka 4.2.2 + 本地 Consul 1.20.2），压测器与全部服务端、中间件共享同一宿主机。
- **首轮暴露并修复的 Redis 容量问题**：默认集群配置下每条消息在 Redis 留下 4 类按消息粒度 Key（`send-inbox` 900s + `ingress-inbox` 900s + `push_state` 3,600s + `delivery-dedup` 120s），合计约 `1.9 KB/msg`，2,000/s 持续 8.8 分钟（106 万条）即写满 2 GB Redis 触发 OOM；在 `profiles/cluster.yml` 收敛 TTL 为 `send-inbox=180s`、`ingress-inbox=180s`、`push-state=300s`、`delivery-dedup=120s` 后（远期唯一性由存储层唯一索引兜底），30 分钟稳态 Redis 内存平稳收敛在 **`~1.00 GB`**（峰值 `1.16 GB`，`evicted_keys=0`，过期回收 `15,940,875` Keys，全程零 OOM）。

### 30 分钟核心指标趋势（每分钟采样）

| 分钟 | 发送速率 | ACK P50 / P99 | E2E P50 / P99 | 累计错误 | 6 JVM RSS | Kafka Lag（in / del） | PG（活跃 / 总连接） | Redis（内存 @ ops/s） | 4 核心服务 GC（YGC，全为 0 FGC） |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **1** | 1,995/s | 78 / 6,900 ms | 185 / 4,900 ms | 0 | 6,267 MB | 445 / 312 | 6 / 45 | 295.6M @ 121k | po 43 / pm 47 / mn 34 / pb 39 |
| **5** | 1,998/s | 1,265 / 7,350 ms | 380 / 1,000 ms | 0 | 6,377 MB | 998 / 367 | 5 / 46 | 977.8M @ 139k | po 186 / pm 197 / mn 122 / pb 150 |
| **10** | 2,000/s | **15 / 174 ms** | **68 / 335 ms** | **0** | 6,477 MB | 331 / 172 | 11 / 46 | 998.7M @ 122k | po 360 / pm 398 / mn 233 / pb 289 |
| **15** | 1,999/s | 1,255 / 12,450 ms | 1,230 / 2,350 ms | **0** | 6,491 MB | 639 / 532 | 3 / 46 | 1,013M @ 93k | po 551 / pm 574 / mn 341 / pb 427 |
| **20** | 1,991/s | 37,650 / 42,100 ms | 2,400 / 13,200 ms | 54,253 | 6,489 MB | 435 / 183 | 2 / 46 | 1,013M @ 70k | po 747 / pm 728 / mn 445 / pb 558 |
| **25** | 1,995/s | 9,750 / 25,000 ms | 2,200 / 12,550 ms | 178,063 | 6,569 MB | 333 / 241 | 10 / 45 | 1.04G @ 89k | po 928 / pm 872 / mn 545 / pb 685 |
| **30** | 1,994/s | 60,000 / 60,000 ms | 31,650 / 35,500 ms | 437,556 | 5,200 MB | 685 / 380 | 4 / 46 | 752.1M @ 65k | po 1,069 / pm 967 / mn 614 / pb 770 |

### 关键结论与暴露的下一阶段优化点

- **长稳底盘健康**：10,000 条 TCP 连接全程 30 分钟 **0 断连**、**0 协议错误**、**609,438 / 609,438 心跳正常**；前 18 分钟（2,158,080 条消息）保持 **0 发送错误**，稳态窗口（第 9–11 分钟）ACK P50/P99 `14–15 / 57–174 ms`、E2E P50/P99 `62–73 / 178–335 ms`；**4 个核心 JVM 全程 0 Full GC**，6 JVM RSS 稳定收敛在 `6.1–6.57 GB` 无泄漏，PG 历史落盘 **`3,334,770` 条且 `dup_seq=0, dup_identity=0`**，排空后 Kafka Lag 归 `0/0`。
- **第 19 分钟起 `1005` 报错根因**：单机同驻压测器（记录 360 万条对账表导致 Go Heap 增至 `1.7–2.8 GB`）+ 6 JVM + PG + Redis + Kafka，宿主机可用内存跌至 `1.39 GB` 引发整机抖动，Broker ACK 回调排队冲高导致 `postoffice` `send-completion` 有界线程池抛出 `RejectedExecutionException`（`440,346` 条 `1005`）。因 Kafka 写入已完成，消息仍由 `postmaster` 落盘并投递（`3,334,770` 落盘 / `3,312,800` 实收），但发件端收到 `1005`。后续多机隔离压测（压测器独立部署、避免全量内存对账）并评估将 `send-completion` 回调改为非阻塞或 `CallerRuns`/背压准入控制。
- **次要并发观测**：`postman` 定时补偿任务在高并发送达回执期间于 `im_control_event` 批更新记录了 80 次 PostgreSQL `DeadlockLoserDataAccessException`（自动重试恢复），后续可按 `(id)` 排序批更新消除锁序死锁。

---

<a id="tcp-5w-20261228"></a>

## 十五、全本地 5 万 TCP 长连接压测（6 微服务 + PostgreSQL + Redis + Kafka，2026-12-28）

- **测试环境**：单机 Linux x86_64（Intel Core i5-14600KF 10C/20T，21 GiB RAM，JDK 25，Linux Epoll，`ulimit -n 1048576`）；6 独立微服务（`postoffice` `-Xms1536m -Xmx2560m -XX:MaxDirectMemorySize=1g`，`postbook`/`postmaster` `-Xmx768m`，`postman` `-Xmx640m`，`postbox`/`postdesk` `-Xmx384m`）与全部本地中间件（PostgreSQL 17.4 `max_connections=200` / `shared_buffers=512MB`，每服务 Hikari `16`；Redis 7.4.2 `maxmemory=2gb`；Kafka 4.2.2 KRaft `-Xmx512m` 12 分区 RF=1；Consul 1.20.2）及 `tcp-loadgen`（`--local-ips 127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4`）同机运行。
- **压测参数**：`max-connections=60000`，`--ramp 35s`，`--heartbeat 30s`，开启 `CHAT_DELIVERY` 回执，关闭 `CHAT_READ`，测试基线提交 `761b8cd7`。

### 15.1 三阶段核心结果（5w-T1 / 5w-T2 / 5w-T3）

| 用例 | 连接与认证 | 负载与心跳 | 受理 / 唯一送达 / 自同步 / 送达回执 | AUTH P50 / P99 | Broker ACK P50 / P99 | 真实 E2E P50 / P99 | 异常与断连 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **5w-T1（纯连接 + 心跳）** | **50,000 / 50,000**（100%） | 0 msg/s × 60s（心跳 `99,997 / 99,997`） | — | **`0.8 / 17.0 ms`** | — | — | `0` 断连 `0` 错 |
| **5w-T2（5w 稳态收发）** | **50,000 / 50,000**（100%） | 500/s × 60s（心跳 `147,543 / 147,543`） | **29,950 / 29,950**（100%） | **`0.7 / 9.1 ms`** | 稳态 **`9.5–11 / 23–56 ms`**<br>（含首 15s 冷预热 `11 / 345 ms`） | 稳态 **`39–48 / 86–102 ms`**<br>（含首 15s 冷预热 `47 / 1,305 ms`） | `0` 错 `0` 重 `0` 乱序 |
| **5w-T3（5w 阶梯冲击）** | **50,000 / 50,000**（100%） | 500→2,000/s × 45s/档（心跳 `349,221 / 349,221`） | **224,925 / 224,925**（100%） | **`0.7 / 6.8 ms`** | **`11 / 98 ms`**（Max `247 ms`） | **`38 / 187 ms`**（Max `314 ms`） | `0` 错 `0` 重 `0` 乱序 `0` 断连 |

### 15.2 5w-T3 分档延迟曲线（50,000 活跃连接同时在线）

| 阶梯档位 | 目标速率 × 时长 | 阶段发送 / 受理 / 实收 | 累计 ACK P99 | 累计 E2E P99 | 15s 窗口 E2E P99 区间 | 错误 / 断连 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| Stage 1 | 500 msg/s × 45s | 22,475 / 22,470 / 22,460 | **`25 ms`** | **`55 ms`** | `46–68 ms` | `0 / 0` |
| Stage 2 | 1,000 msg/s × 45s | 45,000 / 44,985 / 44,917 | **`34 ms`** | **`92 ms`** | `60–111 ms` | `0 / 0` |
| Stage 3 | 1,500 msg/s × 45s | 67,470 / 67,475 / 67,536 | **`49 ms`** | **`150 ms`** | `72–210 ms` | `0 / 0` |
| Stage 4 | 2,000 msg/s × 45s | 89,980 / 89,975 / 89,946 | **`98 ms`** | **`187 ms`** | `116–235 ms` | `0 / 0` |

### 15.3 全表守恒、连接内存成本与系统资源观测

- **PostgreSQL 精确守恒**（`smoke-5w` 249 + `t2-5w` 29,950 + `t3-5w` 224,925 = **`255,124`** 条）：
  - `im_message_history = 255,124`、`im_message_id_mapping = 255,124`、`im_conversation_sequence = 25,025`、`im_user_conversation = 50,050`、`im_device_conversation_delivery = 50,050`；
  - `dup_seq = 0`、`dup_server_msg_id = 0`、`unmatched_history_mapping = 0`；PG 活跃连接数峰值 **`49 / 200`**；
  - 热点表 HOT 更新率：`im_conversation_sequence` **`99.99%`**、`im_user_conversation_sync_point` **`99.81%`**、`im_conversation_version_cursor` **`99.85%`**、`im_device_conversation_delivery` **`98.80%`**、`im_control_event_cursor` **`100.00%`**。
- **单连接内存模型与 GC**：
  - 5w 空载连接态：`postoffice` RSS **`1,875 MB`**（相对空载 `798 MB` 净增 `1,077 MB`，合 **`~22 KB / TCP 连接`**）；Redis 5w 在线路由与登录租约（`201,476` Keys）仅占 **`119.9 MB`**（约 **`2.4 KB / 在线用户`**）；
  - 5w + 2,000 msg/s 峰值态：6 微服务合计 RSS **`6.97 GB`**（`postoffice 2,447 MB`、`postmaster 1,042 MB`、`postbook 1,145 MB`、`postman 1,145 MB`、`postbox 650 MB`、`postdesk 543 MB`），`tcp-loadgen` **`849 MB`**（50,036 goroutines），宿主机剩余 `MemAvailable = 2.72 GiB`；
  - **6 个 JVM 全程 0 Full GC**（T3 期间 `postoffice` 64 次 Young GC 累计 `1.43s`，`postmaster` 143 次累计 `0.47s`，`postbook` 120 次累计 `0.59s`，`postman` 53 次累计 `0.21s`）；
  - **Redis 7.4.2**：峰值 **`747.83 MB`**（`180s/300s/120s` 集群 TTL 收敛），累计处理 `26,014,653` 次命令，**`evicted_keys = 0`**。

---

<a id="tcp-10w-and-debloat-20261229"></a>

## 十六、10 万 TCP `bootstrap-all` 摸底与架构减负前后对比（2026-12-29）

- **测试环境**：单机 20 核 / 32 GB 内存，JDK 25 + 本地 PostgreSQL 17.4 + 本地 Redis 7.4.2 + Chronicle Queue 8p（Netty 4 Heap / 4 Direct Arena + `maxOrder=9` + 8 KiB Socket 缓冲调优）。

### 16.1 100,000 TCP（10w）`bootstrap-all` 摸底压测

| 用例 | 连接与认证 | 负载与心跳 | AUTH P50 / P99 | ACK P99 / E2E P99（稳态 15s 窗口） | 资源与守恒 |
| --- | --- | --- | --- | --- | --- |
| **10w-T1（纯连接 + 心跳）** | **100,000 / 100,000**（100%） | `200,000 / 200,000` 心跳 | **`0.6 / 19.0 ms`** | — | `bootstrap-all` RSS **`2,842 MB`**（约 `19 KB / 连接`），Redis **`154.3 MB`**，0 Swap 增长 |
| **10w-T2（稳态收发）** | **100,000 / 100,000**（100%） | 1,000/s × 60s（**59,780 / 59,780**，100%） | — | ACK P99 **`19–76 ms`**；E2E P99 **`79–172 ms`** | `bootstrap-all` RSS **`3,248 MB`**，**0 Full GC**，PG 严格守恒 **`60,079 / 60,079`**（`dup_seq=0`，HOT 更新 `99.90%–100%`） |

### 16.2 架构减负前后 Redis 开销对比（1,000/s × 20s 稳态审计）

| 场景 | 总命令（`cmds/msg`） | `EVALSHA`（`/msg`） | Redis CPU（`µs/msg`） | 20s 临时 `idem:*` Key | ACK P99 | E2E P99 |
| --- | --- | --- | --- | --- | --- | --- |
| **含 `CHAT_DELIVERY`** | `59.04 →` **`17.92`**（**-69.6%**） | `12.96 →` **`2.94`**（**-77.3%**） | `227.7 →` **`59.6`**（**-73.8%**） | `~220,000 →` **`0`**（**-100%**） | `4.6 →` **`2.0 ms`** | `29 →` **`19 ms`** |
| **纯收发（无 `CHAT_DELIVERY`）** | `47.39 →` **`12.34`**（**-74.0%**） | `10.07 →` **`2.06`**（**-79.5%**） | `137.5 →` **`30.6`**（**-77.7%**） | `~150,000 →` **`0`**（**-100%**） | — | — |

### 16.3 2,000 → 3,000 → 4,000 → 5,000 msg/s 阶梯压测前后对比（2,000 连接，含完整 `CHAT_DELIVERY`）

| 指标 | 减负前 | 减负后 |
| --- | --- | --- |
| 吞吐与守恒 | 投递在 `~2,950/s` 封顶（单线程 Redis 达 `233,369 ops/s` 饱和） | **全阶梯 100% 通过**：`419,980 / 419,980` 受理/送达/自同步/回执全守恒（`missing=0`、`dup=0`、`ooo=0`、`err=0`） |
| 全量 ACK / E2E | 5,000/s 持续积压 | 全量 ACK **P50 `0.7 ms` / P99 `6.9 ms`**；全量 E2E **P50 `18 ms` / P99 `48 ms` / Max `125 ms`** |
| 5,000/s 稳态窗口 E2E P99 | `23,300 ms` | **`50–62 ms`**（较减负前下降 **380×**） |
| 资源与数据库 | Redis CPU 饱和 | Redis 峰值 **`75,676 ops/s`**（CPU 26%，RSS 恒定 **`13 MB`**）；JVM 约 `5/20` 核；PG `<1/20` 核（`429,980 / 429,980` 守恒，`dup_seq=0`，HOT 更新 `99.81%–99.86%`） |

### 16.4 热路径资源预算基线

| 预算项 | 上限 | 减负后实测 |
| --- | ---: | ---: |
| 单消息新增临时 Redis Key | **`0` 个**（禁止按消息线性写入 `idem:*` 临时键） | **`0` 个** |
| 单聊纯收发 Redis 命令 | **`≤ 14 cmds/msg`** | **`12.34 cmds/msg`** |
| 含 `CHAT_DELIVERY` Redis 命令 | **`≤ 20 cmds/msg`** | **`17.92 cmds/msg`** |
| `CHAT_DELIVERY` 写入 `im_control_event` 行数 | **`0` 行** | **`0` 行** |

---

<a id="route1-fault-and-t5-retest-20261229"></a>

## 十七、真机 3 项故障注入与减负后 T5 500 人普通群复测（2026-12-29）

- **测试环境**：单机 `bootstrap-all` JVM（HEAD `6b98d05a`，JDK 25）+ 本地 PostgreSQL 17.4 + 本地 Redis 7.4.2；全程仅使用本机 `127.0.0.1`。

### 17.1 真机 3 项故障注入验收（`ALL_PASSED=true`）

| 场景 | 操作与故障注入 | 核验结果 |
| --- | --- | --- |
| **离线发件人 `peerDeliveredSeq` 无 Outbox 闭环** | 发送 5 条单聊（`seq 1..5`）获 `CHAT_SEND_ACK` 后断开 TCP；收件端收齐后发送 `CHAT_DELIVERY(maxDeliveredSeq=5)` | PG `im_control_event(type=5)=0`、`im_device_conversation_delivery.delivered_seq=5`；离线调用 `/read-snapshots` 与 `/read-snapshots/page` 均精确返回 `peerDeliveredSeq=5` |
| **Redis `FLUSHALL` 后冷未读精确恢复** | 写入 10 条未读单聊后执行 `redis-cli FLUSHALL`（`DBSIZE=0`），补发第 11 条消息 | 同步前 Redis `uc:s:...` 仅写 `m=11`（无 `u` 字段）；调用 `/read-snapshots` 冷回源精确返回 `maxSeq=11`、`readSeq=0`、`unreadCount=11`（`unreadPendingCalibration=false`），并回暖为 `m=11, u=11` |
| **同 `clientMsgId` 连续重发 100 次幂等收敛** | 连续发送 100 次相同 `(clientMsgId="fault-retry-100", content="hello-100")` | 网关返回 `100/100` `CHAT_SEND_ACK`（收敛为 1 个 `serverMsgId`），收件端仅收 `1` 帧（`seq=1`）；PG `im_message_history=1`、`im_message_id_mapping=1`、`max_seq=1`、`dup_seq=0` |

### 17.2 减负后 T5 500 人普通群复测（含 250ms 批量 `CHAT_DELIVERY`）

| 指标 | T5-20（20 msg/s × 30s） | T5-40（40 msg/s × 30s） |
| --- | ---: | ---: |
| **综合判定** | **`passed=true`**（0 错 0 断连 0 重复 0 乱序） | **`passed=true`**（0 错 0 断连 0 重复 0 乱序） |
| **上行受理 / 自同步** | `599 / 599`（100%），自同步 `599` | `1,199 / 1,199`（100%），自同步 `1,199` |
| **写扩散应收 / 唯一实收** | **`298,901 / 298,901`（100%）** | **`598,301 / 598,301`（100%）** |
| **有效投递吞吐** | **`9,963.10 delivery/s`** | **`19,940.42 delivery/s`**（单 JVM 较减负前 6 微服务基线翻倍） |
| **批量送达水位 ACK** | `52,957 / 52,957`（100%） | `56,125 / 56,125`（100%） |
| **稳态窗 ACK P99** | **`7.5–14 ms`** | **`11–13 ms`** |
| **稳态窗 E2E P50 / P99** | **`36–39 ms` / `63–79 ms`** | **`44 ms` / `72–82 ms`** |
| **Redis 开销** | 稳态 `~69,300 ops/s`，`6.74 cmds/delivery`（`EVALSHA 1.16/delivery`），RSS **`8 MB`** | 峰值 **`130,990 ops/s`**，**`5.86 cmds/delivery`**（`EVALSHA 1.01/delivery`），CPU `8.9%–13.1%`，RSS **`8 MB`** |
| **JVM / PG 资源** | 单 JVM `497%–645%` CPU / RSS `2,376 MB`；PG CPU `~95%` | 单 JVM **`6.9/20` 核** / RSS **`2,453 MB`**；PG CPU `~114%` |
| **PG 守恒与 Outbox** | `599/599` 守恒，`dup_seq=0`，HOT `99.87%–100%`，`im_control_event(type=5)=0` | **`1,199/1,199`** 守恒，`dup_seq=0`，HOT **`99.94%–100%`**，**`im_control_event(type=5)=0`** |

<a id="local-52032257"></a>

## 十八、单机末条恢复与短时过载摸底（2026-12-29）

基线 `52032257`，工作区压测器含[分片对账与逐档门禁](../../perf/CAPACITY_PLAN.md)。WSL2，20 逻辑 CPU、21.5 GiB 可见内存；同机 JDK 25.0.5.1、单 JVM `bootstrap-all`、Chronicle 8 分片、PostgreSQL 16.16（业务和历史同库，池上限 32）、Redis 8.12.1 独立无持久化实例、Go 1.24.13。JVM 堆 2～3 GiB、Direct 上限 1 GiB，Netty Heap/Direct Arena 各 4、maxOrder 9，TCP 收发缓冲配置各 8 KiB。与第十六、十七节中间件版本不同。每组一次，无跨机、TLS、Kafka 或长稳结论。

### 18.1 离线末条恢复

在 PG 阻止指定用户回写，确认历史、映射和授权视图存在后强制中断测试 JVM，Redis 冷启动为空，撤销注入，保留 PG 与原队列重新启动。收件人全程离线至重连，无后续补发。首次同步前再次检查个人持久水位。

| 会话 | 个人 max_seq | 会话上界 | 原游标同步 | 无过滤 max-seqs 与补拉 |
| --- | --- | ---: | --- | --- |
| 新建 A / B | 0 / 整行缺失 | 1 | 两次 full=true，均从 insert 发现 | 均返回 1，补拉 seq=1 各 1 条 |
| 已有 A / B | 1 / 整行缺失 | 2 | 两次 full=false，版本保持，变更集为空 | 均返回 2，补拉 seq=2 各 1 条 |

四次补拉 completed 均为 true，双方身份、clientMsgId、serverMsgId 与原发送记录一致。B 组缺行由人工注入。仅验收 TCP 鉴权和 HTTP 同步接口组合，不覆盖 SDK 本地缓存、翻页和授权视图缺失。

### 18.2 T11 + T20 单聊

2,000 TCP 连接，64 B，逐条 CHAT_DELIVERY、关闭已读。建连 4s，排空 15s。按发送时刻归档 P99，包含排空期慢样本。T0 先于第二次 JVM 重启，199 条均通过。d520 在新 JVM 上直接起压，首档保留冷启动影响。

| 批次 | 目标 msg/s（每档时长） | 实际发出 | ACK P99 ms | E2E P99 ms |
| --- | --- | ---: | ---: | ---: |
| d520 | 3,000 / 5,000（15s） | 44,970 / 74,950 | 1,225 / 11 | 2,400 / 46 |
| d520 | 7,500 / 10,000（15s） | 112,500 / 149,900 | 36 / 44 | 570 / 4,850 |
| d520 | 15,000（15s）→ 2,000（20s） | 225,000 / 39,980 | 52 / 27 | 15,100 / 14,450 |
| fine520 | 5,000 / 6,000（20s） | 99,950 / 120,000 | 149 / 15 | 320 / 85 |
| fine520 | 7,000（20s）→ 2,000（25s） | 139,930 / 50,000 | 18 / 2.8 | 118 / 31 |

- **d520 失败**。647,300 条发送、受理、历史、映射及对端唯一实收一致。10k 档首次出现 1902，整轮 127,510 次，等于网关 `business_queue_full command=CHAT_DELIVERY` 日志数和送达回执差额（647,300 发出，519,790 处理）。这是可定位的拒绝点；7.5k 档在首次拒绝前已超延迟门限。峰值末尾第 75s 累计发送减实收 131,034，第 95s 降至 40；回落档仍超时。
- **fine520 通过**。409,880 条受理、历史、映射、设备实收和回执处理一致。两轮均无非预期断线、重复或乱序。7k 仅为已通过的 20s 档，7k～7.5k 需独立复测。d520 每 2 秒采样的压测器 RSS 峰值约 125 MiB，服务 RSS 峰值约 3.21 GiB。

### 18.3 T13 普通群

g520 采用 500 人全在线、250ms 送达水位批量确认，40 → 60 → 100/s 各 20s，降至 20/s 运行 25s，再排空 15s。4,498 条上行，2,244,502 次对端投递全部收齐，161,071 次回执全部处理。四档 ACK P99 为 19 / 13 / 14 / 4.4 ms，设备 E2E P99 为 210 / 161 / 8,000 / 7,150 ms，**整轮失败**。100/s 档实际到达 758,799 帧，约 37,940/s，低于该档理论 49,900/s。回落后最后三个 5s 到达窗口 P99 为 54 / 63 / 52 ms。

十群对照使用 10 个独立进程、10 个互不重叠的 500 人群，每群 10/s × 25s，建连 6s、排空 25s。每轮各 2,490 条发送、受理、历史与映射。两轮均失败。

| 回执间隔 | 应收 / 唯一实收 | 排空后缺口 | 回执发出 / 处理 | 1902 | 各进程 E2E P99 范围 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 250ms | 1,242,510 / 1,042,377 | 200,133 | 567,145 / 235,572 | 311,443 | 25.90～30.95s |
| 1s | 1,242,510 / 1,242,510 | 0 | 170,797 / 141,243 | 29,554 | 12.05～29.50s |

网关 `CHAT_DELIVERY` 队列满日志的新增量分别为 311,443 和 29,554。250ms 组另有 20,130 个未处理回执未由错误计数解释，未验证缺收设备的后续补拉。单群和十群的活跃设备数、回执量、压测进程数及预热状态不同，无法仅凭该对照归因于群锁或单个组件。下一轮固定设备数与总负载，分别测回执关闭、250ms 与 1s，采集业务队列等待、PG 回执写入、分区投递和 Redis CPU。

### 18.4 恢复与核账

- 原 JVM 未重启，另开 back520 单聊 2,000 连接 × 2,000/s × 30s。60,000 条受理、实收、回执及历史均一致，零错误，ACK / E2E P99 为 7.7 / 37 ms。仅验证后续新流量。
- PG 全库 1,126,863 条历史、同量唯一 serverMsgId 和映射，五字段双向未匹配 0、会话上界不一致 0。Redis 冷启动后淘汰 0。fine520 与 g520 首次审计因本机缺少 libLLVM-17 失败，限核账连接设置 `PGOPTIONS='-c jit=off'` 后复查原批次通过。虚增一条 ACK、缺失 psql、错误数据库均返回非零。
- 本机原始证据保存在 `server/perf/artifacts/52032257/`（Git 忽略），含 `recovery/`、`d520/`、`fine520/`、`g520/`、`mg5200..9/`、`slow5200..9/`、`back520/`、`queue-full.log.gz`、`final-audit.txt` 与 `pg-negative.log`。T0 位于 `server/perf/artifacts/tcp-1w/all-in-one-T0-20261229-143136/`。

<a id="ack-diagnosis-52032257"></a>

## 十九、回执拒绝与群投递延迟定位（2026-12-29）

沿用[第十八节](#local-52032257)单机配置，另开隔离 PG、Redis、Chronicle，测试 PG 启用 `pg_stat_statements`。用例与检查项见[定位执行单](../../perf/CAPACITY_PLAN.md#ack-plan)。同一 JVM 内交替改变回执，网关配置、业务语义和持久化均不变。停发期间到达的消息归入原发送档，预热与正式批次分开。

### 19.1 单聊受控复现

2,000 TCP，4s 爬坡，10,000/s × 22s，10s 排空，64B。预热 4,000/s × 15s，发出 59,680，冷启动 E2E P99 3,600ms 未通过。下列四轮按表序执行，每轮发压达成率 ≥99.8%，发送、受理、PG 历史、映射与设备唯一实收相等。

| 批次 | 送达回执 | 消息数 | 回执处理 | 1902 / 状态池拒绝 | ACK P99 | E2E P99 | 判定 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| yes1 | 逐条 | 219,900 | 164,932 | 54,968 | 225ms | 4,150ms | 失败 |
| off1 | 关闭 | 220,000 | — | 0 | 86ms | 320ms | 对照通过 |
| yes2 | 逐条 | 219,600 | 168,123 | 51,477 | 250ms | 6,500ms | 失败 |
| off2 | 关闭 | 220,000 | — | 0 | 130ms | 465ms | 对照通过 |

**拒绝点**　[网关命令分流](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/AbstractGatewayChannelHandler.java#L125)对各池拒绝统一记录 `business_queue_full`。送达回执实际由 [submitAuxiliary](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/BusinessMessageExecutor.java#L129) 提交到独立状态池。两轮错误数分别等于 `status_queue_full` 计数增量和日志中 `command=CHAT_DELIVERY` 拒绝次数。普通有序消息分片的 `business_queue_full` 计数未增加。现场 `gateway_business_executor_queue` 返回 NaN，且该指标不覆盖状态池。

**等待位置**　每轮采集 5 次线程快照，每次 80 个状态线程。yes1 有 394/400、yes2 有 389/400 命中 Lettuce `AsyncCommand.await`。两轮合计 783/800（97.9%），其中 259 次读取会话授权视图，243 次读取可见上界，281 次执行送达水位 Lua。两轮关闭回执时，800/800 均空闲。三个位置对应 [DeliveryStateServiceImpl.acknowledge](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/DeliveryStateServiceImpl.java#L77) 的前置授权、可见范围与单调推进。样本数描述线程状态，不代表命令调用次数或时间分摊。

**交叉核对**　两轮逐条回执中，未采到状态线程等待 PG 或借用 Hikari 连接，`delivery_seq` 异步写入队列采样峰值分别为 20、49。以第 1～4 次线程快照间 CPU 时间差除以经过时间，最忙的 Lettuce 事件循环分别使用约 0.78、0.77 核，关闭回执时为 0.43、0.40 核；对应 Redis 进程约 0.39、0.39 核与 0.30、0.27 核。证据支持同步 Redis 往返占住状态线程，尚未分离客户端排队、同机调度和 Redis 命令执行成本。

**延迟传播**　按 Prometheus 计数差分，逐条回执时进入投递消费的平均消息年龄为 941 / 2,663ms，关闭时为 36 / 39ms。对应入站消费平均年龄为 36 / 49ms 与 13 / 12ms。[delivery_queue_wait](../../services/postman/src/main/java/com/cheeseocean/im/postman/listener/DeliveryEventListener.java#L193) 优先从消息 createTime 起算，包含消费前的上游时间，无法直接当作队列驻留时长。关闭回执只用于归因，不满足正式送达语义。

### 19.2 十群固定负载对照

10 个独立压测进程各建一个 500 人普通群，均为每群 10/s × 25s，爬坡 6s、排空 60s。每组 2,490 条上行全部受理，设备应收与唯一实收均为 1,242,510。压测器按连接和请求 ID 关联错误响应，拒绝仍计入服务错误。每组单跑一次，报告十个进程各自 P99 的范围。

| 批次 | 回执间隔 | 发出 / 成功 / 明确拒绝 / 未决 | E2E P99 | 状态池等待 Redis 样本 | 判定 |
| --- | --- | --- | --- | ---: | --- |
| goff | 关闭 | 0 / 0 / 0 / 0 | 13.25～19.35s | 0/400 | 延迟失败 |
| g250 | 250ms | 748,488 / 359,006 / 389,482 / 0 | 30.55～42.55s | 375/400 | 延迟及回执失败 |
| g1s | 1s | 210,622 / 151,257 / 59,365 / 0 | 24.90～47.55s | 397/400 | 延迟及回执失败 |

每组只统计发压中的前 5 份线程快照，排空期另存 2 份。两轮开启回执时匹配到的拒绝数与各自 `status_queue_full` 增量一致。将回执间隔延长到 1s 后拒绝次数减少，最慢进程延迟仍超线。第十八节的 20,130 个未解释回执没有逐请求证据，本次排空后无未决不能追溯其原因。

**投递积压**　每条群消息含本人同步，产生 500 条内部目标记录。按各时点累计计数减去该组基线，比较 [扇出发布](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/sender/MessageProducer.java#L151) 与 PostMan 开始消费的差额。采样峰值分别为 460,400 / 544,719 / 481,942 条。goff 开始后约 32.1s，2,490 条上行全部进入入站处理，已发布 1,163,000 条目标记录，进入投递消费 702,600 条，直推成功 701,200 条。此时另有约 82,000 条目标记录尚未计入扇出完成量。约 47.1s 三项均达到 1,245,000。计数有批次与抓取时差，差额用于定位积压区间。

**单体本地直推**　goff 发压期 40 个 `cq-delivery-*` 线程样本中有 28 个位于 [dispatchLocalAsync 的同步分支](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/push/PostOfficeGatewayPushConfiguration.java#L61)。现场调用栈经过 `OnlineDispatcherDubboProxy20.dispatchMessage`，其中可见 injvm Hessian 编解码和 [ChannelFuture 写完成等待](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/delivery/OnlineDispatcherImpl.java#L279)。另有 11 个样本命中 Redis 批量调用等待。关闭回执时状态池空闲，群投递仍积压。同步本地投递与 Redis 批量调用均占用消费者；各自贡献需固定并发分别对照，不能外推到微服务跨节点 DirectPush。

**群权限查询**　g250、g1s 的 `pg_stat_statements` 分别记录 718,012、302,514 次群成员版本查询，均为成功回执数的两倍。调用点分别在[会话访问校验](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/permission/ConversationPermissionServiceImpl.java#L158)与[水位可见范围解析](../../services/postbook/src/main/java/com/cheeseocean/im/postbook/service/conversation/ConversationVisibilityResolver.java#L399)。每次查询执行均值分别为 0.0236ms 和 0.0293ms，不含网络或借用连接。可复核同一次请求内复用已授权范围的可行性，保留成员退出、重新入群和水位推进边界。

### 19.3 核账与复验入口

35 份报告含一次预热、四次单聊和三组各十个群进程。全库 946,650 条历史、唯一 serverMsgId 与映射等量，双向差异、会话上界异常、Redis 淘汰均为 0。关闭回执仅是定位对照，不能代表完整业务容量。定位结果与后续验收分开记录。

本机证据在 `server/perf/artifacts/52032257/diag1/`（Git 忽略）。各批次保留原始 `summary.json`、`audit`、`*.prom`、`stack-*`、`host`、`pg`、`sql`、Redis 命令差分源和拒绝日志计数。汇总见 `direct-stacks.txt`、`group-stacks.txt`、`group-lag.txt`、`results.txt` 和 `final-audit.txt`。单聊批次早于请求关联仪表，拒绝由计数差分交叉核实。下一轮按[第 8.3 节](../../perf/CAPACITY_PLAN.md#83-后续决策与停止条件)独立验证瓶颈贡献。

<a id="group-delivery-52032257"></a>

## 二十、单聊送达收敛与群投递容量基线（2026-12-29）

在基线 `52032257` 基础上完成单聊专属设备送达（网关拦截非规范单聊返回 `1001 INVALID_PARAM`、Go/TS SDK 与压测器停发群设备送达）、单聊 `uc:s` 字段 `d:<deviceId>` 单 RTT 合并、以及 `bootstrap-all` 本地 `AsyncOnlineDispatcher` 直注修复后，按[执行单第 9 节](../../perf/CAPACITY_PLAN.md#group-delivery-plan)执行全仓离线门禁、6 项隔离真机功能回归及单机单体压力矩阵。

- **测试环境**：20 逻辑核 / 21 GiB 内存，Temurin OpenJDK `25.0.5.1+2`，`-Xms2g -Xmx4g -XX:MaxDirectMemorySize=1g -XX:+UseG1GC -XX:MaxGCPauseMillis=50`，PostgreSQL `17.4`（隔离库 `max_connections=200`、Hikari `max=32`），Redis `7.4.2`（`--save "" --appendonly no`），Chronicle Queue 8 分区，64B 载荷。
- **正确性前提**：全部 17 个压测档位 `groupDeliveryAckAttempted = 0`、`1902 = 0`、异常断连 `= 0`、Redis 淘汰 `= 0`、`verify-postgres.sh` 历史与映射双向守恒 `100%`、`pg_group_delivery_rows = 0`、`pg_group_read_unauthorized = 0`、`pg_group_read_overflow = 0`。

### 20.1 单体压力矩阵汇总（60s 初筛，单机服务+依赖+压测同机）

| 档位 | 模型与参数 | 目标 → 实测上行 | 停发待收 / 排空后实收 | ACK P99 | E2E P99（或十进程范围） | 最慢 5s 窗（ACK / E2E） | Redis cmds/msg（cmds/deliv） | 判定与首个超线项 |
| --- | --- | --- | --- | ---: | --- | --- | ---: | --- |
| **T0** | 100 单聊，10s，逐条送达（冷 JVM） | `100` → `100.00/s` | `1` / `1,000` (100%) | `205ms` | `525ms` | `260` / `600ms` | `24.36` (`24.36`) | 冷启动未过（JIT） |
| **Warmup** | 2,000 单聊，15s，逐条送达（独立预热） | `4,000` → `3,992.00/s` | `40` / `59,880` (100%) | `420ms` | `700ms` | `485` / `795ms` | `14.94` (`14.94`) | 预热档（单列） |
| **S0** | 2,000 单聊，22s，逐条送达 | `10,000` → `10,000.00/s` | `253` / `220,000` (100%) | **`113ms`** | **`265ms`** | `215` / `360ms` | **`14.24`** (`14.24`) | **PASS**（对比 §19.1 `1902`: `54,968 → 0`，E2E P99 `-93.6%`） |
| **G0** | 10×500 普通群，10/s×25s，关闭已读（首组群冷 JIT） | `100` → `99.60/s` (`49.9k d/s`) | `4,196` / `1,242,510` (100%) | `27–41ms` | `149–700ms` | `51.1` / `735ms` | `3,059.5` (`6.13`) | FAIL（4/10 进程 `625–700ms`；对比 §19.2 `13.25–19.35s` 降 20×） |
| **G1** | 1×500 普通群，40/s×60s，关闭已读 | `40` → `40.00/s` (`19.96k d/s`) | `499` / `1,197,600` (100%) | **`6.7ms`** | **`54ms`** | `22` / `59ms` | `3,010.8` (`6.03`) | **PASS** |
| **G2_60** | 1×500 普通群，60/s×60s，关闭已读 | `60` → `59.98/s` (`29.94k d/s`) | `958` / `1,795,901` (100%) | `15ms` | **`515ms`** | `22` / `590ms` | `2,883.7` (`5.78`) | **FAIL**（单群首个超线档，停止升档） |
| **G1_idle4500** | 1×500 @ 40/s + 4,500 空闲连接，60s | `40` → `40.00/s` | `499` / `1,197,600` (100%) | **`13ms`** | **`146ms`** | `63` / `186ms` | `2,556.7` (`5.12`) | **PASS**（排除连接数主因） |
| **G3_4** | 10×500 普通群，4/s×60s，关闭已读 | `40` → `39.92/s` (`19.96k d/s`) | `499` / `1,195,105` (100%) | `3.2–25ms` | `50–127ms` | `28.1` / `141ms` | `3,071.8` (`6.16`) | **PASS** |
| **G3_6** | 10×500 普通群，6/s×60s，关闭已读 | `60` → `59.93/s` (`29.94k d/s`) | `0` / `1,794,404` (100%) | `1.4–38ms` | `57–128ms` | `44.7` / `215ms` | `3,061.5` (`6.14`) | **PASS** |
| **G3_8** | 10×500 普通群，8/s×60s，关闭已读 | `80` → `79.83/s` (`39.92k d/s`) | `0` / `2,390,210` (100%) | `22–34ms` | `118–168ms` | `44.8` / `290ms` | `3,050.5` (`6.11`) | **PASS** |
| **G3_10** | 10×500 普通群，10/s×60s，关闭已读 | `100` → `99.83/s` (`49.90k d/s`) | `4,024` / `2,989,010` (100%) | **`35–45ms`** | **`133–300ms`** | `51.3` / `365ms` | `3,042.6` (`6.10`) | **PASS**（多群初筛最高通过档） |
| **G5_12** | 10×500 普通群，12/s×60s，关闭已读 | `120` → `119.93/s` (`59.88k d/s`) | `442,500` / `3,590,804` (100%) | `36–43ms` | **`189–12,200ms`** | `54.6` / `12,229ms` | `3,030.6` (`6.07`) | **FAIL**（多群首个超线档，停止升档） |
| **G5_rampdown** | 10×500，12/s×30s → 4/s×120s，关闭已读 | 降压档 `39.97/s` | `0` / `4,187,109` (100%) | `32–36ms` | 峰值 `11,359ms` → 稳态 `110–176ms` | `+20s` 首窗达标 | `3,041.5` (`6.10`) | **回落恢复 `+30.0s`**（连续 3 个 5s 窗达标） |
| **G4_r10** | 10×500 @ 10/s×60s，前台已读 `10%`（`250ms`） | `100` → `99.83/s` | `402,280` / `2,989,010`；已读 `87,681/87,681` | `51–60ms` | **`360–19,650ms`** | `104.9` / `19,697ms` | `3,074.4` (`6.16`) | **FAIL**（停止升至 30%/100%） |
| **G6** | 5,000 人超级群，50/s×20s，已读开，100 人补拉 | `50` → `50.00/s` | 写扩散 `0`；nudge `5,000/5,000`；补拉 `100/100`（P99 `20ms`） | **`5ms`** | `n/a` | `6.3ms` / `n/a` | `168.6` | **PASS**（已读 `100/100`，PG `100` 行） |
| **G7_2k** | 2,000 连混合，500/s×30s，单聊送达+已读开 | `500` → `499.73/s` | `9` / `84,961` (100%)；超群补拉 `20/20` | **`15ms`** | **`129ms`** | `23` / `295ms` | `69.84` (`12.32`) | **PASS** |
| **G7_10k** | 10,000 连混合，1,000/s×30s，单聊送达+已读开 | `1,000` → `999.57/s` | `12` / `99,116` (100%)；超群补拉 `20/20` | **`18ms`** | **`55ms`** | `24` / `66ms` | `56.72` (`17.16`) | **PASS** |

### 20.2 线程快照与瓶颈归因

1. **单群串行瓶颈（`G1` 40/s `54ms` vs `G2_60` 60/s `515ms` vs `G3_6` 10 群等量 `29.94k d/s` `57–128ms`）**：`G1_idle4500`（5,000 连接 @ 40/s）以 `146ms` 通过，排除了连接数影响；同一总投递量下 10 群显著快于单群，`G2_60` 的 `delivery_queue_wait` 均耗由 `28.2ms` 升至 `69.6ms`，归因为单个 `conversationId` 在 Chronicle 分区内的顺序序列化边界。
2. **多群投递吞吐拐点（`G3_10` `49.9k d/s` PASS vs `G5_12` `59.9k d/s` FAIL）**：`G5_12` 入站与 PG 历史提交未饱和（ACK P99 `36–43ms`、`history_persist` 均耗 `3.70ms`、`postoffice-status-*` 400/400 空闲），瓶颈集中在投递消费端（`delivery_queue_wait` 均耗由 `92.8ms` 跃升 43 倍至 `4,012.3ms`，停发待收 `442,500` 条）；5 份线程快照中 `cq-delivery-*` 热点位于 `RedisOnlineRouteService.findByUsers`（21 命中，Redis 总速率约 `320k–365k cmds/s`）、`DeliveryEventListener.collectReceiverOutcomes`（7 命中）与 `LocalAwareGatewayPushTransport.pushDeliveryBatchAsync`（5 命中）。
3. **群前台已读竞争放大（`G3_10` vs `G4_r10` @ 10/s + 10% 活跃读者）**：在 `G3_10` 接近投递上限时叠加 500 名活跃读者（`250ms` 合并，共 `87,681` 次 `CHAT_READ`），5 份线程快照中 **400/400**（`80/80` 全满）`postoffice-status-*` 线程全部阻塞在 `ReadStateServiceImpl.acknowledge`（第 74 行 `resolveAuthorizedConversation` 占 78/400、第 82 行 `resolveAckWatermark` 占 210/400、第 97 行 `advanceReadState` 占 112/400；`countUnreadMessages` 为 0 命中，群免扫历史生效）。每次群 `CHAT_READ` 仍重复查询群成员权限/区间并经单连接 Lettuce 串行往返 Redis，与 `RedisOnlineRouteService.findByUsers`（32 命中）及 PG 连接池争抢，导致投递消费排队恶化至 `4,899.6ms`。

> 本节结果为同机单 JVM 60s 初筛实测，不含 5min × 3 复验、30min 长稳与独立多机隔离拓扑，不直接外推为生产集群容量。

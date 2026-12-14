# CheeseIM 服务端压测基线与验证账本

> 压测工具手册：k6 与 Chaos 见 [server/perf/README.md](../../perf/README.md)，1w TCP 压测套件见 [server/perf/tcp-1w/README.md](../../perf/tcp-1w/README.md)。
> 口径约束：以下实测均为**单机环境**产物，用于衡量同口径优化收益与验证分布式正确性不变量，**不得直接线性外推为多机百万连接容量**。

---

## 一、核心压测基线汇总

| 场景 | 硬件与拓扑 | 存储 / 队列引擎 | 规模与速率 | 吞吐 / 送达率 | 延迟（Broker ACK / E2E） | 守恒与稳定性 |
| --- | --- | --- | --- | --- | --- | --- |
| **PG17 1w TCP（`all-in-one` T2 稳态）** | macOS ARM64 (8c), JDK 25 (`-Xmx3g`), KQueue | PostgreSQL 17.12 (Hikari 32) + Redis 8.6 + Chronicle 8p | 10,000 TCP × 500/s × 60s（冷库） | 29,975 / 29,975 (**100%**) | ACK P50/P95/P99: `6.5 / 126 / 265ms`<br>E2E P50/P99: `29 / 8,750ms` | 100% 建连与 PG 守恒；0 错 0 重 |
| **PG17 1w TCP（`all-in-one` T3 阶梯）** | 同上（温态） | 同上 | 10,000 TCP，500→2000/s × 30s (149,845 msgs) | 149,845 / 149,845 (**100%**)；单机 E2E 拐点 ~1,200–1,400/s | ACK P50/P95/P99: `7.2 / 40 / 100ms`<br>500/s 档 E2E P99: **`127ms`**；全程 E2E P50/P99: `1,295 / 14,100ms` | 三轮 180,019 条全表精确守恒；**0 Full GC**（Young max 35ms）；Peak RSS `1,618 MB`；HOT 更新 `98.56%–100%` |
| **Mongo 1w TCP（6 微服务 T2 稳态）** | WSL2 (20c/16GB)，6 微服务 + 4 中间件同机 | MongoDB + Redis + Kafka (32/16p) + Consul | 10,000 TCP × 500/s × 60s | **100%** 送达 | ACK P99: **`16ms`**<br>E2E P50/P99: **`29 / 49ms`** | 0 错 0 重，`direct_push` fallback `0` |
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

# CheeseIM 服务端容量与 Chaos 验证

> 工具只提供可重复的验证入口，不代表百万 DAU 已验证。正式结论必须附环境规格、k6 summary、Prometheus 快照和故障时间线。

## 1. 长连接容量场景

选择 k6 是因为仓库无需增加 Java/Node 构建依赖。`k6/ws-im.js` 直接编码当前 typed Protobuf WS envelope，覆盖：一次性 ticket 认证、心跳、单聊发送、broker ACK、接收消息、设备 delivery 高水位 ACK、read 高水位 ACK。

准备至少与最大连接数相同的 ticket JSON，格式见 `k6/tickets.example.json`。ticket 必须在压测开始前通过 `/api/auth/login` 和 `/api/im/ws-ticket` 签发，每个 VU 独占且只能消费一次；用户按互为 peer 的成对方式准备。

```bash
mkdir -p server/perf/artifacts/smoke-001
RECONCILE=true RUN_ID=smoke-001 CONNECTIONS=20 RAMP=10s HOLD=30s RAMP_DOWN=10s \
MESSAGE_RATE=10 WS_URL=ws://127.0.0.1:5147/ws \
TICKETS_FILE="$PWD/server/perf/k6/tickets.json" \
k6 run --console-output server/perf/artifacts/smoke-001/events.jsonl --log-format raw \
  --summary-export server/perf/artifacts/smoke-001/summary.json server/perf/k6/ws-im.js

CONNECTIONS=20 node server/perf/k6/verify-summary.mjs \
  server/perf/artifacts/smoke-001/summary.json \
  server/perf/artifacts/smoke-001/events.jsonl server/perf/k6/tickets.json
```

参数：`CONNECTIONS` 是峰值 VU，`RAMP/HOLD/RAMP_DOWN` 是连接曲线，`MESSAGE_RATE` 是所有 VU 的目标总发送速率，`HEARTBEAT_MS` 默认 15 秒，`SEND_READ_ACK=false` 可关闭已读。`RECONCILE=true` 开启逐条设备对账明细，默认关闭。单机 k6 在高连接数前必须先测 load-generator 自身 CPU/端口上限；百万连接应分布式拆分，不得用单机结果外推。

正确性阈值：协议错误与重复接收、重复 broker ACK、重复 delivery ACK 必须为 0；`brokerAccepted/sent` 至少 99.9%，接受消息的预期设备集合与实际接收集合必须完全一致，单聊（`s:`）接收记录均需对应客户端发出的 delivery ACK，群聊（`g:` / `ng:`）不发送设备送达回执。`events.jsonl` 包含各 VU 独立采集的消息 ID、用户及设备，不含 ticket 或正文，只在隔离租户的正确性测试中使用。验证时传入与执行时相同的 `CONNECTIONS` 和 ticket 配置。多端使用相同 userId、不同 deviceId；普通群使用 `groupId` 替代 `peerId`，同一 groupId 的设备配置必须覆盖该测试群的所有成员及预期在线设备。单聊对端投递、发件端回显、发送用户其他设备同步分别统计，普通群按每个成员设备计算。故障恢复场景需在停止注入后继续运行至少 2 个最大重试窗口，再核对存储层历史与映射表（PostgreSQL 主存储 `im_message_history` / `im_message_id_mapping` 或启用扩展存储）中 `k6-{RUN_ID}-` 前缀的唯一数与 k6 的 `brokerAccepted` 一致。未被 broker 接受的发送不计入“服务端丢失”。

容量通过阈值：连接成功率 ≥99.9%，broker ACK p99 ≤200ms，节点 ready/processing 队列在恢复窗口内回到基线，dead 队列增量为 0，writer `drop|sync_failed|retry_exhausted_backpressure` 为 0。对账汇总同时给出客户端发送至预期设备解码的延迟分位数，缺失或倒退时间戳判为失败。跨机采集需校准时钟并记录偏差，合并各实例独立的 console output 文件后验证。明细采集仅用于隔离正确性回归，文件大小及 VU 日志开销随消息数上升。容量阈值需结合实际跨地域 SLA，零重复及零已接受消息丢失是正确性要求。

## 2. 多节点 Chaos

必须在隔离的预发布 namespace 执行。`chaos/run-chaos.sh` 默认只打印命令；只有 `CONFIRM_CHAOS=yes` 才执行。脚本不猜测 Kubernetes/虚机拓扑，通过环境变量注入目标环境已审批的 start/heal 命令，并用 trap 保证恢复。

| 场景 | 注入变量 | 核对重点 |
| --- | --- | --- |
| postoffice 重启 | `POSTOFFICE_RESTART_CMD` / `POSTOFFICE_HEAL_CMD` | 重连、stale route、processing reclaim、重复投递 |
| Redis 短断 | `REDIS_OUTAGE_CMD` / `REDIS_HEAL_CMD` | 路由/seq/read/delivery fail-fast，恢复后无水位回退 |
| Kafka broker 不可用 | `KAFKA_OUTAGE_CMD` / `KAFKA_HEAL_CMD` | 未 broker ACK 的请求明确失败，已 ACK 消息最终落历史并投递 |
| Mongo 主从切换 | `MONGO_STEPDOWN_CMD` / `MONGO_HEAL_CMD` | writer retry/backpressure/failure、history retry、cursor/read/delivery 单调 |

示例只用于说明，资源名必须替换为实际拓扑：

```bash
CONFIRM_CHAOS=yes CHAOS_DURATION_SECONDS=15 \
POSTOFFICE_RESTART_CMD='kubectl -n cheeseim rollout restart statefulset/postoffice' \
POSTOFFICE_HEAL_CMD='kubectl -n cheeseim rollout status statefulset/postoffice --timeout=180s' \
server/perf/chaos/run-chaos.sh postoffice-restart
```

每次执行保存：k6 summary、Prometheus 故障前/中/后快照、各模块日志、Kafka consumer lag、Mongo replica 状态和脚本时间戳。Prometheus 至少核对：`cheeseim_queue_publish_total{result="failure"}`、`cheeseim_node_queue_depth{state=~"ready|processing|dead"}`、`cheeseim_node_queue_retry_total`、`cheeseim_delivery_dedup_claim_total`、`cheeseim_writer_operation_total{result=~"drop|sync_failed|retry_exhausted_backpressure"}`、`cheeseim_online_route_lookup_total{result="stale"}`。

## 3. Go 高并发 TCP 压测（5w～50w 阶梯规划）

单机 k6 受每 VU 独立 JS 运行时内存限制，适合 WS 回归及混合场景的 WS 流量编排。Linux 下的 5w / 10w 及多机 20w / 30w / 50w 阶梯压测请使用零外部依赖 Go 压测器（`server/perf/tcp-loadgen/`），套件使用见 `server/perf/tcp-1w/README.md`，完整阶梯与复杂业务混合测试计划见 `server/perf/CAPACITY_PLAN.md`。

## 4. Smoke 与语法验证

```bash
node --input-type=module --check < server/perf/k6/ws-im.js
node --check server/perf/k6/verify-summary.mjs
node --test server/perf/k6/verify-summary.test.mjs
bash -n server/perf/chaos/run-chaos.sh
CONFIRM_CHAOS=no POSTOFFICE_RESTART_CMD='true' server/perf/chaos/run-chaos.sh postoffice-restart
```

本地没有 k6 时只做以上静态验证；具备 k6 和两张有效 ticket 后再执行 `CONNECTIONS=2 HOLD=10s MESSAGE_RATE=1` 的真实 smoke。

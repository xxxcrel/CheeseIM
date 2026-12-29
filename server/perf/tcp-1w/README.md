# Linux TCP 压测套件手册（`bootstrap-all` / `standalone` / `cluster`）

> 目标：在 Linux Epoll 环境下基于零外部依赖 Go TCP 压测器（`server/perf/tcp-loadgen/`）执行长连接（`:5148`）建连、心跳、单聊送达、普通群写扩散（零群送达 + 前台已读）、超级群读扩散与混合负载压测，配合 PostgreSQL 双向守恒核账。

完整测试计划（**5w → 10w → 20w → 30w → 50w** 阶梯、三部署形态上限/瓶颈说明与复杂业务混合测试矩阵）见 [CAPACITY_PLAN.md](../CAPACITY_PLAN.md)，实测基线登记见 [BENCHMARKS.md](../../docs/architecture/BENCHMARKS.md)。默认每档发送达成率 ≥99%、各档和总量 ACK P99 ≤200ms、E2E P99 ≤500ms。独立压测器可通过 `--min-rate-ratio`、`--max-ack-p99-ms`、`--max-e2e-p99-ms` 调整。按阶梯判定时使用 `stages[].targetRatePerSec`。

## 1. 目录结构

- `server/perf/tcp-loadgen/` — 零外部依赖 Go TCP 压测器（严格对齐 `TcpEnvelopeCodecSupport` 32 字节帧头、16B `requestId`、Protobuf wire 与 `ImTokenService` HS256 离线签发，内置同机 E2E 延迟统计）。
- `server/perf/tcp-1w/common.env` — 双模式共享环境变量与 JDK 25 自动探测。
- `server/perf/tcp-1w/01-wsl-tune.sh` — Linux 内核 `sysctl` 调优与环境体检脚本。
- `server/perf/tcp-1w/02-start-all-in-one.sh` — 模式 A（`bootstrap-all`）构建/启停脚本。
- `server/perf/tcp-1w/03-start-microservices.sh` — 模式 B（6 微服务）构建/顺序启停脚本。
- `server/perf/tcp-1w/04-run-suite.sh` — 一键执行 `T0/T1/T2/T3`，自动抓取 Prometheus 快照、系统资源采样与落库守恒核对。

## 2. 压测前准备

### 2.1 内核参数调优与体检

```bash
ulimit -n 65536
bash server/perf/tcp-1w/01-wsl-tune.sh
```

### 2.2 启动中间件

- **两种模式共用（MongoDB `:27017` 或 PostgreSQL `:5432` + Redis `:6379`）**：
  ```bash
  # MongoDB（默认）
  docker compose -f distro/docker/docker-compose.e2e.yml up -d
  mongosh mongodb://127.0.0.1:27017/cheese_im distro/mongo/ensure-im-indexes.js

  # PostgreSQL 17（零 MongoDB 模式）
  psql "$POSTGRES_URI" -f distro/postgres/schema-business.sql -f distro/postgres/schema-history.sql
  psql "$POSTGRES_URI" -c "ANALYZE;"
  # 启动与压测时传 CHEESEIM_STORAGE_TYPE=postgres CHEESEIM_POSTGRES_URL=jdbc:postgresql://127.0.0.1:5432/cheese_im
  ```
- **仅微服务模式额外需要（Consul `:8500` + Kafka `:9092`）**：
  - Consul 单机多服务需设置 `limits.http_max_conns_per_client = 4000`。
  - Kafka 预建 8 个主题（4 主主题 + 4 DLT，12 分区、单机 RF=1）：
    ```bash
    ./distro/create-im-topics.sh \
      --bootstrap-server 127.0.0.1:9092 \
      --partitions 12 \
      --replication-factor 1 \
      --min-in-sync-replicas 1
    ```

### 2.3 验证 Go 压测器单测

```bash
cd server/perf/tcp-loadgen && go test -v ./...
```

## 3. 执行对比压测

### 模式 A：`bootstrap-all`（单 JVM）

```bash
ulimit -n 65536
bash server/perf/tcp-1w/02-start-all-in-one.sh start

# 依次跑 T0(20连冒烟) -> T1(1w心跳) -> T2(1w+500msg/s) -> T3(1w阶梯500..2000msg/s)
bash server/perf/tcp-1w/04-run-suite.sh all-in-one T0
bash server/perf/tcp-1w/04-run-suite.sh all-in-one T1
bash server/perf/tcp-1w/04-run-suite.sh all-in-one T2
bash server/perf/tcp-1w/04-run-suite.sh all-in-one T3

bash server/perf/tcp-1w/02-start-all-in-one.sh stop
```

### 模式 B：微服务（6 独立 JVM）

> 两种模式分时执行，使用独立的测试存储和队列目录。对照前核对启动日志中的实际存储类型。

```bash
ulimit -n 65536
bash server/perf/tcp-1w/03-start-microservices.sh start
bash server/perf/tcp-1w/03-start-microservices.sh status

bash server/perf/tcp-1w/04-run-suite.sh microservices T0
bash server/perf/tcp-1w/04-run-suite.sh microservices T1
bash server/perf/tcp-1w/04-run-suite.sh microservices T2
bash server/perf/tcp-1w/04-run-suite.sh microservices T3

bash server/perf/tcp-1w/03-start-microservices.sh stop
```

## 4. 产物归档与扩展到 5w / 10w / 20w–50w

每轮产物归档在 `server/perf/artifacts/`（Git 忽略）：
- `summary.json` — 连接成功率、AUTH / Broker ACK / E2E 延迟分位、停发快照（`stopSend`）与排空后核账、红线判定。
- `--send-delivery-ack` 仅作用于单聊（`s:...`），群聊与通知会话零送达（`groupDeliveryAckAttempted=0`）；`normal-group` 开启 `--send-read-ack=true` 后通过 `--group-read-ratio` 与 `--group-read-ack-interval`（默认 `250ms`）按固定读者子集周期合并上报已读。
- `deliveryAckRejected` 只统计按当前连接和请求 ID 匹配到在途送达回执的错误响应。
- `deliveryAckPending` 记录断开连接后仍未收到终态响应的请求数。拒绝和未决均不能计为成功，总错误数仍包含所有服务错误。
- `prom-before-*.txt` / `prom-after-*.txt` — 各模块 Prometheus 快照。
- `sys-sample.log` — 每 5s 的 `ss -s`、内存与进程 CPU/RSS 曲线。
- `storage-conservation.txt` — 消息用例的存储核账，纯心跳除外。PostgreSQL 依赖 `psql` 与 `jq`，除 `im_message_history` / `im_message_id_mapping` 外，群批次额外核对 `im_device_conversation_delivery` 零行约束及 `im_user_conversation_sync_point` / `im_group_member` 已读与成员授权一致性，单聊保留 `im_device_conversation_delivery` 校验。缺依赖、查询失败、历史与映射或状态核对不符均返回非零。独立复查执行 `bash server/perf/tcp-1w/verify-postgres.sh <summary.json>`，按相同环境变量指定库。

扩展至 5w / 10w 时，通过 `--local-ips`（或 `LOCAL_IPS="127.0.0.2,127.0.0.3,127.0.0.4,127.0.0.5"`）启用多源 IP 绑定；20w / 30w / 50w 集群阶梯需采用多压测机分布式拉起并按 [CAPACITY_PLAN.md](../CAPACITY_PLAN.md) 合并稳态核账，禁止在 `bootstrap-all` 或 `standalone` 形态强压超过 10w 单网关上限。

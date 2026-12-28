# 1w TCP 双模式压测手册（bootstrap-all vs 微服务）

> 目标：在单机 Linux 环境下对比单 JVM `bootstrap-all` 与 6 独立微服务在 **10,000 TCP 长连接（`:5148`）** 下的连接内存成本、稳态延迟（Broker ACK & 真实 E2E）与吞吐拐点。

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

> 切换模式前建议清理 Redis 与测试历史集合（`redis-cli FLUSHDB`），避免前序轮次数据干扰内存基线。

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

## 4. 产物归档与扩展到 5w / 10w

每轮产物归档在 `server/perf/artifacts/tcp-1w/<mode>-<suite>-<timestamp>/`：
- `summary.json` — 连接成功率、AUTH / Broker ACK / E2E 延迟分位、红线判定。
- `prom-before-*.txt` / `prom-after-*.txt` — 各模块 Prometheus 快照。
- `sys-sample.log` — 每 5s 的 `ss -s`、内存与进程 CPU/RSS 曲线。
- `mongo-conservation.txt` — `message_id_mapping` 去重计数与客户端 `brokerAccepted` 守恒核对。

后续平滑扩展至 5w / 10w 时，直接通过 `--local-ips`（或 `LOCAL_IPS="127.0.0.2,127.0.0.3,127.0.0.4,127.0.0.5"`）启用多 loopback 源 IP 绑定即可，无需修改压测器代码。

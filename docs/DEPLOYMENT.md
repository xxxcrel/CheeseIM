# CheeseIM 部署运行模式

> 状态：**权威**。本文件定义服务端的启动模式、配置叠加方式和外部依赖；与代码冲突时以 `server/infra/config/src/main/resources` 为准。

## 1. 运行模式

运行模式只使用一个配置键：`cheeseim.runtime.mode`。`base/common.yml` 的默认值为 `standard`，启动入口或 profile 可以覆盖它。

| 模式 | 启动入口 | 队列与 Dubbo | 必需中间件 | 适用场景 |
| --- | --- | --- | --- | --- |
| `standalone` | `./gradlew :posthub:bootRun` | Chronicle + injvm | Redis、PostgreSQL | 本地联调 |
| `standard` | 各模块的 `main` 方法 | 本地默认值 + Consul/Dubbo 远程 | PostgreSQL（或扩展引擎）、Redis、Consul；Kafka 按队列配置 | 拆分模块本地联调 |
| `cluster` | 独立模块加 `cluster` profile | Kafka + Dubbo 远程 | PostgreSQL + PgBouncer（或扩展引擎集群）、Redis Sentinel/Cluster、Kafka、Consul | 集群部署 |

`application-posthub.yml` 显式设置 `standalone`；`profiles/cluster.yml` 显式设置 `cluster`。不要新增 `app.runtime.*`、`app.modules.*` 或按配置导入顺序推断运行模式。

### 快捷启动

在仓库根目录使用 Python 3.9+ 和 JDK 25。交互终端安装了 fzf 时，`./start.py` 先选择模式，再用 Tab 多选客户端，Enter 确认。无 fzf 时默认启动 `standalone` 和 `ops-center`。

```bash
./start.py
./start.py standalone --web
./start.py standard --box --desk
./start.py cluster --env-file ~/.config/cheeseim/cluster.env
./start.py standalone --skip-build --no-ops
```

- 所有模式默认启动 `ops-center`（HTTP 18090，管理端口 19090）。首次使用需为运维账号准备 [运维表](../distro/postgres/schema-ops.sql)。`--dry-run` 仅打印计划，`--skip-build` 复用服务端 bootJar。
- `standard` 启动六个独立服务，默认连接 Consul 8500、Kafka 9092。`cluster` 在当前机器各启动一个业务实例，按第 3 节配置外部依赖，通过 `REDIS_CLUSTER_NODES` 或 `REDIS_SENTINEL_NODES` 选择 Redis profile。脚本不负责部署中间件。
- `standalone` 和 `standard` 读 `~/.config/cheeseim/local.env`，`cluster` 只读 `~/.config/cheeseim/cluster.env`。可用 `--env-file` 替换文件。每行一个 `KEY=VALUE`，不加 shell 引号，已导出的环境变量优先。凭据文件权限建议设为 `600`。
- 本地 PostgreSQL 默认使用 `jdbc:postgresql://127.0.0.1:5432/cheese_im` 和用户 `cheeseim`。配置 `CHEESEIM_POSTGRES_PASSWORD`、`SPRING_DATA_REDIS_PASSWORD`，S3 兼容存储还需 `CHEESEIM_OBJECT_STORAGE_ENDPOINT`、`CHEESEIM_OBJECT_STORAGE_ACCESS_KEY`、`CHEESEIM_OBJECT_STORAGE_SECRET_KEY` 和已建好的 `CHEESEIM_OBJECT_STORAGE_BUCKET`（默认 `cheeseim-media`）。
- `--web` 启动 CheeseWeb（默认 5173），`--desk` 从源码构建并启动 CheeseDesk，`--box` 在当前终端运行 CheeseBox。Web 和桌面端需要 Node.js/npm，桌面端和 TUI 需要 Go 及对应平台构建工具。
- 服务日志位于 `logs/launcher/`。Ctrl-C 或退出 CheeseBox 会停止本次启动的进程，保留外部中间件。

### 旧版本升级与回滚

| 旧 CLI | 旧 runtime.mode | 新 CLI 与 runtime.mode | 业务入口 |
| --- | --- | --- | --- |
| all-in-one | all-in-one | standalone | posthub |
| standard（曾接受 standalone 别名） | standalone | standard | 六服务 |
| cluster | cluster | cluster | 六服务，激活 cluster profile |

1. 保存旧版本、环境文件、启动参数和服务定义。停旧进程前先排空本地队列。旧拆分部署须同时检查启动脚本、JVM 参数、`CHEESEIM_RUNTIME_MODE` 和外置 YAML，改为 `standard` 或移除显式覆盖。旧 CLI 别名 `standalone` 现在会启动单 JVM。
2. 停旧进程，配套替换二进制、配置与脚本。聚合入口由 `bootstrap-all` 改为 `posthub`，外置 `application-all.yml` 改为 `application-posthub.yml`，远程 Dubbo 导入改为 `shared/dubbo-standard.yml`。重新构建 JAR 和 AOT 缓存。先核对 dry-run 进程清单，再启动并检查模式、探针、队列和注册信息。
3. 回滚时先停止新进程，恢复旧制品、启动命令和同版配置，再按旧矩阵启动。不要用新模式值启动旧制品。

直接运行独立服务且未配置队列时，自动装配默认选择 Chronicle。`./start.py standard` 默认设置 Kafka，可用 `CHEESEIM_QUEUE_TYPE` 覆盖。cluster 必须同时激活对应 profile，单独指定模式不会加载集群配置。

## 2. 本地 standalone

`application-posthub.yml` 已内置仅限本地联调的默认密钥，也可按需通过环境变量覆盖后启动：

```bash
export CHEESEIM_TOKEN_SECRET='replace-with-a-secret-of-at-least-32-characters'
export CHEESEIM_SERVER_API_SECRET='replace-with-a-s2s-secret-of-at-least-32-characters'
cd server
./gradlew :posthub:bootRun
```

默认暴露 HTTP `18079`、WebSocket `5147`（`/ws`）、TCP `5148` 与内网直推 `5149`，管理端口 `19079` 承载 Actuator 与 `/ops/**` 运维接口。Dubbo 使用 injvm，不开放网络端口。离线推送维护任务由 `cheeseim.push.scheduled-tasks.enabled` 显式控制，standalone 默认启用。

### 2.1 运维控制面（`ops-center` + `CheeseOps`）

在已导入 `distro/postgres/schema-ops.sql` 后，可按需独立启动运维控制面与控制台前端（停机对业务零传导）：

```bash
# 启动 ops-center（默认监听 127.0.0.1:18090，管理端口 19090）
cd server && ./gradlew :ops-center:bootRun

# 启动 CheeseOps 前端控制台（默认 127.0.0.1:5180，代理 /api/ops -> 127.0.0.1:18090）
cd apps/CheeseOps && npm run dev
```

集群模式下 `ops-center` 通过 Consul 目录自动发现全部业务节点并仅探测各节点管理端口 `/ops/**`，详见 [`server/docs/architecture/OPS_CENTER.md`](../server/docs/architecture/OPS_CENTER.md)。

## 3. 独立模块与 cluster overlay

每个独立模块的启动类默认加载同名 `application-{module}.yml`；该文件导入 `base/common.yml` 与 `modules/{module}.yml`。集群部署在此基础上叠加 `cluster` profile，例如：

```bash
cd server
./gradlew :postmaster:bootRun --args='--spring.profiles.active=cluster,redis-cluster'
```

cluster profile 不提供任何中间件的 `localhost` 默认值，部署时必须配置：

| 配置 | 用途 |
| --- | --- |
| `CHEESEIM_STORAGE_TYPE` | 当前支持的主存储引擎为 `postgres` |
| `CHEESEIM_POSTGRES_URL` | PostgreSQL 业务库 JDBC URL（配套 `CHEESEIM_POSTGRES_USERNAME` / `CHEESEIM_POSTGRES_PASSWORD`）；可选 `CHEESEIM_HISTORY_POSTGRES_URL` 物理分离历史库；集群前置 [`distro/postgres/pgbouncer.ini`](../distro/postgres/pgbouncer.ini) |

| `KAFKA_BOOTSTRAP_SERVERS` | Kafka broker 列表 |
| `KAFKA_TRANSACTION_ID_PREFIX` | 可选；Kafka 事务 producer 前缀，显式配置时必须包含 pod/节点唯一部分 |
| `KAFKA_TOPICS_AUTO_CREATE_ENABLED` | 生产保持 false；topic 由 migration 预创建，应用启动仍强校验契约 |
| `CONSUL_SERVER_ADDR`（可选 `CONSUL_GROUP`） | 服务注册、配置与元数据中心 |
| `REDIS_SENTINEL_*` 或 `REDIS_CLUSTER_*` | Redis 高可用拓扑 |
| `REDIS_PASSWORD` | Redis 认证（如启用） |
| `CHEESEIM_TOKEN_SECRET` | IM Token HS256 主签名密钥（≥32 字节），仅注入 `postdesk` 与 `postoffice`；轮换期配合 `CHEESEIM_TOKEN_PREVIOUS_SECRET` |
| `CHEESEIM_SERVER_API_SECRET` | `/api/server/**` S2S 管理面共享密钥（≥32 字节），仅注入 `postdesk`；未配置默认 fail-closed；可选 `CHEESEIM_SERVER_API_PREVIOUS_SECRET` 与 `CHEESEIM_SERVER_API_ALLOWED_IPS` |
| `CHEESEIM_NODE_ID` | postoffice 稳定节点 ID；cluster 下必填，重启不得变化 |

集群默认 `CHEESEIM_QUEUE_TYPE=kafka`。仅可选择一个 Redis profile：`redis-sentinel` 或 `redis-cluster`。

每个独立启动配置都显式 import `profiles/cluster.yml`，该文件自身只在 `cluster` profile 激活。
这是必要约束：启动类使用自定义 `spring.config.name=application-{module}` 后，Spring Boot 不会仅凭
profile 名自动加载另一个 base name 的 `profiles/cluster.yml`。

应用 Pod 默认没有 Kafka DDL 权限。首次部署先执行：

```bash
./distro/create-im-topics.sh \
  --bootstrap-server '<broker-list>' \
  --replication-factor 3 \
  --min-in-sync-replicas 2 \
  --retention-ms 604800000
```

脚本从 `TopicNames` 读取 3 个主 topic（`ingress` / `group-fanout` / `offlinepush`），并同时创建 6 个主/DLT topic。省略 `--partitions` 时三个主 topic 均为 **64** 分区（`.DLT` 自动继承，可用 `--partitions` 统一覆盖）。已有 topic 不会被静默改分区、
副本或配置；若与契约不兼容，应用启动校验会失败，运维必须使用显式 partition expansion、
replica reassignment 或 `kafka-configs` migration，不能由业务 Pod 自动修改。

## 4. 中间件 compose 边界

`distro/docker/docker-compose.middleware.yml` 只启动 Consul、Kafka、Zookeeper 与 Kafka Console，用于本地拆分模块联调；它**不**包含 PostgreSQL 与 Redis，数据库和 Redis 须由本地或目标部署环境单独提供。

该 compose 中 Kafka 为容器网络与宿主机分别暴露监听器：Console 使用 `kafka:9092`，宿主机启动的模块应使用 `localhost:9094`。生产环境必须以实际 broker 地址设置 `KAFKA_BOOTSTRAP_SERVERS`，不要沿用本地端口。

## 5. 服务镜像

`server/Dockerfile` 是六个生产服务的统一镜像入口，只允许
`postdesk/postbook/postdepot/postoffice/postman/postmaster`，明确拒绝把 posthub 或 ops-cli
误发布为常驻业务服务。

离线推送使用镜像 `cheeseim/postman` 和 Secret `cheeseim-postman-secrets`。管理端口、消费总尝试次数和重试间隔分别由
`CHEESEIM_POSTMAN_MANAGEMENT_PORT`、`CHEESEIM_POSTMAN_MAX_ATTEMPTS`、`CHEESEIM_POSTMAN_RETRY_INTERVAL_MS` 设置，默认值为 19082、6 和 4000 毫秒。
`postbook.postbox` 是会话收件箱包，随 `postbook` 一起部署。

以仓库 `server/` 为 build context：

```bash
docker build \
  --build-arg MODULE=postmaster \
  --build-arg VERSION=1.0.0 \
  -t cheeseim/postmaster:1.0.0 \
  server
```

镜像默认启用 `cluster` profile，以 UID/GID 10001 非 root 运行，并让 JVM 按容器内存上限计算 heap。
Spring Boot fat jar 在构建阶段拆成 dependency/loader/application 层，业务代码变化不会让基础依赖层全部失效。
部署必须显式设置前述中间件环境变量、模块端口、CPU/内存 request/limit（集群默认关闭 2PC 事务 `KAFKA_TRANSACTIONAL_SEND=false`；显式开启强事务时须同时设置唯一
`KAFKA_TRANSACTION_ID_PREFIX`）。`/app/logs`、`/app/data` 可写，但 cluster 模式不得把本地目录当作
可靠消息或业务数据存储。

基础镜像 tag 当前尚未使用 digest 固定；进入正式供应链前必须由镜像同步流程锁定 digest、生成 SBOM
并完成签名/漏洞扫描。Dockerfile 不声明通用 `HEALTHCHECK`，因为各模块管理端口和依赖不同，
探针由后续 Kubernetes 工作负载显式配置。

## 6. 端口矩阵

| 模块 | HTTP/长连接端口 | Dubbo 端口 |
| --- | --- | --- |
| standalone | HTTP 18079 / WS 5147 / TCP 5148 / DirectPush 5149 | injvm |
| postdesk | HTTP 18079 / management 19079 | consumer only |
| postbook | HTTP 18085 / management 19085 | 20885 |
| postdepot | HTTP 18086 / management 19086 | 20886 |
| postoffice | WS 5147 / TCP 5148 / DirectPush 5149 / management 19080 | 20880 |
| postman | management 19082 | 20882 |
| postmaster | management 19081 | 20881 |

独立模块的管理端口只暴露 `/actuator/health`、`/actuator/health/liveness`、
`/actuator/health/readiness`、`/actuator/info` 和 `/actuator/prometheus`。liveness 只表示进程自身，
不得因主存储或 Redis 短暂故障触发重启风暴；readiness 按模块实际依赖收敛：`postdesk` / `postoffice` / `postman` 均无数据库依赖（`postman` 显式配置 `enabled-domains: none`），探针仅包含 `readinessState,redis`；`postbook` / `postdepot` / `postmaster` 包含 `readinessState,storage,redis`。
管理端口不得通过公网 Service/Ingress 暴露，必须由 NetworkPolicy/安全组只允许 kubelet、
Prometheus 和运维网访问。Kafka readiness 仍需专用 AdminClient health indicator 后才能纳入探针。

`postdesk` 应用层限流采用两级策略：未携带或携带无效 Bearer Token 的请求按源 IP 限流（默认 `120` 次/60 秒）；仅在服务端完成 HS256 验签后才放宽该 IP 限流（本地默认 `1200`、集群默认 `60000` 次/60 秒以兼容运营商 NAT）并叠加单用户 `120` 次/60 秒限流，避免伪造 Authorization 头绕过 IP 保护。仅当 Ingress/LB 覆盖而非透传客户端 `X-Forwarded-For` 时才设置 `CHEESEIM_API_RATE_LIMIT_TRUSTED_PROXY_HOPS`（本地默认 `0`，集群默认 `1`）。大规模生产仍需在边缘层配置连接数、带宽、请求体和 DDoS 防护，应用层 Redis 限流不能替代边缘保护。

## 7. Kubernetes / Helm

[`distro/helm/cheeseim`](../distro/helm/cheeseim/README.md) 提供六服务 Chart。它只部署应用，
不在同一 Chart 搭建 PostgreSQL、Redis、Kafka 或 Consul，也不创建任何 Secret。

关键约束：

- postdesk/postbook/postdepot/postman/postmaster 使用 Deployment；
- postoffice 使用 StatefulSet，以稳定 ordinal Pod 名作为 gateway nodeId，保证 `gateway:push:node:{nodeId}` 直连端点稳定可路由；
- 默认 3 副本、PDB `minAvailable=2`、双 topology spread；这只是 HA 基线，不是百万 DAU 容量证明；
- root filesystem 只读、UID 10001、禁提权、drop all capabilities、不挂载 ServiceAccount token；
- image 必须在生产 values 中改为不可变 digest；
- 每个服务引用独立 Secret，`CHEESEIM_TOKEN_SECRET` 仅注入 `postdesk` 与 `postoffice`，`CHEESEIM_SERVER_API_SECRET` 仅注入 `postdesk`；
- NetworkPolicy 默认只允许同 namespace Dubbo、ingress namespace 的外部入口和 monitoring namespace 的管理端口；
- egress 暂不限制，待列全 DNS/Consul/Kafka/PostgreSQL/Redis/厂商推送地址后再收紧。

正式安装前必须执行 `helm lint`、`helm template` 和 `kubectl apply --dry-run=server`。

postbook 异步合并已读与送达进度，postmaster 按会话分片执行在线直推，默认 termination grace 为 120 秒、
preStop 为 15 秒；writer 在收到停机后最多等待当前批次 30 秒，再 drain 队列。发布前观察
`cheeseim_writer_backlog_*`，积压或 oldest age 超阈值时不得继续滚动，实际 grace 由退出演练校准。

已安装 Prometheus Operator CRD 的集群可显式启用 `monitoring.serviceMonitor.enabled` 与
`monitoring.prometheusRule.enabled`；默认关闭以兼容无 CRD 集群。启用时需用 additionalLabels
匹配 Prometheus selector，并保证 monitoring NetworkPolicy namespace selector 与实际部署一致。

## 8. 容量与故障验证

集群发布前按 [`server/perf/README.md`](../server/perf/README.md) 执行 k6 长连接 smoke 和目标容量阶梯测试。脚本覆盖 auth、heartbeat、chat-send、read 与 delivery ACK，并用 broker ACK、唯一接收数和 delivery ACK 数核对已接受消息的零丢失/零重复。

多节点 chaos 只允许在隔离的预发布环境执行。至少覆盖 postoffice 重启、Redis 短断、Kafka broker 不可用和PostgreSQL primary failover；保存 k6 summary、Prometheus 快照、consumer lag 与存储集群状态。未附这些证据时，不得把估算连接数描述为已验证容量。

## 9. 灾备恢复

区域恢复必须遵循 [`DISASTER_RECOVERY.md`](DISASTER_RECOVERY.md)。PostgreSQL 是业务与历史持久状态主真相源（含 `im_conversation_sequence` 已提交上界）；
Redis 恢复使用空集群或新 namespace，禁止整体回灌与数据库/Kafka 不同时间点的 RDB/AOF，
避免陈旧路由、已读/送达水位或过期消费 inbox 状态错乱。

Kafka retention 只提供重放窗口，不等于备份；生产需保留 topic/consumer offset 时间线并按业务 RPO
部署跨区域复制。每季度在隔离环境完成 PITR、空 Redis 重建、Kafka offset、六服务灰度恢复和 k6 smoke，
保存实际 RPO/RTO 证据。

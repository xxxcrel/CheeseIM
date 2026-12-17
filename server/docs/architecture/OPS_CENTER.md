# CheeseIM 运维管理中心（ops-center）架构设计

> 状态：**Proposed（正式设计稿，待分阶段落地）**。
> 范围：`common/ops-api`、`infra/ops-agent`、`runtime/ops-kernel`、`runtime/ops-center`（含同源前端 `frontend/`）、`common-core` 节点身份下沉与过滤钩子、`message_protocol.proto` `SERVER_GOAWAY(38)` 排空协议及五端重连契约、`distro/postgres/schema-ops.sql`。
> 与现有代码冲突时以代码为准；实施时遵守根 `AGENTS.md`、`server/AGENTS.md` 与 [ASSESSMENT.md](ASSESSMENT.md) 边界约束。

---

## 一、架构决策基线

| 编号 | 维度 | 决策 |
| --- | --- | --- |
| D1 | 注册与配置下发 | 保留 Consul（服务目录 + KV）；不引入 Nacos |
| D2 | 容器编排关系 | 核心生命周期与运维能力不依赖 K8s；K8s 作为可选适配器提供 Pod 视图、批次推进与扩缩容增强 |
| D3 | 运维持久化 | 仅支持 PostgreSQL（独立 `cheeseim_ops` schema），不进入 `storage-jdbc` 多方言 SPI 与共享 TCK |
| D4 | 控制通道认证 | HMAC-SHA256 请求签名，支持 `current` / `previous` 双密钥无损轮换 |
| D5 | 控制台认证 | 本地账号（Argon2id）+ 强制 TOTP（RFC 6238）+ 高危操作二次验证（Step-up） |
| D6 | 前端位置与托管 | 前端源码置于 `server/runtime/ops-center/frontend`，构建产物打入 `ops-center` 静态资源同源托管，并反向代理嵌入 Grafana / Kafka UI / Consul UI |
| D7 | 长连接排空协议 | `message_protocol.proto` 新增 `SERVER_GOAWAY(38)`（`ProtoServerGoawayNotify`），Java 服务端与五个客户端同步支持 |
| D8 | 消息过滤语义 | 首期支持 `BLOCK`（明文错误码拒发）与 `MARK`（放行并异步记审），不引入静默丢弃与服务端改写正文 |
| D9 | 多数据中心预留 | 当前不实现跨 DC 调度；运维模型统一携带 `clusterId`，数据面遵守第十九节约束 |

---

## 二、总体拓扑与核心不变量

```mermaid
flowchart TB
    subgraph OPS["ops-center (HTTP 18090 / management 19090)"]
        UI["同源静态控制台 (/)"]
        API["管理 API (/ops-api/v1/**)"]
        EMBED["嵌入工具反向代理 (/embed/**)"]
        ORCH["运维编排器 (drain / release / redrive / config)"]
        SEC["本地账号 + TOTP + RBAC + 审批"]
    end

    API --> PG[("PostgreSQL (cheeseim_ops)")]
    ORCH --> CONSUL["Consul Catalog + KV"]
    ORCH --> KAFKA["Kafka AdminClient + ops-kernel"]
    ORCH --> REDIS[("Redis (ops:* 命名空间)")]
    API --> PROM["Prometheus HTTP API"]
    ORCH -.可选适配.-> K8S["Kubernetes API"]
    EMBED --> GRAF["Grafana"]
    EMBED --> KUI["Kafka UI"]
    EMBED --> CUI["Consul UI"]

    subgraph NODE["7 类业务服务进程 (management 端口)"]
        AGENT["ops-agent (/ops/**)"]
        LC["LifecycleController"]
        RC["RuntimeConfigRegistry"]
        DIAG["DiagnosticsProvider"]
    end

    ORCH -->|"HMAC-SHA256 签名 HTTP"| AGENT
    AGENT -->|"注册 cheeseim-node + Meta"| CONSUL
    RC -->|"Blocking Query (stale)"| CONSUL
    RC -->|"按版本分块拉取规则快照"| REDIS
```

### 核心不变量

1. **控制面故障零传导**：`ops-center` 停机或重启期间，7 个核心服务消息收发、路由、投递与离线推送不受影响；业务节点持有内存与本地磁盘的 last-known-good 配置与规则快照。
2. **生命周期内建于业务进程**：`SIGTERM` 停机与 `ops-center` 手动排空进入同一个进程内 `LifecycleController`，物理机、`systemd`、Docker 与 K8s 行为一致。
3. **私有状态结构封装**：`ops-center` 不直连读取业务服务的私有 Redis key 或业务表结构；单用户/会话/消息诊断通过各服务实现的只读 `DiagnosticsProvider` SPI 汇总。
4. **同步热路径零新增远程 I/O**：`MessageSendPipeline` 内的消息过滤与轨迹判定全部纯内存完成；命中 `MARK` 或轨迹采集均写入本地有界非阻塞队列（满则丢弃并计数），由后台线程异步批量刷入 Redis。
5. **存储职责隔离**：PostgreSQL `cheeseim_ops` 为运维唯一持久真相源；Consul KV 仅承载 ≤ 64KB 的运行时参数快照与版本指针；超过 64KB 的编译态词库与短期轨迹流存放于 Redis `ops:*` 键空间。
6. **全写操作强审计**：所有状态变更、命令下发、审批流转与 DLT 明文查看均追加写入 `ops_audit_log`，节点侧命令执行按 `commandId` 幂等。

---

## 三、模块划分与依赖边界

| 模块 | 物理路径 | Gradle 项目名 | 职责边界 |
| --- | --- | --- | --- |
| `ops-api` | `server/common/ops-api` | `:ops-api` | 跨模块运维契约：节点元数据、命令与回执 DTO、`RuntimeConfigBinding` / `DiagnosticsProvider` / `DrainParticipant` SPI、HMAC 签名常量 |
| `ops-agent` | `server/infra/ops-agent` | `:ops-agent` | 业务节点内嵌代理：`cheeseim-node` 注册、管理子上下文 `/ops/**` 端点、HMAC 验签、`LifecycleController`、Consul Blocking Query 配置与规则热加载 |
| `ops-kernel` | `server/runtime/ops-kernel` | `:ops-kernel` | 自 `ops-cli` 下沉的 Kafka DLT 分页摘要查询、单条校验 redrive 与 `im_dlt_redrive_audit` 租约内核 |
| `ops-cli` | `server/runtime/ops-cli` | `:ops-cli` | 应急命令行工具（break-glass），委托 `ops-kernel` 执行，保留无网络端口边界 |
| `ops-center` | `server/runtime/ops-center` | `:ops-center` | 运维控制面后端与同源前端宿主（`server/runtime/ops-center/frontend`） |

### 依赖约束与门禁规则

```text
ops-api      → common-api
ops-agent    → compile: ops-api, common-core | 被 7 个业务服务与 bootstrap-all 以 runtimeOnly 引入
ops-kernel   → compile: common-api, common-core | runtimeOnly: infra-queue, storage-postgres
ops-cli      → compile: ops-kernel, common-api, common-core
ops-center   → compile: ops-api, ops-kernel, common-api | 独立 jOOQ 代码生成（schema-ops.sql）
7 个业务服务  → compile: common-api, common-core, ops-api | runtimeOnly: ops-agent
```

- 跨模块枚举统一置于 `common-api` `enums` 包并以 `*Enum` 命名（含 `code` / `desc` / `fromCode`）。
- `server/build.gradle` 的 `verifyModuleDependencyGraphBoundary` 与包所有权门禁同步登记上述 4 个新模块：禁止业务服务 `implementation` 依赖 `:ops-agent`，禁止 `:ops-center` 依赖任何 `:post*` 业务实现模块。

---

## 四、节点身份与服务清单（不依赖 K8s）

### 4.1 `NodeIdentityProvider` 下沉

将 `postoffice` 现有的 `NodeIdentityProvider` 下沉至 `common-core`（`com.cheeseocean.im.common.core.node`），7 个服务及 `bootstrap-all` 统一注入：

| 属性 | 解析优先级 / 来源 | 说明 |
| --- | --- | --- |
| `nodeId` | `CHEESEIM_NODE_ID` → `HOSTNAME` → `{hostname}-{6位Base36启动熵}` | 进程存活期内恒定；K8s StatefulSet 下等于 Pod 名 |
| `module` | `spring.application.name` | `postdesk` / `postbook` / `postdepot` / `postoffice` / `postbox` / `postmaster` / `postman` / `all` |
| `clusterId` | `CHEESEIM_CLUSTER_ID`（默认 `default`） | 集群与未来多 DC 隔离键 |
| `lane` | `CHEESEIM_RELEASE_LANE`（默认 `base`） | 灰度泳道标识 |
| `version` / `gitSha` / `buildTime` | Gradle `springBoot { buildInfo() }` 生成 `META-INF/build-info.properties` | 版本矩阵与发布门禁依据 |
| `startedAt` | JVM 进程启动时间戳 | 运行时长计算 |

### 4.2 Consul 运维目录注册（`cheeseim-node`）

`postdesk` 为纯 Dubbo Consumer，不向 Dubbo 注册中心暴露 Provider 实例。`ops-agent` 统一向 Consul Agent 注册独立运维服务 `cheeseim-node`，覆盖全部 7 类服务：

| 字段 | 取值 |
| --- | --- |
| `Service Name` | `cheeseim-node` |
| `Service ID` | `{clusterId}-{module}-{nodeId}` |
| `Address` / `Port` | `CHEESEIM_OPS_AGENT_ADVERTISE_HOST`（缺省取首个非回环内网网卡地址）/ 模块 `management` 端口 |
| `Tags` | `cluster:{clusterId}`、`module:{module}`、`lane:{lane}` |
| `Meta` | `nodeId`、`module`、`clusterId`、`lane`、`version`、`gitSha`、`lifecycleState`、`runtimeConfigVersion`、`filterRuleVersion`、`keyFingerprint`、`startedAt` |
| `Check` | HTTP `GET /actuator/health/readiness`，间隔 `5s`，超时 `2s`，`DeregisterCriticalServiceAfter=5m` |

- `Meta` 变更（生命周期切换、配置/规则版本更新）以 2 秒合并节流重新注册同一 `Service ID`。
- 节点进入 `DRAINING` 时，`readiness` 返回 `DOWN`（Consul Check 变更为 `critical`，触发外部负载摘流），但服务条目仍保留在 Consul Catalog 中，直至进程退出时主动反注册。
- Consul 异常时注册线程后台指数退避重试（上限 30s），不阻塞业务进程启动与运行。

### 4.3 节点生命周期状态机

`NodeLifecycleStateEnum`：`STARTING(1)`、`SERVING(2)`、`DRAINING(3)`、`PAUSED(4)`、`STOPPING(5)`。

```mermaid
stateDiagram-v2
    [*] --> STARTING
    STARTING --> SERVING: 应用就绪且 readiness UP
    SERVING --> DRAINING: SIGTERM 或 ops drain 命令
    SERVING --> PAUSED: ops pause 命令 (仅队列消费模块)
    PAUSED --> SERVING: ops resume 命令
    PAUSED --> DRAINING: SIGTERM 或 ops drain 命令
    DRAINING --> SERVING: ops cancel-drain (仅限 ops 触发的排空)
    DRAINING --> STOPPING: 存量排空归零或到达 deadline
    STOPPING --> [*]
```

---

## 五、签名控制通道与 Agent 端点

### 5.1 端口隔离

- `ops-agent` 所有控制器挂载于 Spring Boot `@ManagementContextConfiguration` 独立管理上下文，固定前缀 `/ops/**`，只监听内网 `management.server.port`（`19079–19086`），不在公网业务端口（`18079`、`5147`、`5148`）暴露。
- K8s NetworkPolicy 与主机防火墙限制 `19079–19086` 的 `/ops/**` 仅允许 `ops-center` 访问，`/actuator/prometheus` 仅允许 Prometheus 抓取。

### 5.2 HMAC-SHA256 签名契约

| 请求头 | 含义 |
| --- | --- |
| `X-Ops-Key-Id` | 签名所用密钥槽位：`current` 或 `previous` |
| `X-Ops-Timestamp` | Unix 毫秒时间戳 |
| `X-Ops-Nonce` | 128 位随机字节，Base64URL 无填充编码 |
| `X-Ops-Command-Id` | 写请求必填（ULID），只读请求为空串 |
| `X-Ops-Operator` | 操作人用户名（用于节点日志追踪，不作为授权依据） |
| `X-Ops-Signature` | `Base64URL(HMAC-SHA256(secret, canonicalString))` |

规范签名串：

```text
METHOD + "\n" +
PATH + "\n" +
CANONICAL_SORTED_QUERY + "\n" +
LOWER_HEX(SHA256(RAW_BODY)) + "\n" +
TIMESTAMP + "\n" +
NONCE + "\n" +
COMMAND_ID + "\n" +
TARGET_NODE_ID
```

验签不变量：

1. 时钟偏移校验：`|now - timestamp| <= 30_000ms`，超限拒绝并返回 `OPS_SIGNATURE_EXPIRED(1402)`。
2. 目标绑定：`TARGET_NODE_ID` 必须严格等于当前进程 `nodeId`，不匹配返回 `OPS_TARGET_MISMATCH(1404)`，阻断跨节点重放。
3. 防重放：写请求执行 Redis `SET ops:nonce:{nodeId}:{nonce} 1 NX EX 60`，已存在返回 `OPS_REPLAY(1403)`；Redis 短暂不可用时，只读 `GET` 凭本地 `BoundedLocalCache` 去重放行，写请求 fail-closed 拒绝。
4. 常数时间摘要比对（`MessageDigest.isEqual`），支持 `CHEESEIM_OPS_AGENT_SECRET` 与 `CHEESEIM_OPS_AGENT_PREVIOUS_SECRET` 双密钥平滑轮换。
5. 幂等缓存：节点内使用 `BoundedLocalCache` 保存最近 1024 条 `commandId -> OpsCommandResponse`（TTL 1h），网络超时重试返回首次执行结果。

### 5.3 `ops-agent` 端点清单

| 方法 | 路径 | 对应能力点 | 幂等 | 职责 |
| --- | --- | --- | --- | --- |
| `GET` | `/ops/node` | `node.view` | — | 返回节点身份、生命周期、已生效配置与规则版本、密钥指纹 |
| `GET` | `/ops/lifecycle` | `node.view` | — | 返回当前生命周期状态、剩余连接数、在途批次与 writer 积压深度 |
| `POST` | `/ops/lifecycle/drain` | `node.drain` | 是 | 启动进程排空（入参：`deadlineSeconds`、`maxRateHint`、`reason`） |
| `POST` | `/ops/lifecycle/cancel-drain` | `node.drain` | 是 | 取消由控制台触发的排空，恢复 `SERVING` 与 `readiness=UP` |
| `GET` | `/ops/queue/listeners` | `queue.view` | — | 列出本进程 `@QueueListener` 容器运行状态与分区分配 |
| `POST` | `/ops/queue/listeners/{id}/pause` | `queue.pause` | 是 | 暂停指定 listener 拉取，保持消费组成员心跳 |
| `POST` | `/ops/queue/listeners/{id}/resume` | `queue.pause` | 是 | 恢复指定 listener 拉取 |
| `GET` | `/ops/runtime-config` | `runtime.view` | — | 返回当前生效快照、最近拒绝版本号与校验错误 |
| `POST` | `/ops/runtime-config/validate` | `runtime.publish` | — | 对候选配置快照执行节点本地预校验（dry-run） |
| `GET` | `/ops/diagnostics/{subject}` | `diag.view` | — | 执行本节点 `DiagnosticsProvider`（`user` / `conversation` / `message`） |
| `POST` | `/ops/kickoff` | `user.kick` | 是 | 仅 `postoffice` 实现，触发本地连接定向踢线 |
| `POST` | `/ops/log-level` | `runtime.log` | 是 | 临时调整指定 logger 级别，携带强制 `ttlSeconds`（≤ 3600s）到期自动回滚 |

---

## 六、节点下线与渐进排空设计

### 6.1 `postoffice` 长连接网关排空

#### 6.1.1 线协议扩展（`message_protocol.proto`）

- `CommandType` 新增：`SERVER_GOAWAY(38, "服务端排空通知")`。
- `GoawayReasonEnum`（`common-api/enums`）：`NODE_DRAINING(1, "节点下线排空")`、`LANE_REBALANCE(2, "灰度泳道迁移")`、`LOAD_REBALANCE(3, "连接负载再均衡")`。

```protobuf
// 服务端平滑迁移通知：客户端在随机延迟窗口内主动断开并重连至健康网关，保持登录会话与本地状态。
message ProtoServerGoawayNotify {
  int32 reason = 1;
  int64 reconnect_delay_min_ms = 2;
  int64 reconnect_delay_max_ms = 3;
  repeated string endpoint_hints = 4;
  int64 deadline_at = 5;
}

message ProtoServerEnvelope {
  int32 command = 1;
  string request_id = 2;
  oneof payload {
    ProtoConnectResponse connect = 9;
    ProtoAuthResponse auth = 10;
    ProtoHeartbeatResponse heartbeat = 11;
    ProtoChatSendAck chat_send_ack = 12;
    ProtoMessage chat_message = 13;
    ProtoErrorResponse error = 14;
    ProtoChatReadNotify chat_read_notify = 15;
    ProtoChatRevokeNotify chat_revoke_notify = 16;
    ProtoForceLogoutNotify force_logout = 17;
    ProtoChatTypingNotify chat_typing_notify = 18;
    ProtoChatDeliveryNotify chat_delivery_notify = 19;
    ProtoServerGoawayNotify server_goaway = 20;
  }
}
```

#### 6.1.2 五端行为契约

| 维度 | 强制语义 |
| --- | --- |
| 延迟抖动 | 客户端在 `[reconnect_delay_min_ms, reconnect_delay_max_ms]` 均匀随机采样等待时间，且不晚于 `deadline_at - 2000ms` |
| 等待期收发 | 等待期内连接保持可读可写，下行投递照常接收确认；主动切换前未收到 `CHAT_SEND_ACK` 的在途消息按既有幂等重发机制处理 |
| 目标地址选择 | 若 `endpoint_hints` 非空，随机挑选与当前传输协议匹配的端点建连，失败回退至入口发现接口或默认配置地址 |
| 会话保持 | 不清理本地 Token、持久化状态与会话列表（区别于 `FORCE_LOGOUT`）；重连成功后走既有增量水位补齐 |
| 退避豁免 | 因 `SERVER_GOAWAY` 发起的首次重连重置退避计数器为 0，不叠加 `RECONNECT_BASE_MS` 指数退避 |
| 幂等去重 | 已处于排空迁移倒计时期间再次收到 `SERVER_GOAWAY` 直接忽略 |

涉及客户端改造点：Go SDK（`transport/tcpim`、`client`）、TS SDK（`protoCodec.ts`、`wsClient.ts`）、CheeseBox（状态栏迁移提示）、CheeseDesk（Go Core + `ipc_v1.md` 新增 `connection.migrating` 事件）、CheeseWeb（`webStore` 连接态扩展）。

#### 6.1.3 接入摘流与内网直推分离不变量

排空期间严格分离**公网客户端新连接准入**与**内网存量连接直推（`:5149`）**：

1. **立即切断新连接准入**：`LifecycleController` 切入 `DRAINING` 后，将 Actuator `readiness` 置为 `DOWN`，`TcpServer` / `WsServer` 拒绝新连接 `AUTH`，并从公网接入端点表 `gateway:public:node:{nodeId}` 移除。
2. **保持内网直推直至连接归零**：Redis 中的 `gateway:push:node:{nodeId}`（`:5149` `GatewayPushServer` 心跳）在 `DRAINING` 期间继续续期，尚未到达随机切换时刻的存量客户端仍正常接收 `postman` 投递的消息与踢线指令，保障排空窗口零丢消息。
3. **分批下发速率计算**：
   每 `200ms` tick 扫描 `LocalConnectionRegistry` 中尚未通知的连接，速率为：
   `rate = clamp(ceil(activeConnections / (deadlineSeconds - safetySeconds - maxClientDelaySeconds)), 200, maxDrainRate)`
   默认参数：`deadlineSeconds = 90`、`safetySeconds = 25`、`maxClientDelaySeconds = 20`、`maxDrainRate = 3000 conn/s`。单节点 10 万满载连接下理论下发速率约 `2223 conn/s`，在 45s 内发完通知、65s 内完成客户端主动重连，剩余 25s 为安全余量。
4. **准入容量保护**：通过 `ops-center` 手动排空节点前，控制面校验同集群其余 `SERVING` 态 `postoffice` 节点的剩余连接容量（≥ 待迁移连接数 × 1.2）以及剩余节点 `auth-rate-limit-per-second` 总和（≥ 本次排空峰值重连速率 × 2），不满足时阻断操作。
5. **收尾关闭**：活跃连接归零或到达 `deadline` 时，状态切为 `STOPPING`，注销 `gateway:push:node:{nodeId}`，关闭剩余底层 Channel 与 Netty EventLoop。

Helm 与生命周期超时对齐：`postoffice` 的 `preStopSeconds` 设为 `5`（覆盖 K8s Endpoint 摘除传播延迟），`spring.lifecycle.timeout-per-shutdown-phase=110s`，`terminationGracePeriodSeconds=125`。

#### 6.1.4 客户端网关入口发现接口

针对无统一 L4/L7 负载均衡的裸机或多入口部署，`postdesk` 新增 `GET /api/im/gateway/endpoints`（校验 IM Token）：

- `postoffice` 可选配置对外接入地址 `CHEESEIM_POSTOFFICE_PUBLIC_TCP_ENDPOINT` / `CHEESEIM_POSTOFFICE_PUBLIC_WS_ENDPOINT`，在 `SERVING` 态写入 Redis `gateway:public:node:{nodeId}`（带 TTL 心跳），进入 `DRAINING` 立即删除。
- `postdesk` 读取当前健康的对外端点集合（若请求用户命中灰度泳道则优先过滤对应 `lane` 节点）返回客户端；当集群使用单一域名 LB 未配置单节点公网地址时返回空列表，客户端直接重连默认 LB 地址。

### 6.2 队列消费服务与无状态服务排空

- **队列消费者控制端口（`QueueListenerControl`）**：在 `common-core` 定义接口，由 `infra-queue` 实现，维护 `listenerId`（取 `@QueueListener.group`：`postmaster-ingress`、`postmaster-history`、`postmaster-group-fanout`、`push-delivery`、`push-offline`）到 `ConcurrentMessageListenerContainer` 的映射，提供 `pause`、`resume` 与状态查询。调用 `pause()` 仅停止下一次 `poll`，不退出 Consumer Group，不触发分区重平衡。
- **消费服务排空顺序（`postmaster` / `postman` / `postbox`）**：`readiness=DOWN` → `pause` 全部 listener → 等待在途消费批次结束 → 触发 `ShardedAsyncBatchWriter` 与 `PostCommitCacheInvalidator` 排空落盘 → 同步提交消费位点 → `STOPPING`。
- **RPC / HTTP 服务排空顺序（`postbook` / `postdepot` / `postdesk`）**：`readiness=DOWN` → Dubbo Provider 反注册并等待 `10s` 消费端刷新窗口 → 等待 Tomcat / Dubbo 在途请求完成 → `STOPPING`。
- **`SmartLifecycle` 顺序**：`LifecycleController` 使用 `phase = Integer.MAX_VALUE - 100`，在 Spring 销毁 Netty Server、Dubbo Protocol、Kafka Container 与 `@PreDestroy` Bean 之前完成排空编排。

---

## 七、声明式运行时配置（RuntimeConfig）

### 7.1 代码侧模型

各服务 `@ConfigurationProperties` 在启动期绑定后保持静态，引入显式声明式热配置模型，未注册的配置项禁止热改：

```java
public record RuntimeConfigSpec<T>(
        String key,
        Class<T> valueType,
        T fallbackValue,
        Predicate<T> validator,
        Set<String> targetModules,
        RuntimeConfigRiskEnum riskLevel) {
}
```

- 业务组件通过构造器注入 `RuntimeValue<T>`，热路径调用 `runtimeValue.get()`（`volatile` 引用读取，无锁）。
- 涉及限流窗口或信号量调整的配置项注册 `runtimeValue.onUpdate(Consumer<T>)` 回调，由 `ops-agent` 单线程配置应用器在校验通过后串行执行更新。
- 启动时 `ops-agent` 将本节点注册的全部 `RuntimeConfigSpec` 元数据上报至 Consul KV `cheeseim/{clusterId}/runtime-schema/{module}`，`ops-center` 动态渲染带类型与范围约束的编辑表单。

### 7.2 版本状态机与下发链路

`RuntimeConfigRiskEnum`：`LOW(1, "低风险直发")`、`MEDIUM(2, "中风险强制单节点试跑")`、`HIGH(3, "高风险双人审批加试跑")`。

1. **不可变版本生成**：每次修改在 PG `ops_runtime_config_version` 生成新递增版本号（保存完整 JSON 快照、与上一版 diff、操作人与审批单 ID）。
2. **单节点金丝雀试跑**：写入 Consul KV `cheeseim/{clusterId}/runtime/{module}/canary/{nodeId}`，目标节点优先应用试跑键值并在 `Meta` 回报 `runtimeConfigVersion={v}-canary`。
3. **全模块发布与回滚**：观察无异常后写入 `cheeseim/{clusterId}/runtime/{module}/current` 并清理 `canary` 键；回滚即将指定历史快照复制生成新递增版本号重新下发（版本号单调递增）。
4. **节点监听与本地兜底**：`ops-agent` 使用 Consul Blocking Query（`wait=55s&index={lastModifyIndex}&stale`）长轮询监听本模块配置路径；校验通过后原子切换内存快照并落盘至 `${CHEESEIM_OPS_AGENT_STATE_DIR}/runtime-{module}.json`。Consul 故障期间重启节点直接加载本地快照文件，不阻塞启动。

### 7.3 首批纳管白名单

| 配置键 | 作用模块 | 类型 | 默认值 | 校验范围 | 风险等级 |
| --- | --- | --- | --- | --- | --- |
| `postoffice.typing.enabled` | `postoffice` | `Boolean` | `true` | — | `LOW` |
| `postoffice.read-receipt.enabled` | `postoffice` | `Boolean` | `true` | — | `LOW` |
| `postoffice.auth.rate-limit-per-second` | `postoffice` | `Integer` | `5000` | `100..50000` | `MEDIUM` |
| `postoffice.auth.rate-limit-burst` | `postoffice` | `Integer` | `5000` | `100..50000` | `MEDIUM` |
| `postoffice.send-permission-cache.ttl-ms` | `postoffice` | `Long` | `15000` | `0..60000` | `MEDIUM` |
| `postoffice.max-inflight-sends-per-conn` | `postoffice` | `Integer` | `16` | `1..256` | `MEDIUM` |
| `postmaster.super-group.nudge.enabled` | `postmaster` | `Boolean` | `true` | — | `LOW` |
| `postdesk.rate-limit.user-requests-per-window` | `postdesk` | `Integer` | `120` | `10..10000` | `MEDIUM` |
| `postdesk.rate-limit.auth-ip-requests-per-window` | `postdesk` | `Integer` | `60000` | `100..1000000` | `MEDIUM` |
| `postbox.provider.{vendor}.enabled` | `postbox` | `Boolean` | `true` | 5 大厂商独立开关 | `MEDIUM` |
| `postbox.provider.{vendor}.max-concurrency` | `postbox` | `Integer` | `24` | `1..128` | `MEDIUM` |
| `ops.trace.users` / `ops.trace.conversations` | 全模块 | `Set<String>` | 空集 | 容量 ≤ 100 | `LOW` |
| `ops.filter.enabled` | `postoffice`, `postmaster` | `Boolean` | `true` | — | `HIGH` |

**禁止热改项**：数据库/Redis/Kafka/对象存储连接地址、Kafka Topic 名称与分区数、`conversation-seq.deployment-mode`、`postoffice.login-lease.enforce`、各类认证密钥与监听端口。

---

## 八、消息过滤引擎

### 8.1 拦截位置

挂载于 `common-core` 的 `MessageSendPipeline`（位于发送幂等检查之后、写入 `INGRESS` 队列之前），同时覆盖：
- 客户端长连接发送入口（`postoffice` `LocalMessageSendService`）；
- 服务端 S2S 代发入口（`postmaster` `MessageSenderImpl`，系统通知消息支持按 `source` 白名单豁免）。

### 8.2 规则模型与匹配语义

- **匹配方式**：`FilterMatchTypeEnum` —— `KEYWORD(1, "关键词 AC 自动机")`、`REGEX(2, "线性时间正则 RE2J")`。采用 Google `re2j` 引擎校验并执行正则，消除回溯正则 ReDoS 阻塞风险。
- **文本归一化**：匹配前在内存单次执行 Unicode NFKC 标准化、全角转半角、大写转小写、剔除零宽控制符（`U+200B..U+200D`、`U+FEFF`）。
- **作用域**：`FilterScopeEnum` —— `GLOBAL(1)`、`CHAT_TYPE(2)`、`GROUP(3)`、`USER(4)`。
- **动作语义**（`FilterActionEnum`）：
  - `BLOCK(1)`：拒绝发送，`ErrorCode` 新增 `MSG_CONTENT_BLOCKED(1011, "消息内容命中限制策略")`，不分配会话 `seq`、不落历史、不缓存发送成功 inbox，客户端收到失败回执。
  - `MARK(2)`：放行发送，并将命中元数据 `{msgId, conversationId, senderId, hitRuleIds, occurredAt}` 非阻塞 `offer` 进本地有界队列（容量 8192），由 `ops-agent` 后台异步批量写入 Redis Stream `ops:filter:marked`（`MAXLEN ~ 100000`），供控制台联动撤回（`MessageMutationService`）或封禁踢线。

### 8.3 大词库分块下发（规避 Consul 512KB 上限）

1. `ops-center` 将启用规则集编译为 JSON 快照并计算 `SHA-256`，按 `256KB` 分片写入 Redis `ops:filter:blob:{version}:{chunkIndex}`（保留最近 5 个版本，TTL 30 天）。
2. 更新 Consul KV 轻量指针 `cheeseim/{clusterId}/filter/pointer` = `{"version": N, "chunks": K, "sha256": "..."}`。
3. `postoffice` 与 `postmaster` 的 `ops-agent` 监听指针变更 → 从 Redis 拉齐分片并校验 `SHA-256` → 后台构建不可变 AC 自动机与 RE2 规则集 → 原子替换 `AtomicReference<CompiledFilterEngine>` 并落本地磁盘备份。构建失败保留旧版引擎运行并上报异常指标。

---

## 九、只读诊断与按需消息轨迹

### 9.1 分布式只读诊断聚合（`DiagnosticsProvider`）

`ops-center` 不读取业务私有表与业务 Redis 键，通过签名调用各服务 `/ops/diagnostics/{subject}` 并发拉取（单节点超时 `1.5s`，总超时 `3s`，部分节点超时返回降级标记）：

| 查询维度 | 扇出策略 | 各服务返回的脱敏诊断事实 |
| --- | --- | --- |
| **单用户（`userId`）** | `postoffice` 全节点扇出；`postbook`、`postbox` 各取 1 健康节点 | `postoffice`：存活物理连接、Redis `OnlineRoute`、`LoginLease`；`postbook`：封禁/安全状态版本、Token 撤销水位；`postbox`：设备推送 Token 掩码、厂商通道、当日配额余量 |
| **单会话（`conversationId`）** | `postmaster`、`postbook`、`postman` 各取 1 健康节点 | `postmaster`：主存储 `conversation_sequence.max_seq`、Redis 当前号段 `CURR/LAST`、`durableSeq`、最近群扩散 `group_fanout_job` 状态；`postbook`：目标用户 `readSeq` / `deliverySeq` / `userMaxSeq` 与免打扰/拉黑关系；`postman`：待补偿控制事件数 |
| **单消息（`msgId`）** | `postmaster`、`postman`、`postbox`、`postdepot` 各取 1 健康节点 | `postmaster`：`im_message_id_mapping` 定位的 `(conversationId, seq)`、撤回 mutation 状态；`postman`：投递去重记录状态；`postbox`：离线推送租约状态；`postdepot`：关联媒体对象与缩略图任务状态 |

全部诊断接口不返回聊天消息正文 payload。

### 9.2 按需消息全链路轨迹（On-Demand Trace）

- 仅当发送方 `userId` 或目标 `conversationId` 命中 RuntimeConfig `ops.trace.users` / `ops.trace.conversations`（硬上限 100 个目标，最长有效期 24h，到期自动清空）时激活。
- 入口命中后在内部事件与 Kafka Record Header 注入 `x-cheeseim-trace: 1` 向后透传，下游无需重复查表判定。
- 10 个采集阶段（`TraceStageEnum`）：`GATEWAY_RECEIVED(1)` → `FILTER_PASSED(2)` → `INGRESS_ENQUEUED(3)` → `SEQ_ALLOCATED(4)` → `HISTORY_PERSISTED(5)` → `DELIVERY_ENQUEUED(6)` → `GROUP_FANOUT_DISPATCHED(7)` → `DIRECT_PUSH_RESULT(8)` → `CLIENT_SOCKET_WRITTEN(9)` → `OFFLINE_PUSH_RESULT(10)`。
- 各阶段调用本地非阻塞 `TraceCollector.record(...)` 入内存有界缓冲，后台每 `200ms` Pipeline 批量 `XADD` 写入 `ops:trace:msg:{msgId}`（`MAXLEN 200`，`EXPIRE 86400`）；未命中消息零内存分配、零 Redis 请求。

---

## 十、积压观测与 DLT 死信治理

### 10.1 全链路积压同屏诊断

- **Kafka 队列层**：`ops-center` 通过 PG Advisory Lock 选出单实例采样器，复用单例 `KafkaAdminClient` 每 `15s` 采集 5 个主 Topic 与 5 个 `.DLT` 的分分区 Consumer Lag，并通过位移时间戳查询计算最老未消费消息滞留时长（Time Lag），写入 `ops_backlog_snapshot`。
- **JVM 进程内队列层**：查询 Prometheus 聚合 `cheeseim_gateway_business_executor_queue`、`cheeseim_writer_backlog_depth`、`cheeseim_writer_backlog_oldest_age_milliseconds`、`cheeseim_cache_invalidation_backlog_depth` 与 `postbox` 厂商舱壁并发饱和度。当 `writer_backlog_oldest_age_milliseconds > 5000` 时，控制台在对应节点的重启/下线操作上弹出 RPO 丢数据风险阻断提示。

### 10.2 DLT 受控处置与有界批量重放

- 抽离 `ops-kernel` 复用既有安全契约（见 [DLT_RUNBOOK.md](../../../docs/DLT_RUNBOOK.md)）：独立 `assign + seek` 分页查询不加入消费组、不提交 offset；默认列表仅展示 `offset`、时间、key 指纹、`sha256 checksum` 与截断异常栈，不输出 payload。
- **受控明文检视**：仅 `ADMIN` 角色可执行单条 payload 解码预览（能力点 `dlt.payload.view`），需通过 TOTP Step-up 验证并填写工单原因，每次查看落 `ops_audit_log`。
- **有界批量重放任务（`ops_redrive_job`）**：
  - 需双人审批通过后启动；同一 `(topic, partition)` 同一时刻最多运行 1 个任务（数据库部分唯一索引硬约束）。
  - 单任务条数上限 `1000` 条，发送速率上限 `50 msg/s`，底层逐条调用 `ops-kernel` 单条重放接口，每条均校验 `checksum`、重置新 `CreateTime` 并写入 `im_dlt_redrive_audit`。
  - **自动熔断**：连续失败达 `5` 条立即切为 `ABORTED` 并告警，禁止无界全分区重放。

---

## 十一、灰度泳道、发布会话与兼容门禁

### 11.1 灰度泳道（不依赖 K8s）

- 节点启动时若 `CHEESEIM_RELEASE_LANE` 非 `base`（如 `canary`），自动将 `dubbo.provider.tag` 设为对应泳道名。
- `postdesk` 与 `postoffice` 根据 RuntimeConfig 下发的灰度用户白名单或哈希比例（`hash(userId) % 100 < percent`）判定请求所属泳道：
  - Dubbo 调用写入 `RpcContext` `dubbo.tag` 隐式透传，且配置 `force.tag=false`（下游某服务无灰度实例时自动回退至 `base` 基线实例）；
  - 长连接客户端鉴权时若命中 `canary` 但当前连在 `base` 网关（且集群存在健康 `canary` 网关），下发 `SERVER_GOAWAY(LANE_REBALANCE)` 并在 `endpoint_hints` 填入灰度网关地址完成迁入；
  - Kafka 消息头附带 `x-cheeseim-lane` 仅供指标与轨迹染色，不为灰度拆分主业务 Topic，保障单会话分区严格有序。

### 11.2 发布会话与自动指标门禁

`ops_release_session` 支持裸机与 K8s 两种推进方式：
- **通用模式（无 K8s）**：按批次列出待升级节点 → 对本批节点执行 `drain` → 等待外部部署工具拉起新版本镜像并注册新 `gitSha` → 进入 `300s` 观察窗口自动执行 PromQL 门禁检查 → 全部通过才解锁下一批，任一指标违例自动切 `HALTED` 并告警。
- **K8s 增强模式**：由可选 K8s 适配器自动执行 `StatefulSet` `partition` 递减或 `Deployment` 镜像批次推进。
- **默认门禁指标**：`*.DLT` 5 分钟增量为 `0`、`ingress` 批失败率 `< 0.5%`、网关直推失败率 `< 1%`、离线推送失败率 `< 3%`、`writer_backlog_oldest_age_milliseconds < 5000`。

### 11.3 滚动升级兼容性 CI 门禁

在 `server/build.gradle` 的 `check` 阶段补齐三项自动化兼容校验：
1. **Kafka 事件序列化前后向兼容**：`common-api` 维护 5 个主 Topic 事件的 JSON fixture 样本，单测强制校验新代码可反序列化历史样本，且全局队列 `ObjectMapper` 禁用 `FAIL_ON_UNKNOWN_PROPERTIES`。
2. **Protobuf 演进校验**：校验 `message_protocol.proto` 不修改既有字段编号与类型，删除字段必须声明 `reserved`。
3. **DDL 扩展-收缩约束**：数据库变更脚本归口 `distro/postgres/migrations/`，CI 静态扫描拦截同一版本内直接 `DROP COLUMN` / `RENAME COLUMN` 的破坏性语句。

---

## 十二、前端内聚与第三方 UI 同源代理

### 12.1 目录结构与构建隔离

前端代码直接置于 `server/runtime/ops-center/frontend/`：

```text
server/runtime/ops-center/
├── build.gradle
├── frontend/                     # React 19 + TypeScript + Vite + Tailwind 4
│   ├── package.json
│   ├── tsconfig.json
│   ├── vite.config.ts
│   ├── index.html
│   └── src/
└── src/
    ├── main/java/com/cheeseocean/im/ops/center/
    └── main/resources/
        └── application-ops-center.yml
```

构建与运行边界：

1. **Java 日常构建零 Node 依赖**：执行 `./gradlew compileJava` 或 `./gradlew :ops-center:test` 时，Gradle 不触发 `npm`，`verifyCodeConventions` 仅扫描 `src/main/java`。
2. **静态产物同源打包**：前端执行 `npm --prefix server/runtime/ops-center/frontend run build` 输出至 `frontend/dist`；`:ops-center:processResources` 在检测到 `frontend/dist` 存在（或启用 `-PrequireFrontend=true` 发布门禁）时将其打入 Jar 包 `BOOT-INF/classes/static/`。
3. **同源单端口托管**：Spring MVC 为 `/ops-api/v1/**` 与 `/embed/**` 之外的前端路由统一回退返回 `static/index.html`；前后端同源运行于 `18090` 端口，无需 CORS，Session Cookie `SameSite=Strict` 原生生效。
4. **本地联调**：前端开发运行 `npm run dev`（端口 `5180`），`vite.config.ts` 将 `/ops-api` 与 `/embed` 代理至本地 `http://localhost:18090`。
5. **UI 令牌复用**：按需以本地文件依赖 `"@cheeseim/ui": "file:../../../../apps/shared/cheese-ui"` 复用设计令牌与基础组件，不侵入 `apps/` 下的客户端工作区。

### 12.2 第三方运维 UI 同源反向代理嵌入

`ops-center` 内置受 RBAC 会话保护的异步反向代理（支持 HTTP 与 WebSocket 升级）：

| 嵌入系统 | 代理前缀 | 鉴权注入与权限收口 |
| --- | --- | --- |
| **Grafana** | `/embed/grafana/**` | Grafana 开启 `auth.proxy` 并设 `root_url = %(protocol)s://%(domain)s/embed/grafana/`；`ops-center` 校验会话后注入 `X-WEBAUTH-USER` 与角色映射头（`VIEWER -> Viewer`、`OPERATOR -> Editor`、`ADMIN -> Admin`） |
| **Kafka UI** | `/embed/kafka/**` | 上游仅监听运维内网并设为全局只读模式；消费暂停与 DLT 重放统一经 `ops-center` 审批审计流执行 |
| **Consul UI** | `/embed/consul/**` | `ops-center` 代填只读 Consul ACL Token（`CHEESEIM_OPS_CONSUL_UI_TOKEN`），屏蔽手工改写 KV 入口 |

代理层剥离上游 `X-Frame-Options` 并统一设置 `Content-Security-Policy: frame-ancestors 'self'`。

---

## 十三、账号、TOTP、RBAC 与凭据隔离

### 13.1 本地账号与强制 TOTP

- **密码存储**：Argon2id（`memory=64MB, iterations=3, parallelism=1`），口令长度 ≥ 12 位。连续输错 5 次锁定账号 15 分钟并记审计。
- **冷启动管理员**：仅当 `ops_operator` 表为空时，读取环境变量 `CHEESEIM_OPS_BOOTSTRAP_ADMIN` 与 `CHEESEIM_OPS_BOOTSTRAP_PASSWORD` 初始化首个 `ADMIN` 账号（状态 `MUST_SETUP_TOTP`）；首次登录必须完成改密与 TOTP 绑定后方可调用业务运维 API。
- **TOTP（RFC 6238）**：160 位随机密钥经 `CHEESEIM_OPS_KEK`（AES-256-GCM）加密落库；步长 `30s`，容忍 `±1` 步窗口，在 `ops_operator.last_totp_step` 记录最近一次成功步长号，阻断同一窗口内验证码重放；绑定时生成 10 个一次性恢复码（Argon2id 哈希存储）。
- **会话与 Step-up**：登录成功签发 256 位随机不透明会话令牌写入 `HttpOnly; Secure; SameSite=Strict` Cookie，服务端存 SHA-256 摘要（空闲超时 30 分钟，绝对超时 12 小时），写接口强制校验绑定会话的 `X-Ops-CSRF` 头。高风险操作（`HIGH` 配置发布、批量 DLT 重放、查看 DLT payload、重置他人 TOTP）要求 `step_up_at` 在最近 5 分钟内。

### 13.2 角色与双人复核矩阵

`OpsRoleEnum`：`VIEWER(1, "只读观察员")`、`OPERATOR(2, "值班运维")`、`ADMIN(3, "运维管理员")`。

| 能力标识 | `VIEWER` | `OPERATOR` | `ADMIN` | 默认双人审批 |
| --- | --- | --- | --- | --- |
| `node.view` / `queue.view` / `runtime.view` / `diag.view` / `audit.view` / `embed.grafana` | 允许 | 允许 | 允许 | 否 |
| `embed.kafka` / `embed.consul` | 禁止 | 允许 | 允许 | 否 |
| `node.drain` / `queue.pause` / `runtime.log` | 禁止 | 允许 | 允许 | 否 |
| `runtime.publish`（`LOW` / `MEDIUM`） / `filter.publish` | 禁止 | 允许 | 允许 | 否 |
| `runtime.publish`（`HIGH`） | 禁止 | 可发起 | 可发起 / 可审批 | 是（发起人与审批人互斥） |
| `dlt.redrive.single` | 禁止 | 允许 | 允许 | 否 |
| `dlt.redrive.batch` | 禁止 | 可发起 | 可发起 / 可审批 | 是（发起人与审批人互斥） |
| `dlt.payload.view` | 禁止 | 禁止 | 允许（强制 Step-up） | 否（逐次强审计） |
| `user.kick` / `user.ban` / `release.advance` | 禁止 | 允许 | 允许 | 可按策略表开启 |
| `operator.manage` / `approval.policy` | 禁止 | 禁止 | 允许（强制 Step-up） | 否 |

### 13.3 最小权限凭据边界

- **PostgreSQL**：`ops-center` 使用专用数据库账号，仅授予 `cheeseim_ops` schema 读写权限及业务库 `im_dlt_redrive_audit` 表读写权限，无业务表写权限。
- **Redis ACL**：仅授予 `~ops:*` 键前缀读写权限，无核心业务状态键权限。
- **Kafka ACL**：仅授予 `*.DLT` 读取、5 个管理主 Topic 重放写入与 Consumer Group Describe 权限。
- **业务密钥零接触**：`ops-center` 不持有 `CHEESEIM_TOKEN_SECRET`、`CHEESEIM_SERVER_API_SECRET` 与 `CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET`；密钥轮换一致性检查仅对比各节点 `ops-agent` 上报的密钥 `SHA-256` 截断指纹（前 8 十六进制字符）。

---

## 十四、PostgreSQL 运维库表结构（`distro/postgres/schema-ops.sql`）

```sql
CREATE SCHEMA IF NOT EXISTS cheeseim_ops;

CREATE TABLE cheeseim_ops.ops_operator (
    id               BIGSERIAL PRIMARY KEY,
    username         VARCHAR(64)  NOT NULL UNIQUE,
    password_hash    VARCHAR(255) NOT NULL,
    totp_secret_enc  BYTEA,
    last_totp_step   BIGINT,
    recovery_hashes  JSONB        NOT NULL DEFAULT '[]',
    role             SMALLINT     NOT NULL,
    status           SMALLINT     NOT NULL,
    failed_attempts  INT          NOT NULL DEFAULT 0,
    locked_until     TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE cheeseim_ops.ops_session (
    token_sha256     BYTEA PRIMARY KEY,
    operator_id      BIGINT       NOT NULL REFERENCES cheeseim_ops.ops_operator(id),
    csrf_token       VARCHAR(64)  NOT NULL,
    client_ip        INET,
    user_agent       VARCHAR(512),
    step_up_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    last_active_at   TIMESTAMPTZ  NOT NULL,
    expires_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_ops_session_expires ON cheeseim_ops.ops_session (expires_at);

CREATE TABLE cheeseim_ops.ops_approval_policy (
    capability       VARCHAR(64) PRIMARY KEY,
    required         BOOLEAN     NOT NULL,
    approver_role    SMALLINT    NOT NULL,
    ttl_seconds      INT         NOT NULL DEFAULT 1800
);

CREATE TABLE cheeseim_ops.ops_approval (
    id               BIGSERIAL PRIMARY KEY,
    cluster_id       VARCHAR(64)  NOT NULL,
    capability       VARCHAR(64)  NOT NULL,
    requester_id     BIGINT       NOT NULL REFERENCES cheeseim_ops.ops_operator(id),
    approver_id      BIGINT       REFERENCES cheeseim_ops.ops_operator(id),
    params_sha256    VARCHAR(64)  NOT NULL,
    params_payload   JSONB        NOT NULL,
    reason           TEXT         NOT NULL,
    status           SMALLINT     NOT NULL,
    expires_at       TIMESTAMPTZ  NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    decided_at       TIMESTAMPTZ,
    CONSTRAINT chk_ops_approval_distinct_actor CHECK (approver_id IS NULL OR approver_id <> requester_id)
);

CREATE TABLE cheeseim_ops.ops_audit_log (
    id               BIGSERIAL PRIMARY KEY,
    cluster_id       VARCHAR(64)  NOT NULL,
    operator_id      BIGINT,
    capability       VARCHAR(64)  NOT NULL,
    target_type      VARCHAR(32)  NOT NULL,
    target_id        VARCHAR(256) NOT NULL,
    params_sha256    VARCHAR(64)  NOT NULL,
    params_summary   JSONB        NOT NULL,
    result           SMALLINT     NOT NULL,
    error_code       INT,
    command_id       VARCHAR(32),
    approval_id      BIGINT,
    reason           TEXT,
    client_ip        INET,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_ops_audit_time   ON cheeseim_ops.ops_audit_log (cluster_id, created_at DESC);
CREATE INDEX idx_ops_audit_target ON cheeseim_ops.ops_audit_log (target_type, target_id, created_at DESC);

CREATE TABLE cheeseim_ops.ops_command (
    command_id       VARCHAR(32) PRIMARY KEY,
    cluster_id       VARCHAR(64)  NOT NULL,
    node_id          VARCHAR(128) NOT NULL,
    module           VARCHAR(32)  NOT NULL,
    capability       VARCHAR(64)  NOT NULL,
    request_payload  JSONB        NOT NULL,
    status           SMALLINT     NOT NULL,
    response_payload JSONB,
    operator_id      BIGINT       NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ
);
CREATE INDEX idx_ops_command_node ON cheeseim_ops.ops_command (cluster_id, node_id, created_at DESC);

CREATE TABLE cheeseim_ops.ops_runtime_config_version (
    cluster_id       VARCHAR(64)  NOT NULL,
    module           VARCHAR(32)  NOT NULL,
    version          BIGINT       NOT NULL,
    snapshot         JSONB        NOT NULL,
    diff             JSONB        NOT NULL,
    status           SMALLINT     NOT NULL,
    canary_node_id   VARCHAR(128),
    author_id        BIGINT       NOT NULL,
    approval_id      BIGINT,
    reason           TEXT         NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at     TIMESTAMPTZ,
    PRIMARY KEY (cluster_id, module, version)
);

CREATE TABLE cheeseim_ops.ops_filter_rule (
    rule_id          VARCHAR(32) PRIMARY KEY,
    match_type       SMALLINT     NOT NULL,
    pattern          TEXT         NOT NULL,
    action           SMALLINT     NOT NULL,
    scope            SMALLINT     NOT NULL,
    scope_value      VARCHAR(128),
    content_types    INT[]        NOT NULL,
    enabled          BOOLEAN      NOT NULL DEFAULT true,
    updated_by       BIGINT       NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE cheeseim_ops.ops_filter_rule_set (
    cluster_id       VARCHAR(64)  NOT NULL,
    version          BIGINT       NOT NULL,
    rule_count       INT          NOT NULL,
    sha256           VARCHAR(64)  NOT NULL,
    chunk_count      INT          NOT NULL,
    status           SMALLINT     NOT NULL,
    author_id        BIGINT       NOT NULL,
    reason           TEXT         NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (cluster_id, version)
);

CREATE TABLE cheeseim_ops.ops_redrive_job (
    id                   BIGSERIAL PRIMARY KEY,
    cluster_id           VARCHAR(64)  NOT NULL,
    source_topic         VARCHAR(64)  NOT NULL,
    dlt_partition        INT          NOT NULL,
    selection            JSONB        NOT NULL,
    total_records        INT          NOT NULL CHECK (total_records BETWEEN 1 AND 1000),
    succeeded_records    INT          NOT NULL DEFAULT 0,
    failed_records       INT          NOT NULL DEFAULT 0,
    consecutive_failures INT          NOT NULL DEFAULT 0,
    rate_per_second      INT          NOT NULL CHECK (rate_per_second BETWEEN 1 AND 50),
    status               SMALLINT     NOT NULL,
    approval_id          BIGINT       NOT NULL,
    created_by           BIGINT       NOT NULL,
    reason               TEXT         NOT NULL,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uk_ops_redrive_active_partition
    ON cheeseim_ops.ops_redrive_job (cluster_id, source_topic, dlt_partition)
    WHERE status IN (2, 3);

CREATE TABLE cheeseim_ops.ops_release_session (
    id               BIGSERIAL PRIMARY KEY,
    cluster_id       VARCHAR(64)  NOT NULL,
    module           VARCHAR(32)  NOT NULL,
    target_version   VARCHAR(64)  NOT NULL,
    plan             JSONB        NOT NULL,
    gates            JSONB        NOT NULL,
    status           SMALLINT     NOT NULL,
    current_batch    INT          NOT NULL DEFAULT 0,
    created_by       BIGINT       NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE cheeseim_ops.ops_release_batch (
    session_id       BIGINT       NOT NULL REFERENCES cheeseim_ops.ops_release_session(id),
    batch_no         INT          NOT NULL,
    node_ids         TEXT[]       NOT NULL,
    status           SMALLINT     NOT NULL,
    gate_results     JSONB,
    started_at       TIMESTAMPTZ,
    observed_at      TIMESTAMPTZ,
    PRIMARY KEY (session_id, batch_no)
);

CREATE TABLE cheeseim_ops.ops_backlog_snapshot (
    cluster_id       VARCHAR(64)  NOT NULL,
    consumer_group   VARCHAR(128) NOT NULL,
    topic            VARCHAR(64)  NOT NULL,
    partition_no     INT          NOT NULL,
    lag              BIGINT       NOT NULL,
    time_lag_ms      BIGINT,
    sampled_at       TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (cluster_id, consumer_group, topic, partition_no)
);
```

---

## 十五、控制台模块与 REST API 契约（`/ops-api/v1`）

| 控制台一级视图 | 核心后端端点 | 说明 |
| --- | --- | --- |
| 认证与会话 | `POST /auth/login`、`POST /auth/totp`、`POST /auth/totp/setup`、`POST /auth/step-up`、`POST /auth/logout`、`GET /auth/me` | 两步登录与高危 Step-up |
| 全局总览 | `GET /overview` | 聚合 7 服务实例健康比、版本分布、密钥指纹一致性、总连接数、核心告警与最大积压 |
| 节点与生命周期 | `GET /nodes`、`GET /nodes/{nodeId}`、`POST /nodes/{nodeId}/drain`、`POST /nodes/{nodeId}/cancel-drain`、`POST /nodes/{nodeId}/log-level` | 容量前置检查、排空进度条、临时日志调级 |
| 队列与积压 | `GET /queues/lag`、`GET /queues/listeners`、`POST /queues/listeners/{id}/{pause\|resume}` | Kafka Lag/Time Lag + JVM 内部 writer `oldest_age` 同屏展示 |
| 死信队列（DLT） | `GET /dlt/{topic}/partitions/{p}`、`POST /dlt/{topic}/partitions/{p}/offsets/{o}/inspect-payload`、`POST /dlt/redrive`、`POST /dlt/redrive-jobs`、`POST /dlt/redrive-jobs/{id}/{pause\|resume\|abort}` | 单条重放、受审批量重放任务与明文审计预览 |
| 运行时配置 | `GET /runtime-config/schemas`、`GET /runtime-config/{module}/versions`、`POST /runtime-config/{module}/versions`、`POST .../versions/{v}/{canary\|publish\|rollback}`、`GET /runtime-config/{module}/convergence` | Schema 动态表单、JSON Diff、单节点试跑与全节点收敛追踪 |
| 消息过滤与风控 | `GET/POST/PUT /filters/rules`、`POST /filters/rule-sets`、`POST /filters/rule-sets/{v}/publish`、`GET /filters/marked` | 词库/RE2 校验、分块快照发布、命中 `MARK` 流处置（联动撤回/封禁） |
| 诊断与消息轨迹 | `GET /diagnose/users/{userId}`、`GET /diagnose/conversations/{convId}`、`GET /diagnose/messages/{msgId}`、`GET /traces/{msgId}` | 跨 6 服务并发只读聚合与 10 阶段耗时瀑布图 |
| 发布与灰度 | `POST /releases`、`GET /releases/{id}`、`POST /releases/{id}/{start\|advance\|abort}` | 泳道比例配置、批次排空编排与 PromQL 门禁校验 |
| 审批、账号与审计 | `GET /approvals`、`POST /approvals/{id}/{approve\|reject}`、`GET /audit`、`GET/POST/PUT /operators` | 四眼审批台、审计检索导出与本地账号生命周期 |

---

## 十六、可观测性扩展与告警规则补齐

新增运维 Micrometer 指标：
- `cheeseim_ops_command_total{capability, module, result}` / `cheeseim_ops_command_latency_seconds`
- `cheeseim_ops_drain_remaining_connections` / `cheeseim_ops_drain_duration_seconds`
- `cheeseim_ops_runtime_config_converged_ratio{module}`
- `cheeseim_filter_evaluate_total{result}` / `cheeseim_filter_evaluate_latency_seconds`
- `cheeseim_ops_trace_dropped_total` / `cheeseim_ops_mark_dropped_total`

在 `distro/helm/cheeseim/templates/monitoring.yaml` 补齐生产告警规则：
1. `CheeseImKafkaTimeLagHigh`：任一主 Topic 消费组 `time_lag_ms > 60_000` 持续 5 分钟。
2. `CheeseImDltRecordCreated`：任一 `*.DLT` 分区 5 分钟内新增位点 `> 0` 立即告警。
3. `CheeseImDirectPushErrorHigh`：`cheeseim_gateway_direct_push_total{result=~"failed|rejected"}` 占比 `> 1%` 持续 5 分钟。
4. `CheeseImGatewayUnexpectedDrop`：单节点 `lifecycleState != DRAINING` 时，`cheeseim_gateway_connections{state="total"}` 1 分钟内突降 `> 30%`。
5. `CheeseImOfflinePushVendorDegraded`：单厂商推送失败率 `> 5%` 持续 10 分钟。
6. `CheeseImRuntimeConfigDiverged`：配置发布后超过 3 分钟仍有在线节点版本未收敛。

---

## 十七、端口与环境变量清单

- **端口分配**：`ops-center` 使用业务 HTTP 端口 `18090`（仅对运维网/VPN/堡垒机开放）、管理端口 `19090`（不开放 Dubbo Server 端口）。
- **环境变量**：
  - `ops-center`：`CHEESEIM_OPS_POSTGRES_URL` / `_USERNAME` / `_PASSWORD`、`CHEESEIM_OPS_KEK`、`CHEESEIM_OPS_AGENT_SECRET` / `_PREVIOUS_SECRET`、`CHEESEIM_OPS_BOOTSTRAP_ADMIN` / `_PASSWORD`、`CHEESEIM_OPS_PROMETHEUS_URL`、`CHEESEIM_OPS_GRAFANA_URL`、`CHEESEIM_OPS_KAFKA_UI_URL`、`CHEESEIM_OPS_CONSUL_UI_TOKEN`、`CHEESEIM_OPS_K8S_ENABLED`。
  - 7 个业务节点新增：`CHEESEIM_NODE_ID`、`CHEESEIM_CLUSTER_ID`、`CHEESEIM_RELEASE_LANE`、`CHEESEIM_OPS_AGENT_SECRET` / `_PREVIOUS_SECRET`、`CHEESEIM_OPS_AGENT_ADVERTISE_HOST`、`CHEESEIM_OPS_AGENT_STATE_DIR`、`CHEESEIM_POSTOFFICE_PUBLIC_TCP_ENDPOINT` / `_WS_ENDPOINT`。
  - 集群 `profiles/cluster.yml` 中 `CHEESEIM_OPS_AGENT_SECRET` 不提供默认值，缺失时启动失败。

---

## 十八、分阶段实施路线与验收标准

| 阶段 | 交付范围 | 验收硬指标 |
| --- | --- | --- |
| **P0 底座与控制台外壳** | `NodeIdentityProvider` 下沉；`ops-api` / `ops-agent` 模块与 Consul `cheeseim-node` 注册；HMAC 签名控制通道；`ops-center`（含 `frontend/` 外壳、本地账号 + TOTP + RBAC + 审计表 + Grafana/Kafka UI/Consul UI 同源代理）；补齐 PrometheusRule；修复 `dubbo-standalone.yml` 为 `consul-mapping://` 并将映射轮询默认调为 `30s` | 7 类服务在节点列表完整可见；重放/篡改/跨节点转发签名 100% 拦截；未绑 TOTP 阻断访问；Grafana 免二次登录渲染；`./gradlew check` 全绿 |
| **P1 节点渐进排空与消费控制** | `SERVER_GOAWAY(38)` 协议生成与 5 端实现；`LifecycleController`；`postoffice` 排空器与 `/api/im/gateway/endpoints`；`QueueListenerControl` pause/resume；Helm Grace 参数校准 | 1w/10w 连接压测下触发排空，存量连接在 `90s` 内平滑迁空，期间消息零丢失、对端网关无鉴权限流拒绝；暂停 listener 不触发 Kafka Rebalance |
| **P2 运行时热配置与消息过滤** | `RuntimeConfig` 声明式框架与首批 13 项白名单接入；节点带 TTL 动态日志级别；`MessageSendPipeline` RE2J + AC 自动机过滤（`BLOCK` / `MARK`）与 Redis 分块下发 | 配置变更 `60s` 内全集群收敛且支持一键回滚；Consul 断连下节点凭本地快照正常重启；1 万条关键词规则下 1KB 文本匹配 `P99 < 200µs` 且同步路径零远程 IO |
| **P3 排障台、轨迹与 DLT Web 化** | 6 服务只读 `DiagnosticsProvider`；按需 10 阶段消息轨迹；Kafka Time Lag + 进程内 writer 积压联动视图；`ops-kernel` 抽离与有界批量 DLT redrive 任务 | 单用户/会话/消息 3 秒内聚合成图且零明文泄漏；轨迹开启对未命中流量零 Redis 写入；批量 redrive 连续失败 5 条自动熔断且逐条可查审计 |
| **P4 灰度泳道与发布门禁** | 泳道标签与 Dubbo Tag 透传；`SERVER_GOAWAY(LANE_REBALANCE)` 长连接泳道牵引；`ops_release_session` 批次门禁；CI 事件/Proto/DDL 兼容性校验；可选 K8s 适配器 | 白名单用户 HTTP 与长连接流量精确命中 `canary` 节点且下游缺省自动回退 `base`；注入 DLT 错误时发布会话自动 `HALTED`；破坏性契约变更在 CI 阶段失败 |
| **P5 IM 领域深度治理** | `postbox` 五厂商舱壁监控与证书到期提醒；`postmaster` 热点大群排行与异常 `group_fanout_job` 处置；`postdepot` 媒体对账与失败加工任务重跑；PG 32 分区容量与 Retention 水位视图 | 面板统计与底层存储/Prometheus 抽样一致，全部写处置接入既有 RBAC 与审计闭环 |

### 代码落地时关联文档同步清单

1. 新增 `:ops-api`、`:ops-agent`、`:ops-kernel`、`:ops-center` 四个模块的 `ARCH.md`。
2. 更新 `server/services/postoffice/docs/TCP_PROTOCOL.md`、`docs/PROTOCOL.md` 与 `apps/CheeseDesk/protocol/ipc_v1.md`（登记 `SERVER_GOAWAY(38)` 与客户端重连契约）。
3. 更新 [ASSESSMENT.md](ASSESSMENT.md)、`server/AGENTS.md`、`docs/OBSERVABILITY.md`、`docs/DLT_RUNBOOK.md`、`docs/DEPLOYMENT.md`、`docs/DISASTER_RECOVERY.md`、`distro/helm/cheeseim/README.md`、`README.md` 与 `README.en.md`。

---

## 十九、面向未来多 DC 的数据面预留约束

1. **全局 ID 无中心碰撞**：沿用 `IdGenerator` 现有的「毫秒时间戳 + 48 位启动随机熵 + 进程内序列」机制，禁止新增依赖单数据库自增主键或单 Redis 计数器的跨服务业务 ID。
2. **会话序列单写者边界**：维持 `ConversationSeqAllocator` 按会话归属单写者分配模型，禁止引入跨会话全局单调序列。
3. **基础设施命名空间参数化**：新增 Redis key 前缀、Consul KV 根路径与 Kafka Topic 绑定均允许配置注入，不硬编码全局单实例假设。
4. **控制面执行器解耦**：`ops-center` 内部对节点的访问统一经 `ClusterOpsClient(clusterId, nodeId, ...)` 接口调用，当前提供同内网 HMAC 直连实现，未来扩展多 DC 时按 `clusterId` 路由至对应区域网关代理。

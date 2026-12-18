# CheeseIM 运维管理中心（ops-center）架构设计（开发期版）

> 状态：**Approved for Implementation（经架构评审收敛的开发期落地稿）**。
> 范围：`common-core` 运维契约与生命周期/队列控制扩展、`common/ops-api`、`infra/ops-agent`、`runtime/ops-center`、`apps/CheeseOps` 前端、`message_protocol.proto` `SERVER_GOAWAY(38)` 排空协议及五端重连契约、`distro/postgres/schema-ops.sql`、Prometheus Recording/Alert Rules 与 Grafana 预置面板。
> 与现有代码冲突时以代码为准；实施时遵守根 `AGENTS.md`、`server/AGENTS.md` 与 [ASSESSMENT.md](ASSESSMENT.md) 边界约束。

---

## 一、设计前提与核心目标

### 1.1 运行前提

1. **内网/回环隔离**：仅面向内部开发人员与值班运维使用，不暴露公网。`ops-center` 与各业务节点 `management` 端口默认绑定 `127.0.0.1`（Docker Compose 分容器联调时绑定 compose 内网地址）。
2. **无历史兼容包袱**：当前处于开发期，无存量线上用户与混部滚动包袱；协议帧扩展、内部直推帧与表结构可直接演进，仅需保证仓库内 Java / Go / TypeScript 五端同步生成与编译通过。
3. **聚焦核心「五件事」**：开发期平台一切能力围绕回答以下五个问题构建——
   - **连接分布**：哪个网关节点承载了多少连接与在线用户、平台分布如何；
   - **链路归因**：消息慢或失败时，究竟卡在集群哪一跳；
   - **积压定位**：Kafka 分区、进程内消费组、异步 Writer 与缓存失效器哪里在积压；
   - **无损启停**：一次节点排空或重启是否影响在途消息投递；
   - **配置收敛**：一次动态配置或过滤规则发布是否已被全部目标节点真正应用。

### 1.2 架构决策基线

| 编号 | 维度 | 决策 |
| --- | --- | --- |
| D1 | 注册与配置下发 | 复用现有 Consul（`cheeseim-node` 存活目录 + KV 动态配置）；`all-in-one` 模式无 Consul 时支持本地直连降级 |
| D2 | 安全与权限基线 | 内网/回环网络边界防护，不设账号登录、TOTP、审批流与 HMAC 签名；Controller 层保留 `@RequiresCapability` 切面（默认全放行）并透传 `X-Ops-Operator` 记录审计 |
| D3 | 运维持久化 | 仅支持 `CHEESEIM_STORAGE_TYPE=postgres`，复用业务同库 `DataSource` 下的独立 `cheeseim_ops` schema（4 张表），采用 Spring `JdbcClient` 手写标准 SQL，不走 jOOQ 代码生成 |
| D4 | DLT 内核复用 | 直接复用已位于 `common-core` 的 `DltOperations` 与 `infra-queue` 的 `KafkaDltOperations`（不新建 `:ops-kernel` 模块）；`im_dlt_redrive_audit` 保留在业务存储中，维持 `ops-cli` 多存储应急独立性 |
| D5 | 前端工程位置 | 遵循全仓客户端约定置于 `apps/CheeseOps`（复用 `@cheeseim/ui`），开发期 Vite 代理至 `18090`，按需打包静态产物；Grafana / Kafka UI / Consul UI 直接外链或本地直连，不做反向代理 |
| D6 | 长连接排空协议 | `message_protocol.proto` 新增 `SERVER_GOAWAY(38)`（采用相对时间 `deadline_in_ms`），服务端与五端同步实现平滑迁移与同设备重连静默替换 |
| D7 | 业务指标与大盘 | 业务与链路分段耗时通过低基数 Micrometer 指标输出，由 Prometheus Recording/Alert Rules 与 `distro/` 预置 Grafana JSON 承载，不在 `ops-center` 自建时序归档表与告警引擎 |
| D8 | 用户与群治理边界 | 封禁、踢线、群管理与系统广播归口至 `postdesk` 既有 `/api/server/**` S2S 管理面（作为后置扩展），不在 `ops-agent` 重复建设业务写入口 |

---

## 二、总体拓扑与核心不变量

```mermaid
flowchart TB
    subgraph FE["apps/CheeseOps (Vite 5180 / 静态托管)"]
        UI["运维控制台 UI"]
    end

    subgraph OPS["runtime/ops-center (127.0.0.1:18090 / mgmt 19090)"]
        API["管理 API (/ops-api/v1/**)"]
        ORCH["单实例编排器 (drain / config / filter / dlt / diag)"]
    end

    UI --> API
    UI -.外链直跳.-> EXT["Grafana / Kafka UI / Consul UI"]

    API --> PG[("PostgreSQL (cheeseim_ops 4 表)")]
    ORCH --> CONSUL["Consul Catalog + KV"]
    ORCH --> KAFKA["Kafka AdminClient + DltOperations"]
    API --> PROM["Prometheus HTTP API"]

    subgraph NODE["7 类业务服务 / bootstrap-all (127.0.0.1:19079..19086)"]
        AGENT["ops-agent (/ops/**)"]
        LC["LifecycleController"]
        QLC["QueueListenerControl"]
        RC["RuntimeConfigRegistry"]
        DIAG["DiagnosticsProvider"]
    end

    ORCH -->|"内网/回环 HTTP (目标态幂等)"| AGENT
    AGENT -->|"静态注册 cheeseim-node (liveness)"| CONSUL
    RC -->|"Blocking Query"| CONSUL
```

### 核心不变量

1. **控制面故障零传导**：`ops-center` 停机或重启期间，7 个核心服务消息收发、路由、投递与离线推送不受影响；Consul 不可用时动态配置回退至 `application-*.yml` 静态绑定值。
2. **生命周期内建于业务进程**：`SIGTERM` 停机与 `ops-center` 手动排空进入同一个进程内 `LifecycleController`，按显式代码顺序编排停机阶段，不依赖跨 Bean `SmartLifecycle` phase 隐式推导。
3. **私有状态结构封装**：`ops-center` 不直连读取业务服务的私有 Redis key（如 `OnlineRoute`、`LoginLease`）或业务表结构；在线统计与单实体排障一律经各服务实现的只读 `DiagnosticsProvider` 或 `/ops/**` 汇总。
4. **同步热路径零新增远程 I/O**：`MessageSendPipeline` 内的消息过滤（不在 Netty EventLoop 执行）与轨迹开关判定全部纯内存完成；`MARK` 命中与按需轨迹写入本地有界非阻塞队列（满则丢弃并计数），后台异步刷入 Redis。
5. **先写审计再执行**：所有控制面写操作（排空、暂停消费、配置发布、规则下发、DLT redrive、状态驱逐、日志调级）必须先在 `ops_audit_log` 落库 `PENDING` 记录，再向节点或中间件发令，结束后回填最终状态。

---

## 三、模块划分、分层对齐与 `all-in-one` 能力矩阵

### 3.1 模块矩阵与契约集中

遵循 `server/build.gradle` 中 `verifyModuleDependencyGraphBoundary` 与 `verifyPackageOwnershipBoundary` 门禁要求：**所有业务服务进程内使用的运维 Port/SPI 统一放入 `common-core`，业务服务编译期零新增模块依赖**；仅新增 3 个服务端模块与 1 个前端工程：

| 模块 | 物理路径 | 包根前缀 | 职责边界 |
| --- | --- | --- | --- |
| `common-core`（扩展） | `server/common/common-core` | `com.cheeseocean.im.common.core` | 下沉 `NodeIdentityProvider`；扩展 `Subscription` 与 `QueueListenerControl`；定义 `DrainParticipant`、`DiagnosticsProvider`、`@RuntimeTunable` / `RuntimeConfigRegistry`、`MessageContentFilter` port（复用既有 `DltOperations`） |
| `ops-api` | `server/common/ops-api` | `com.cheeseocean.im.common.ops` | 仅定义 `ops-agent` 与 `ops-center` 之间的 HTTP wire DTO 与请求头常量 |
| `ops-agent` | `server/infra/ops-agent` | `com.cheeseocean.im.infra.ops` | 业务节点内嵌代理：管理子上下文 `/ops/**` 控制器、`LifecycleController`、Consul 静态目录注册与 KV 监听；被 7 个服务与 `bootstrap-all` 以 `runtimeOnly` 引入 |
| `ops-center` | `server/runtime/ops-center` | `com.cheeseocean.im.opscenter` | 单实例运维控制面后端（`JdbcClient` 访问 `cheeseim_ops`，委托 `DltOperations` 执行 DLT 查询/单条重放） |
| `CheeseOps` | `apps/CheeseOps` | `@cheeseim/ops`（前端私有包） | React 19 + TypeScript + Vite 运维控制台前端，复用 `apps/shared/cheese-ui` |

### 3.2 Gradle 依赖关系与门禁更新

```text
ops-api      → compile: common-api
ops-agent    → compile: common-api, common-core, ops-api
ops-cli      → 保持不变（compile: common-api, common-core, config | runtimeOnly: infra-queue, storage-mongo, storage-postgres, storage-mysql）
ops-center   → compile: common-api, common-core, ops-api, config | runtimeOnly: infra-queue, storage-postgres
7 个业务服务  → compile: common-api, common-core（不变） | runtimeOnly: 追加 ops-agent
bootstrap-all→ runtimeOnly: 追加 ops-agent
```

- `server/build.gradle` 门禁同步更新：
  - `adapterProjects` 加入 `'ops-agent'`；`runtimeProjects` 加入 `'ops-center'`；
  - `moduleRootPackages` 登记 `'common/ops-api': 'com.cheeseocean.im.common.ops'`、`'infra/ops-agent': 'com.cheeseocean.im.infra.ops'`、`'runtime/ops-center': 'com.cheeseocean.im.opscenter'`（与既有 `'runtime/ops-cli': 'com.cheeseocean.im.ops'` 互不构成父子包冲突）；
  - `CommonLoggers` 新增 `OPS` logger 并在 `logback-spring.xml` 配置独立文件分流。

### 3.3 部署形态能力矩阵（兼容 `all-in-one` 主开发路径）

| 运维能力 | `all-in-one`（单 JVM + Chronicle + injvm） | `standalone` / `cluster`（多进程 + Consul + Kafka） |
| --- | --- | --- |
| 节点发现 | `ops-center` 通过静态配置直连本地 `all-in-one` 管理端口（不连 Consul） | 从 Consul `cheeseim-node` 目录动态发现 7 类服务实例 |
| `/ops/node`、诊断、状态驱逐、日志调级 | 完整支持 | 完整支持 |
| 动态配置与过滤规则 | `ops-center` 直推 `PUT /ops/runtime-config/local` 内存生效（重启回退 yaml） | 写 PG 版本表 + Consul KV，节点 Blocking Query 收敛 |
| 队列消费 `pause` / `resume` / `inFlight` | 支持（`ChronicleQueueAdapter` worker 暂停拉取并统计在途数） | 支持（Spring Kafka Container `pause/resume` + Static Membership） |
| 节点排空（`drain`） | 等价于单进程有序停机（发 `SERVER_GOAWAY` → 暂停 Chronicle 消费 → 刷盘退出） | 单节点平滑迁出连接与消费位点提交，其余节点承接流量 |
| Kafka Partition Lag 与 DLT 查询/重放 | 界面标注「仅 Kafka 模式可用」（接口返回 `QUEUE_BACKEND_UNSUPPORTED`） | 完整支持 |

---

## 四、节点身份、Consul 目录与 Agent 端点

### 4.1 节点身份与 `OpsModuleEnum` 显式映射

各服务实际 `spring.application.name` 形如 `cheese-im-postoffice`、`cheese-im-all-in-one`，禁止直接将其截取或原样充当模块标识。在 `common-api/enums` 新增 `OpsModuleEnum`（含 `code` / `moduleKey` / `applicationName` / `defaultManagementPort` / `desc` 及 `fromCode`、`fromApplicationName`）：

| 枚举项 | `code` | `moduleKey` | `spring.application.name` | 默认管理端口 |
| --- | --- | --- | --- | --- |
| `POSTDESK` | 1 | `postdesk` | `cheese-im-postdesk` | `19079` |
| `POSTOFFICE` | 2 | `postoffice` | `cheese-im-postoffice` | `19080` |
| `POSTMASTER` | 3 | `postmaster` | `cheese-im-postmaster` | `19081` |
| `POSTBOX` | 4 | `postbox` | `cheese-im-postbox` | `19082` |
| `POSTMAN` | 5 | `postman` | `cheese-im-postman` | `19083` |
| `POSTBOOK` | 6 | `postbook` | `cheese-im-postbook` | `19085` |
| `POSTDEPOT` | 7 | `postdepot` | `cheese-im-postdepot` | `19086` |
| `ALL_IN_ONE` | 8 | `all` | `cheese-im-all-in-one` | `19079`（单机开发） |

> 注：端口 `19084` 未分配，文档与脚本严格按上表枚举端口映射，不写连续区间循环。

`NodeIdentityProvider` 下沉至 `common-core`（`com.cheeseocean.im.common.core.node`）：
- **`nodeId` 生成规则（防同机多实例冲突）**：
  1. 若显式配置 `CHEESEIM_NODE_ID`（或兼容旧项 `cheeseim.postoffice.node-id`），原样采用（K8s StatefulSet 通过 Downward API 注入 Pod 名，`cluster` profile 强制要求显式配置）；
  2. 未显式配置时，**一律采用 `{sanitizedHostname}-{6位Base36启动随机熵}`**，禁止裸用 `HOSTNAME`，确保开发机同机启动多个同类 JVM 时 Consul Service ID 与 Kafka `group.instance.id` 绝不互相覆盖。
- **`NodeIdentity` 字段**：`nodeId`、`OpsModuleEnum module`、`clusterId`（默认 `default`，仅作内存身份属性，不入表主键）、`version`、`gitSha`、`startedAtMs`。

### 4.2 Consul 静态注册与健康语义三分离

严格分离 **Liveness（进程存活）**、**Readiness（可接新流量）** 与 **LifecycleState（运行/排空/停止）**：

1. **`cheeseim-node` 仅作存活目录**：`ops-agent` 在启用 Consul 时注册 Service Name = `cheeseim-node`，Service ID = `{moduleKey}-{nodeId}`。
2. **Check 绑定 Liveness**：Consul HTTP Check 指向 `GET /actuator/health/liveness`（间隔 `10s`，超时 `2s`，`DeregisterCriticalServiceAfter=10m`）。由于 `liveness` 不含 Redis 与 DB 探针，中间件抖动或节点进入 `DRAINING`（仅 `readiness` 置 `DOWN`）均**不会**导致 Consul 误注销存活节点。
3. **Meta 仅存静态身份**：`Meta` 只写入启动期恒定字段（`nodeId`、`module`、`version`、`gitSha`、`startedAt`），**运行期零重注册**，避免重注册重置 Consul Check 状态。
4. **动态状态按需拉取**：`readiness`、`lifecycleState`、当前生效 `runtimeConfigVersion`、`filterRuleVersion` 与积压摘要统一由 `ops-center` 轮询或按需请求节点 `GET /ops/node` 获取。

### 4.3 节点生命周期状态机

`NodeLifecycleState`（节点本地生命周期枚举，仅含 `desc`，不作持久化 code，类注释显式声明边界）：`STARTING`、`SERVING`、`DRAINING`、`STOPPING`。

- 删除节点级 `PAUSED`（避免与按 listener 粒度的消费暂停重复建模）；
- 删除 `cancel-drain`（`SERVER_GOAWAY` 一旦向客户端广播无法撤回，中止排空等价于进程重启）。

```mermaid
stateDiagram-v2
    [*] --> STARTING
    STARTING --> SERVING: Spring 就绪且监听器启动完成
    SERVING --> DRAINING: SIGTERM 或 PUT /ops/lifecycle (target=DRAINING)
    DRAINING --> STOPPING: 存量连接/在途批次与异步 Writer 排空完成，或到达 deadline
    STOPPING --> [*]
```

### 4.4 `ops-agent` 内网目标态端点清单

所有控制器挂载于 `@ManagementContextConfiguration` 管理子上下文 `/ops/**`，仅监听回环或内网管理端口。写端点全部采用**目标态幂等语义**（重复调用同一目标态直接返回当前状态，无需 `commandId` 缓存与命令表）：

| 方法 | 路径 | 能力点常量 | 职责 |
| --- | --- | --- | --- |
| `GET` | `/ops/node` | `node.view` | 返回节点静态身份、`readiness`、`lifecycleState`、已应用配置/过滤规则版本、剩余连接数与异步 Writer 积压摘要 |
| `PUT` | `/ops/lifecycle` | `node.drain` | 幂等切换目标生命周期：`{"targetState": "DRAINING", "deadlineSeconds": 90, "reason": "..."}` |
| `GET` | `/ops/queue/listeners` | `queue.view` | 列出本进程全部 `@QueueListener` 的 `listenerId`、topic、后端类型、`paused`、`inFlight` |
| `PUT` | `/ops/queue/listeners/{id}/state` | `queue.pause` | 幂等设置指定 listener 状态：`{"paused": true}` 或 `{"paused": false}` |
| `GET` | `/ops/runtime-config` | `runtime.view` | 返回本节点 `@RuntimeTunable` schema 元数据、当前生效快照、版本号与最近一次校验错误 |
| `PUT` | `/ops/runtime-config/local` | `runtime.publish` | 仅 `all-in-one` 无 Consul 模式启用：直接推送并校验应用配置/过滤快照 |
| `GET` | `/ops/connections/summary` | `node.view` | 仅 `postoffice` / `all-in-one` 实现：返回本节点在线连接数、本节点去重用户数及按平台/传输协议（TCP/WS）聚合分布 |
| `GET` | `/ops/diagnostics/{subject}` | `diag.view` | 执行本节点只读 `DiagnosticsProvider`（`users/{id}`、`conversations/{id}`、`messages/{id}`） |
| `POST` | `/ops/state/evict` | `state.repair` | 幂等精准失效单用户/单群/单会话 `CacheRegion`，或驱逐单会话 Redis `seq` 号段缓存键 |
| `PUT` | `/ops/log-level` | `runtime.log` | 幂等设置指定 logger 临时级别，强制携带 `ttlSeconds`（`60..3600`），节点本地定时自动回滚 |

---

## 五、节点渐进排空与消费控制（P1 关键集成设计）

### 5.1 队列消费控制扩展（`Subscription` + `QueueListenerControl`）

在 `common-core` 扩展 `Subscription` 接口（保留 `unsubscribe()` 兼容既有单测 lambda，新增默认方法并在 Kafka/Chronicle 适配器中完整实现）：

```java
public interface Subscription {

    void unsubscribe();

    default String listenerId() { return "anonymous"; }

    default boolean supportsPause() { return false; }

    default void pause() { throw new UnsupportedOperationException("pause not supported"); }

    default void resume() { throw new UnsupportedOperationException("resume not supported"); }

    default boolean isPaused() { return false; }

    default int inFlight() { return 0; }

    default boolean awaitInFlight(Duration timeout) { return true; }
}
```

- **单点持有，零并行注册表**：`QueueListenerBeanPostProcessor` 已持有全部活跃 `Subscription`（`listenerId` 取 `@QueueListener.group`：`postmaster-ingress`、`postmaster-history`、`postmaster-group-fanout`、`push-delivery`、`push-offline`），直接由其实现 `common-core` 的 `QueueListenerControl` 接口暴露 `list()`、`pause(id)`、`resume(id)`、`pauseAll()`、`awaitAllInFlight(timeout)` 与 `stopAll()`。
- **Kafka 实现要点（`KafkaQueueAdapter`）**：
  1. 在 `MessageListener` / `BatchMessageListener` 调用 `handler.handle(...)` 外层包裹 `AtomicInteger inFlight`，归零时唤醒等待锁，确保 `awaitInFlight` 精确等待当前已拉取批次执行完毕并准备好提交 offset，绝不在 handler 执行中途关闭下游 DB/Redis/Producer。
  2. `pause()` / `resume()` 委托 `ConcurrentMessageListenerContainer.pause()` / `resume()`（后台继续 `poll(0)` 维持心跳，不触发重平衡）；注意 `max.poll.interval.ms`（默认 `300s`）必须显著大于单批最长耗时预算（`30s`）。
  3. **开启 Static Membership**：当运行于非随机固定 `nodeId` 时，自动注入 `ConsumerConfig.GROUP_INSTANCE_ID_CONFIG = nodeId`，配合既有 `CooperativeStickyAssignor`，节点快速重启在 `session.timeout.ms` 内不触发整组分区重平衡。
- **Chronicle 实现要点（`ChronicleQueueAdapter`）**：
  worker 线程在读取下一条 `DocumentContext` 前检查 `AtomicBoolean paused`，暂停时 `LockSupport.parkNanos(50ms)`，执行 `handler` 期间递增 `inFlight`，使 `all-in-one` 联调环境具备一致的消费暂停与排空行为。

### 5.2 `LifecycleController` 显式停机编排顺序

`QueueListenerBeanPostProcessor` 现有 `phase = Integer.MAX_VALUE - 100`。`LifecycleController` 实现 `SmartLifecycle` 并设置 **`phase = Integer.MAX_VALUE - 50`**（Spring 停机按 phase 从大到小倒序执行，确保 `LifecycleController.stop(Runnable)` 最先接管），且**所有排空步骤在 `LifecycleController` 内部按固定代码顺序显式编排**：

```text
Step 1: 切换状态为 DRAINING，置 Actuator Availability ReadinessState = REFUSING_TRAFFIC
Step 2: 执行模块专属前置摘流钩子（DrainParticipant.onDrainStart）：
        - postoffice：拒绝新连接 AUTH，按速率分批广播 SERVER_GOAWAY（保持 :5149 内网直推在线）
        - postbook / postdepot / postmaster / postbox：Dubbo Provider 主动反注册并等待消费端目录刷新窗口（默认 5s）
Step 3: 调用 QueueListenerControl.pauseAll() 停止拉取新批次
Step 4: 调用 QueueListenerControl.awaitAllInFlight(30s) 等待在途消费批次处理完毕
Step 5: 按序调用异步缓冲排空参与者（DrainParticipant.awaitFlush）：
        - ShardedAsyncBatchWriter（read_seq / user_max_seq / delivery_seq write-behind 落盘）
        - PostCommitCacheInvalidator（提交后缓存失效队列刷空）
        - ops-agent 本地异步审计/轨迹缓冲刷空
Step 6: 调用 QueueListenerControl.stopAll() 同步提交最终消费位点并关闭 Listener 容器
Step 7: postoffice 等待活跃客户端连接降至阈值或到达 deadline，注销 :5149 gateway:push:node:{nodeId} 并强关残余连接
Step 8: 切换状态为 STOPPING，回调 SmartLifecycle callback 交还 Spring 销毁底层连接池
```

必须配套编写 Spring Context 停机集成测试，通过记录各参与者调用序列断言 Step 1 → Step 8 严格保序。

### 5.3 `postoffice` 长连接排空与 `SERVER_GOAWAY(38)` 协议

#### 5.3.1 线协议定义（`message_protocol.proto`）

- `CommandType` 新增：`SERVER_GOAWAY(38, "服务端排空迁移通知")`。
- `GoawayReasonEnum`（`common-api/enums`）：`NODE_DRAINING(1, "节点下线排空")`、`LOAD_REBALANCE(2, "连接负载再均衡")`。
- 采用**相对毫秒**避免客户端本地时钟漂移导致立即断连或永不切换：

```protobuf
message ProtoServerGoawayNotify {
  int32 reason = 1;
  int64 reconnect_delay_min_ms = 2;
  int64 reconnect_delay_max_ms = 3;
  int64 deadline_in_ms = 4;
  repeated string endpoint_hints = 5;
}

// ProtoServerEnvelope.oneof payload 新增：
// ProtoServerGoawayNotify server_goaway = 20;
```

#### 5.3.2 关键一致性修正

1. **同设备重连静默替换（禁止误发 `FORCE_LOGOUT`）**：
   `RedisLoginLeaseStore` 的 Lua 脚本将 `current.deviceId == requested.deviceId` 判定为冲突并驱逐旧租约。客户端收到 `SERVER_GOAWAY` 迁往新网关（尤其旧网关尚未感知 TCP FIN 时）会命中该分支。**强制规则**：
   - 客户端主动迁移时**先正常关闭旧 Socket，再向新端点发起建连**；且仅响应当前活跃连接实例收到的 `FORCE_LOGOUT`；
   - `postoffice` 处理 `LoginLeaseClaim.evicted()` 时，若被驱逐租约的 `deviceId` 与新请求 `deviceId` 相同，判定为同设备重连替换，仅向旧网关发送**静默关闭 Channel 指令（不写 `FORCE_LOGOUT` 帧）**；仅异设备互踢才下发 `FORCE_LOGOUT`。
2. **排空期 `:5149` 已迁走连接返回可重试状态（触发 `postman` 重查路由）**：
   `GatewayPushResult` 中 `NO_CONN` 属于 `isTerminalMiss() == true`（直接转离线推送不重试），而 `REJECTED` 属于 `isRetryableFailure() == true`。当 `postoffice` 处于 `DRAINING` 状态且 `:5149` `GatewayPushServerHandler` 查无目标本地连接时（说明客户端刚迁往新网关，但 `postman` 读到了迁移前的旧 `RouteSnapshot`），**必须返回 `GatewayPushStatus.REJECTED`（detail=`node_draining_migrated`）而非 `NO_CONN`**，驱动 `postman` 进入单次局部重投并重新查询 Redis 最新 `OnlineRoute` 投递至新网关，保障迁移窗口期在线消息零漏推。
3. **分批下发与验收口径**：
   每 `200ms` 按均匀速率分批向存量连接发送 `ProtoServerGoawayNotify`（默认 `reconnect_delay_min_ms=500`、`max_ms=15000`、`deadline_in_ms=60000`）。排空验收标准为：**`≥ 95%` 活跃连接在窗口内平滑重连且期间消息零丢失，剩余僵尸/弱网连接在到达 deadline 时强制关闭**。

---

## 六、注解驱动动态配置与过滤引擎（P2）

### 6.1 单一事实源动态配置（`@RuntimeTunable`）

废除手写 `RuntimeConfigSpec<T>` + `Predicate` 的冗余双轨定义，直接在各模块现有的 `@ConfigurationProperties` 字段上标注 `@RuntimeTunable` 并复用 `jakarta.validation` 注解作为唯一事实源：

```java
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RuntimeTunable {
    RuntimeConfigGroupEnum group();
    String description();
    boolean confirmRequired() default false; // true 时前端弹出高风险二次确认框
}
```

- **Schema 自动导出**：`ops-agent` 启动时扫描本进程 `@ConfigurationProperties` Bean 上带 `@RuntimeTunable` 的字段及 `@Min`/`@Max`/`@NotBlank`/`@Pattern` 注解，生成纯 JSON 可序列化的 `RuntimeConfigSchemaDTO` 通过 `GET /ops/runtime-config` 返回；跨字段约束（如 `connection.timeout-ms` 必须小于路由 TTL）在对应 Properties 类上使用标准类级校验方法。
- **纳管的六组核心动态配置（全部对齐源码既有 `@ConfigurationProperties` 真实路径，零额外业务重构成本）**：

#### (1) 多端登录、互踢下线与认证准入（`CONNECTION_AND_AUTH`）

| 配置键（精确对应现有 YAML 路径） | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.postoffice.connection.multi-login-strategy` | `postoffice` | `SAME_TERMINAL_KICK` | 枚举：`DEFAULT_NOT_KICK`（全放行，受总端数限制）/ `PC_AND_OTHER`（PC 多端共存、移动端同平台互踢）/ `SAME_TERMINAL_KICK`（同 `platformId` 互踢下线）/ `SAME_CLASS_KICK`（同设备大类 PC/Mobile/Web 互踢下线）；每次新连接 `AUTH` 实时传入 `LoginLeaseStore.claim` 裁决并向被踢端下发 `FORCE_LOGOUT` | 是 |
| `cheeseim.postoffice.connection.max-connections-per-user` | `postoffice` | `10` | `1..50`；单用户允许同时在线的最大设备连接数，超限时拒绝新连接或按互踢策略驱逐旧连接（调低时不主动踢存量已在线连接） | 是 |
| `cheeseim.postoffice.connection.timeout-ms` | `postoffice` | `300000` | `30000..900000`；客户端长连接心跳空闲超时下线毫秒数（类级校验强制小于在线路由 TTL） | 否 |
| `cheeseim.postoffice.connection.max-connections` | `postoffice` | `100000` | `1000..500000`；单网关节点最大承载连接软上限，调低时仅阻止新连接准入，不踢存量 | 否 |
| `cheeseim.postoffice.tcp.auth-timeout-seconds` / `websocket.auth-timeout-seconds` | `postoffice` | `15` | `3..60`；TCP / WS 物理建连后未完成 `AUTH` 帧握手的自动断连秒数 | 否 |
| `cheeseim.auth.token.ttl-seconds` | `postdesk` | 默认配置值 | `300..2592000`；控制 `postdesk` 新签发 IM Token 的默认有效时长 | 否 |
| `cheeseim.server-api.allowed-ips` | `postdesk` | 空（不限） | IP / CIDR 集合；`ServerApiAuthInterceptor` 实时读取，用于免重启放行外部业务后端新扩容节点调用 `/api/server/**` | 是 |

> 注：`cheeseim.postoffice.login-lease.enforce` 属于架构级租约启用开关，集群部署下静态置为 `true`，不纳入运行时反复热开关；`multi-login-strategy` 与 `max-connections-per-user` 在租约开启状态下天然支持每次新连接登录即时按新策略裁决互踢下线。

#### (2) 聊天规则、撤回窗口与消息载荷限制（`CHAT_AND_MESSAGE`）

| 配置键 | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.message-mutation.revoke-window-seconds` | `postmaster` | `120` | `0..86400`；普通用户发送消息后的允许撤回时间窗（秒） | 否 |
| `cheeseim.postoffice.message-limits.max-text-bytes` / `max-custom-bytes` / `max-media-metadata-bytes` | `postoffice` | `16384` / `65536` / `32768` | `1024..65536`（不超过单帧 `max-frame-length`）；单条上行消息载荷字节上限 | 否 |
| `cheeseim.typing.default-ttl-seconds` / `max-normal-group-members` | `postmaster` | `4` / `100` | 输入状态有效秒数，以及允许广播输入状态的普通群最大成员数 | 否 |
| `cheeseim.postoffice.typing-enabled` / `read-receipt-enabled` | `postoffice` | `true` / `true` | 高峰期网关层快速降级开关（关闭输入中状态或已读回执上行） | 否 |

#### (3) 富媒体上传限额与存储后台任务（`MEDIA_AND_STORAGE`）

| 配置键 | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.media.upload.max-{image,voice,video,file,avatar}-bytes` | `postdepot` | `50M/50M/1G/10G/10M` | 按媒体分类动态控制新创建上传会话的准入字节上限 | 否 |
| `cheeseim.media.download.url-expiration-seconds` | `postdepot` | `600` | `60..86400`；预签名下载授权 URL 有效期 | 否 |
| `cheeseim.media.download.block-revoked-attachments` | `postdepot` | `true` | 消息撤回后是否立即拒绝签发关联附件下载链接 | 是 |
| `cheeseim.media.worker.enabled` / `cleanup.enabled` / `reconcile.enabled` | `postdepot` | `true` | 主库或对象存储高负载时，动态暂停/恢复缩略图加工、孤儿清理或周期对账调度 | 否 |

#### (4) 离线推送通道与舱壁并发（`OFFLINE_PUSH`）

| 配置键 | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.push.{apns,fcm,huawei,xiaomi,jpush}.enabled` | `postbox` | `false` | 对启动期已配置凭据的厂商通道执行动态启停与故障切流（`PushProvider` 无凭据懒加载改造拆为独立重构项） | 是 |
| `cheeseim.push.executor.max-concurrency-per-vendor` | `postbox` | `64` | `1..256`；动态调整单厂商舱壁 `Semaphore` 并发许可上限，隔离慢抖厂商通道 | 否 |
| `cheeseim.push.jpush.time-to-live` | `postbox` | `86400` | `0..864000`；极光通道厂商侧离线消息保留秒数 | 否 |
| `cheeseim.push.device-token.cache-expire-days` | `postbox` | `30` | `1..180`；设备推送 Token 未活跃过期天数 | 否 |

#### (5) 限流与网关权限缓存（`RATE_LIMIT_AND_CACHE`）

| 配置键 | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.postoffice.auth.rate-limit-per-second` | `postoffice` | `5000` | `100..50000`；网关长连接重连风暴 `AUTH` 准入令牌桶速率 | 否 |
| `cheeseim.api.rate-limit.enabled` | `postdesk` | `true` | HTTP API 全局两级限流总开关 | 是 |
| `cheeseim.api.rate-limit.requests-per-window` / `authenticated-ip-requests-per-window` / `user-requests-per-window` / `window-seconds` | `postdesk` | `120` / `1200` / `120` / `60` | 未认证 IP、企业 NAT 共享出口已认证 IP 与单用户窗口限流阈值 | 否 |
| `cheeseim.api.idempotency.enabled` | `postdesk` | `true` | HTTP 写接口 `Idempotency-Key` 防重拦截开关 | 是 |
| `cheeseim.postoffice.send-permission-cache.enabled` / `ttl-ms` | `postoffice` | `true` / `5000` | `0..60000`；网关本地群发送权限短缓存开关与 TTL | 否 |

#### (6) 应急止血、内容过滤与按需追踪（`EMERGENCY_AND_OPS`）

| 配置键 | 作用模块 | 默认值 | 校验约束与运行时生效语义 | 二次确认 |
| --- | --- | --- | --- | --- |
| `cheeseim.emergency.maintenance-readonly` | `postdesk`, `postoffice`, `postmaster` | `false` | 全站应急只读维护模式（拦截全部写接口与上行发消息，保持连接与历史只读） | 是 |
| `cheeseim.emergency.group-chat-send-enabled` / `media-upload-enabled` | `postoffice`, `postmaster`, `postdepot` | `true` | 分级业务止血开关：独立暂停群聊发言或富媒体新上传 | 是 |
| `cheeseim.ops.filter.enabled` | `postoffice`, `postmaster` | `true` | 消息内容过滤引擎总开关 | 是 |
| `cheeseim.ops.trace.target-spec` | 全模块 | 空集 | `TraceTargetSpec`（含 `users`、`conversations` 集合，`size <= 100`，内嵌 `expiresAtMs` 到期节点本地自动失效） | 否 |

**永久静态项（禁止标注 `@RuntimeTunable`）**：`cheeseim.postoffice.login-lease.enforce`、数据库/Redis/Kafka/对象存储地址与凭据、Kafka Topic 名与分区数、`cheeseim.conversation-seq.deployment-mode`、各类签名密钥明文与服务监听端口。

### 6.2 三态发布状态机与启动对账

解决 PostgreSQL 版本记录与 Consul KV 双写不一致问题：

1. **写审计与建版本**：`ops-center` 在事务内写入 `ops_audit_log(PENDING)` 与 `ops_runtime_config_version` 新递增版本号，初始状态为 `PUBLISHING(1)`。
2. **写 Consul KV**：将 `{version, updatedAtMs, values}` 写入 `cheeseim/runtime/{moduleKey}/current`。
3. **推进终态**：Consul 写入成功则更新 PG 版本状态为 `PUBLISHED(2)` 并完成审计；异常则标记为 `FAILED(3)`。
4. **启动对账与回滚**：`ops-center` 启动时扫描状态停留在 `PUBLISHING` 的记录并自动补推或收敛至终态；回滚操作即将指定历史版本的 `snapshot_json` 复制生成新的递增版本号重新走三态发布。Consul 故障期间重启的业务节点直接回退使用 `application-*.yml` 静态值，不维护本地磁盘快照文件。

### 6.3 消息内容过滤引擎（`BLOCK` / `MARK`）

1. **精确挂载位置与幂等交互**：
   挂载于 `common-core` `MessageSendPipeline.prepareSend` 中：**位于 `MessageSendInboxStore.claim` 的 `ACCEPTED` / `IN_PROGRESS` 幂等短路返回之后、`checkMessagePermission`（Dubbo 权限查询）之前**，且始终在业务/prepare 执行池运行（**严禁在 Netty EventLoop I/O 线程做文本归一化与匹配**）：
   - 已成功受理过的 `clientMsgId` 重试：直接命中前置 `claim.status == ACCEPTED` 原样返回历史成功结果，不受后续新发布过滤规则翻案；
   - 新消息命中 `BLOCK`：与既有 `checkMessagePermission` 拒绝路径完全一致——立即调用 `messageSendInboxStore.release(inboxKey, ownerToken)` 释放幂等占位、清空 `serverMsgId`，返回 `ErrorCode.MSG_CONTENT_BLOCKED(1011, "消息内容命中限制策略")`（不分配 `seq`、不写 `INGRESS`）。若后续规则下线，客户端使用相同或新 `clientMsgId` 均可正常重发；
   - 命中 `MARK`：正常放行发送，并将脱敏命中元数据 `{serverMsgId, conversationId, senderId, ruleId, occurredAtMs}` 非阻塞 `offer` 至本地有界队列（容量 `4096`），后台批量写入 Redis Stream `ops:filter:marked`（`MAXLEN ~ 50000`）。**明确契约**：`MARK` 为尽力而为（best-effort）风控线索采样，队列满丢弃时累加 `cheeseim_ops_mark_dropped_total` 并触发告警，不承担强合规审计职责。
2. **规则规模与性能边界**：
   - `KEYWORD`：统一经 NFKC 归一化、转小写与去零宽字符后，由单棵不可变 Aho-Corasick 自动机单次线性扫描（支持 `≤ 10,000` 条关键词，1KB 文本 `P99 < 200µs`）；
   - `REGEX`：采用 Google `re2j` 线性引擎防止回溯 ReDoS；因多条 RE2 规则需逐条扫描，**硬性限制启用中的 `REGEX` 规则总数 `≤ 200` 条**，保存时超限直接拒绝。
3. **开发期极简下发**：
   启用规则集编译为单份 JSON 快照（硬上限 `256KB`），经与 RuntimeConfig 相同的三态状态机写入 `ops_filter_rule_version` 与单个 Consul KV `cheeseim/filter/current`，`postoffice` 与 `postmaster` 监听变更并在后台构建新引擎后原子替换 `AtomicReference`。

---

## 七、业务指标、全链路分段统计与只读诊断（P3）

### 7.1 核心业务指标口径（Micrometer + Prometheus + Grafana）

所有业务质量、吞吐与耗时大盘通过低基数 Micrometer 指标采集、Prometheus Recording Rules 聚合与 `distro/grafana/` 预置面板呈现，**不在热路径写 Redis 统计键，也不在 `ops-center` 建小时/天级归档表**。

1. **用户在线与多端分布（零 Redis 扫描）**：
   - 每个 `postoffice` 节点在自身内存连接表维护实时 `cheeseim_gateway_connections{state="total"|"online_users"}` 与 `cheeseim_gateway_connections_by_platform{platform, transport}`；
   - 控制台多端分布视图直接并发拉取各 `postoffice` 的 `GET /ops/connections/summary` 内存聚合结果，严禁扫描 Redis `OnlineRoute`。
   - 登录与断连分类：`cheeseim_gateway_auth_total{platform, result}`、`cheeseim_gateway_disconnect_total{reason}`（`logout` / `idle_timeout` / `multi_login_kick` / `goaway` / `admin_kick` / `io_error`）。
2. **消息多维送达率（纯文本 PromQL 口径，剔除业务合法拒发）**：
   - **上行系统受理率**（排除黑名单/禁言/非群成员/内容过滤等业务拦截）：
     ```text
     sum(rate(cheeseim_chat_send_total{result="accepted"}[5m]))
     /
     sum(rate(cheeseim_chat_send_total{result=~"accepted|timeout|queue_failed|internal_error"}[5m]))
     ```
   - **在线即时直推成功率**（`no_conn` 与 `fallback` 单独计算为**路由陈旧/降级率**）：
     ```text
     sum(rate(cheeseim_gateway_direct_push_total{result="delivered"}[5m]))
     /
     sum(rate(cheeseim_gateway_direct_push_total{result=~"delivered|unwritable|rejected|failed"}[5m]))
     ```
   - **分厂商离线推送受理率**（`invalid_token` 单独列为脏 Token 摘除速率）：
     ```text
     sum by (provider) (rate(cheeseim_offline_push_total{result="success"}[5m]))
     /
     sum by (provider) (rate(cheeseim_offline_push_total{result=~"success|failed|timeout|quota_dropped"}[5m]))
     ```

### 7.2 消息集群流转分段耗时模型（主串行链路 vs 并行分支）

开启统一 SLO Histogram 桶边界（`5ms, 10ms, 25ms, 50ms, 100ms, 250ms, 500ms, 1s, 2.5s, 5s, 10s`），支持在 Prometheus/Grafana 同时查询**平均耗时**（`rate(_sum)/rate(_count)`）与 **P50 / P95 / P99 分位耗时**。

严格区分**主串行在线投递链路（7 段）**与**异步并行分支（3 段）**，避免将并行落盘或离线分支与在线主链路简单相加：

```mermaid
flowchart LR
    S1["S1 gateway_ingress<br/>(nanoTime)"] --> S2["S2 ingress_queue_wait<br/>(record ts)"]
    S2 --> S3["S3 seq_allocate<br/>(nanoTime)"]
    S3 --> S4["S4 postmaster_orchestrate<br/>(nanoTime)"]
    S4 --> S5["S5 delivery_queue_wait<br/>(record ts)"]
    S5 --> S6["S6 route_and_direct_push<br/>(nanoTime)"]
    S6 --> S7["S7 gateway_socket_write<br/>(nanoTime)"]

    S4 -.并行分支 B1.-> B1["B1 history_persist<br/>(HISTORY 消费落盘)"]
    S4 -.并行分支 B2.-> B2["B2 group_fanout<br/>(普通群切片写 DELIVERY)"]
    B2 --> S5
    S6 -.离线分支 B3.-> B3["B3 offline_push<br/>(OFFLINE_PUSH -> 厂商)"]
```

| 类别 | `stage` 标签值 | 计时方式 | 采集模块 | 含义与瓶颈指向 |
| --- | --- | --- | --- | --- |
| 主串行 S1 | `gateway_ingress` | 同进程 `nanoTime` | `postoffice` | 收到客户端帧 → 幂等/过滤/权限 → `INGRESS` 发送完成 |
| 主串行 S2 | `ingress_queue_wait` | 跨节点时间戳差 | `postmaster` | `INGRESS` 入队时间戳 → `postmaster` 拉取开始处理（反映分区积压） |
| 主串行 S3 | `seq_allocate` | 同进程 `nanoTime` | `postmaster` | `ConversationSeqAllocator` 批量分配 `seq` 耗时（反映 Redis Lua 或 PG 扩段锁） |
| 主串行 S4 | `postmaster_orchestrate` | 同进程 `nanoTime` | `postmaster` | 定序后构建并发布 `HISTORY` + `DELIVERY`（或 `GROUP_FANOUT`）耗时 |
| 主串行 S5 | `delivery_queue_wait` | 跨节点时间戳差 | `postman` | `DELIVERY` 入队时间戳 → `postman` 拉取开始投递 |
| 主串行 S6 | `route_and_direct_push` | 同进程 `nanoTime` | `postman` | 查 `OnlineRoute` + 去重抢占 + `:5149` 跨节点合帧直推往返 RTT |
| 主串行 S7 | `gateway_socket_write` | 同进程 `nanoTime` | `postoffice` | `:5149` 收到直推帧 → 写入客户端 Netty Channel Flush 完成 |
| 并行分支 B1 | `history_persist` | 同进程 `nanoTime` | `postmaster` | `HistoryEventListener` 从 `HISTORY` 拉取至写入 PG 分区提交完成耗时（与 `historyEnqueued` 严格区分） |
| 并行分支 B2 | `group_fanout` | 同进程 `nanoTime` | `postmaster` | `GroupFanoutEventListener` 分页读取成员快照并切片发布 `DELIVERY` 耗时 |
| 并行分支 B3 | `offline_push` | 同进程 `nanoTime` | `postbox` | `OfflinePushEventListener` 获取厂商舱壁许可并完成厂商 HTTP/2 调用耗时 |
| **端到端近似** | **`e2e_online_approx`** | **`max(0, T9 - T1)`** | **`postoffice`（目标端）** | **客户端上行网关收帧 `T1` 至接收端网关写出 Socket `T9` 的端到端近似总耗时** |

**时间戳透传与时钟偏差处理**：
- `Message`（及内部 `:5149` 直推请求 `DispatchMessageReq` / `ProtoGatewayPushFrame`）直接新增 `long gatewayRecvAtMs`（`T1`）字段；无历史兼容包袱，重新执行 `:common-api:generateProto` 即可全链路贯通至目标 `postoffice`。
- 跨节点队列等待（S2、S5）直接读取 Kafka `ConsumerRecord.timestamp()`（CreateTime）与消费开始 `System.currentTimeMillis()` 之差；若出现 `delta < 0`（NTP 毫秒级漂移），钳制为 `0` 并递增 `cheeseim_clock_skew_clamp_total{stage}` 供监控时钟同步质量。单机开发环境下时钟偏差恒为 `0`。
- `postman` 额外上报 `cheeseim_postman_push_by_target_total{target_node, result}` 与 `cheeseim_postman_push_by_target_latency_seconds{target_node}`，直接定位单个劣化网关节点。

### 7.3 积压同屏诊断、只读 `DiagnosticsProvider`、按需轨迹与状态修复

1. **队列 + 进程内积压同屏**：
   - Kafka 模式：`ops-center` 复用单例 `KafkaAdminClient` 按需或每 `15s` 内存刷新 5 主 Topic + 5 `.DLT` 分区 Lag 与最老未消费记录年龄（Time Lag），叠加各节点 `/ops/queue/listeners` 返回的实时 `inFlight`；
   - 进程内异步缓冲：同屏展示 Prometheus 中的 `cheeseim_writer_backlog_depth`、`cheeseim_writer_backlog_oldest_age_milliseconds`、`cheeseim_cache_invalidation_backlog_depth` 与 `cheeseim_gateway_business_executor_queue`。
2. **只读实体诊断（`DiagnosticsProvider`，零正文泄漏）**：
   - **单用户（`userId`）**：扇出全部 `postoffice` 查物理连接，取 `postbook` 查封禁/撤销水位，取 `postbox` 查推送设备掩码与当日配额；
   - **单会话（`conversationId`）**：查 `postmaster` 主存储 `max_seq` 与 Redis 号段状态，查 `postbook` 用户 `readSeq`/`deliverySeq`/`userMaxSeq`，查 `postman` 待补偿控制事件数；
   - **单消息（`msgId`）**：查 `postmaster` `(conversationId, seq)` 映射与撤回状态，查 `postman` 投递去重记录，查 `postbox` 推送租约状态，查 `postdepot` 关联媒体状态。
3. **按需单消息轨迹（On-Demand Trace）**：
   命中 `cheeseim.ops.trace.target-spec`（且 `now < expiresAtMs`）的消息在内部头打标 `x-cheeseim-trace: 1`，经过关键节点时非阻塞写入本地有界缓冲，异步刷入 Redis `ops:trace:msg:{msgId}`（`EXPIRE 86400`），供控制台绘制单条异常消息瀑布图。
4. **受审计状态修复（State Repair）**：
   - 按单 `userId` / `groupId` / `conversationId` 精准失效对应 `CacheRegion`；
   - 单会话 `seq` 缓存驱逐：核实 `ConversationSeqAllocator` 状态机可知，删除 `im:seq:conv:{conversationId}` 后，下次分配触发 `MISS` 分支并经分布式锁从主存储 `im_conversation_sequence`（已持久化的段上界）原子预留新号段，仅产生合法空洞、绝不产生重复或回退序号；若驱逐瞬间恰有并发扩段，Lua 锁校验会抛出 `ConversationSeqLockLostException` 并自动退避重试，并发安全。
5. **端到端拨测探针**：
   不在 Java 侧重复造长连接客户端；直接复用 `sdks/go` 与既有 `run-cheesebox-e2e.sh` 封装轻量 Go 拨测子命令（按需或定时执行单聊收发与历史拉取校验）。

### 7.4 DLT 查询与单条重放规则对齐

- `ops-center` 直接调用 `common-core` `DltOperations.list(...)` 与 `DltOperations.redrive(...)`（底层为 `KafkaDltOperations`）：
  - 列表只返回 `offset`、时间戳、key 指纹、字节数、`sha256 checksum` 与截断异常摘要，**不提供明文 payload 查看端点**；
  - Web 端仅开放**单条受控 redrive**（必填 `reason`，先写 `ops_audit_log`，再调用 `DltOperations.redrive` 写入业务库 `im_dlt_redrive_audit`）；
  - 有界批量重放后置在 `ops-cli` 中通过命令行参数（`--max-records`、`--rate`、`--max-consecutive-failures`）扩展，不在 Web 端维护重放任务表；
  - 落地时同步更新 `server/AGENTS.md` 与 `docs/DLT_RUNBOOK.md`，明确“`ops-cli`（应急无端口 CLI，支持全存储引擎）与 `ops-center`（内网控制台，仅限单条受控重放，复用同一 `DltOperations` 与 `im_dlt_redrive_audit` 契约）”的双入口边界。

---

## 八、PostgreSQL 运维表结构（`distro/postgres/schema-ops.sql`）

严格限制在 `distro/postgres/schema-business.sql` 已验证的标准 SQL 类型子集（`VARCHAR`、`TEXT`、`INTEGER`、`BIGINT`、`BOOLEAN`），时间统一存 UTC 毫秒 `BIGINT`，JSON 快照存 `TEXT`，确保单测可在 H2 PostgreSQL 模式下零外部依赖运行：

```sql
CREATE SCHEMA IF NOT EXISTS cheeseim_ops;

-- 1. 运维写操作强审计表（先写 PENDING=1，执行后更新 SUCCEEDED=2 / FAILED=3；定期清理超过 90 天记录）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_audit_log (
    audit_id         VARCHAR(64)  NOT NULL,
    operator_name    VARCHAR(64)  NOT NULL,
    capability       VARCHAR(64)  NOT NULL,
    target_type      VARCHAR(32)  NOT NULL,
    target_id        VARCHAR(256) NOT NULL,
    params_json      TEXT         NOT NULL,
    reason           VARCHAR(512),
    status           INTEGER      NOT NULL DEFAULT 1,
    error_message    VARCHAR(512),
    created_at       BIGINT       NOT NULL,
    completed_at     BIGINT,
    PRIMARY KEY (audit_id)
);
CREATE INDEX IF NOT EXISTS idx_ops_audit_created
    ON cheeseim_ops.ops_audit_log (created_at DESC);
CREATE INDEX IF NOT EXISTS idx_ops_audit_target
    ON cheeseim_ops.ops_audit_log (target_type, target_id, created_at DESC);

-- 2. 动态配置不可变版本表（status: 1=PUBLISHING, 2=PUBLISHED, 3=FAILED）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_runtime_config_version (
    module_key       VARCHAR(32)  NOT NULL,
    version          BIGINT       NOT NULL,
    snapshot_json    TEXT         NOT NULL,
    diff_json        TEXT         NOT NULL,
    status           INTEGER      NOT NULL DEFAULT 1,
    operator_name    VARCHAR(64)  NOT NULL,
    reason           VARCHAR(512) NOT NULL,
    created_at       BIGINT       NOT NULL,
    published_at     BIGINT,
    PRIMARY KEY (module_key, version)
);

-- 3. 消息内容过滤规则明细表（match_type: 1=KEYWORD, 2=REGEX；action: 1=BLOCK, 2=MARK）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_filter_rule (
    rule_id          VARCHAR(64)  NOT NULL,
    match_type       INTEGER      NOT NULL,
    pattern          TEXT         NOT NULL,
    action           INTEGER      NOT NULL,
    scope_type       INTEGER      NOT NULL DEFAULT 1,
    scope_value      VARCHAR(128),
    enabled          BOOLEAN      NOT NULL DEFAULT TRUE,
    operator_name    VARCHAR(64)  NOT NULL,
    updated_at       BIGINT       NOT NULL,
    PRIMARY KEY (rule_id)
);

-- 4. 过滤规则集发布版本历史表（status: 1=PUBLISHING, 2=PUBLISHED, 3=FAILED）
CREATE TABLE IF NOT EXISTS cheeseim_ops.ops_filter_rule_version (
    version          BIGINT       NOT NULL,
    rule_count       INTEGER      NOT NULL,
    regex_count      INTEGER      NOT NULL,
    snapshot_json    TEXT         NOT NULL,
    status           INTEGER      NOT NULL DEFAULT 1,
    operator_name    VARCHAR(64)  NOT NULL,
    reason           VARCHAR(512) NOT NULL,
    created_at       BIGINT       NOT NULL,
    published_at     BIGINT,
    PRIMARY KEY (version)
);
```

---

## 九、控制台视图与 REST API 契约（`/ops-api/v1`）

| 控制台一级视图（`apps/CheeseOps`） | 核心后端端点 | 说明 |
| --- | --- | --- |
| 1. 集群总览与连接分布 | `GET /overview`、`GET /connections/distribution` | 7 类服务存活/就绪矩阵、版本一致性、各网关连接与在线用户分布、Grafana/Kafka UI/Consul UI 快捷入口 |
| 2. 节点与生命周期 | `GET /nodes`、`GET /nodes/{nodeId}`、`PUT /nodes/{nodeId}/lifecycle`、`PUT /nodes/{nodeId}/log-level` | 查看节点详情与 Writer 积压、一键触发 `DRAINING` 平滑排空、带 TTL 临时日志调级 |
| 3. 队列、积压与 DLT | `GET /queues/lag`、`GET /queues/listeners`、`PUT /queues/listeners/{nodeId}/{id}/state`、`GET /dlt/{topic}/partitions/{p}`、`POST /dlt/redrive` | Kafka Lag/Time Lag + `inFlight` + Writer `oldest_age` 同屏展示；listener 暂停/恢复；DLT 摘要分页与单条受控重放 |
| 4. 动态配置与内容过滤 | `GET /runtime-config/schemas`、`GET /runtime-config/{module}/versions`、`POST /runtime-config/{module}/publish`、`POST /runtime-config/{module}/rollback/{v}`、`GET/POST/PUT/DELETE /filters/rules`、`POST /filters/publish`、`GET /filters/marked` | `@RuntimeTunable` 自动表单、JSON Diff、三态发布与节点收敛追踪、一键回滚、AC/RE2 过滤规则发布与 `MARK` 命中流查看 |
| 5. 诊断、轨迹与状态修复 | `GET /diagnose/users/{userId}`、`GET /diagnose/conversations/{convId}`、`GET /diagnose/messages/{msgId}`、`GET /traces/{msgId}`、`POST /state/evict` | 跨服务脱敏事实聚合、按需单消息耗时瀑布图、单实体缓存失效与单会话 `seq` 缓存安全驱逐 |
| 6. 操作审计 | `GET /audit` | 按时间、操作人、能力点与目标对象检索全部控制面写操作审计流水 |

---

## 十、端口、配置与告警规则清单

### 10.1 端口与网络绑定

- `ops-center`：HTTP `18090`、管理端口 `19090`，默认 `server.address=127.0.0.1`、`management.server.address=127.0.0.1`（可通过 `CHEESEIM_OPS_BIND_ADDRESS` 在 Compose 内网覆盖为内网 IP）。
- 7 个业务服务：管理端口 `19079`（`postdesk`）、`19080`（`postoffice`）、`19081`（`postmaster`）、`19082`（`postbox`）、`19083`（`postman`）、`19085`（`postbook`）、`19086`（`postdepot`），默认绑定 `127.0.0.1`（集群/容器环境绑定内网网卡），暴露 `health,info,prometheus` 与管理子上下文 `/ops/**`。
- `apps/CheeseOps`：本地开发 `npm run dev` 监听 `127.0.0.1:5180`，代理 `/ops-api` → `http://127.0.0.1:18090`。

### 10.2 Prometheus Recording & Alert Rules（入库 `distro/`）

在 `distro/` 预置 Prometheus 规则文件与更新后的 `docs/grafana/cheeseim-server.json`：
1. `CheeseImOnlineDeliveryRateLow`：5 分钟在线即时直推成功率 `< 99.5%` 持续 3 分钟。
2. `CheeseImE2ELatencyP99High`：`e2e_online_approx` P99 `> 500ms` 持续 5 分钟。
3. `CheeseImWriterOldestAgeHigh`：`max by (writer) (cheeseim_writer_backlog_oldest_age_milliseconds) > 5000` 持续 5 分钟（RPO 风险预警）。
4. `CheeseImKafkaTimeLagHigh`：任一主 Topic 消费组最老未消费滞留 `> 60s` 持续 5 分钟。
5. `CheeseImDltRecordCreated`：任一 `*.DLT` 分区 5 分钟内位点增长 `> 0`。
6. `CheeseImMarkOrTraceDropped`：`cheeseim_ops_mark_dropped_total` 或 `cheeseim_ops_trace_dropped_total` 5 分钟增量 `> 0`。

---

## 十一、精简分期与验收标准

| 阶段 | 交付范围 | 验收硬指标 |
| --- | --- | --- |
| **P0 底座与只读总览** | `OpsModuleEnum`；`NodeIdentityProvider` 下沉（带随机熵防冲突）；`ops-api` 与 `ops-agent`（`/ops/node`、带 TTL 动态日志级别、Consul `liveness` 静态注册、`all-in-one` 直连兼容）；`ops-center`（回环绑定、`schema-ops.sql` 审计表与版本表、复用 `DltOperations` 列表查询）；`apps/CheeseOps` 节点与连接总览壳；CI 增加 Java/Go/TS Proto 生成物同步校验 | 7 类服务与 `all-in-one` 在节点列表可见；同机起多个同类实例 `nodeId` 不冲突；Redis 短暂断连不触发 Consul 注销；`ops-center` 停机对业务零影响；`./gradlew check` 全绿 |
| **P1 生命周期与无损排空** | 扩展 `Subscription`（`pause`/`resume`/`inFlight`/`awaitInFlight`）与 `QueueListenerControl`（Kafka + Chronicle 双实现、Kafka Static Membership）；`LifecycleController`（`phase = MAX_VALUE - 50` 内部显式 8 步编排）；`SERVER_GOAWAY(38)`（`deadline_in_ms`）、同设备重连静默替换、排空期 `:5149` 返回 `REJECTED` 触发重查路由及五端重连实现 | Spring Context 停机顺序集成测试通过；暂停 listener 不触发 Kafka Rebalance；连接压测下触发排空，`≥ 95%` 连接在窗口内平滑迁移且消息零丢失、客户端零误清 Token |
| **P2 动态配置与内容过滤** | `@RuntimeTunable` 注解与反射 Schema 导出（接入多端登录/互踢下线策略、撤回窗口、富媒体限额、离线推送通道与舱壁、两级限流、应急降级等六组核心配置）；PG `PUBLISHING -> PUBLISHED / FAILED` 三态发布与启动对账；`MessageSendPipeline` AC 自动机 + RE2J（`≤ 200` 条）过滤引擎（`BLOCK` 释放 inbox、`MARK` 有界异步流）；单 Consul KV（`≤ 256KB`）规则下发 | 先写审计再执行 100% 覆盖；多端互踢策略与限流等配置变更 `60s` 内全节点收敛且支持一键回滚；`ops-center` 崩溃重启后自动完成未决版本对账；1 万条关键词下 1KB 文本匹配 `P99 < 200µs` 且同步路径零远程 I/O |
| **P3 链路观测、诊断与状态修复** | 主串行 7 段 + 并行 3 段 `nanoTime`/时间戳 Micrometer Histogram 埋点；`:5149` 直推帧透传 `gatewayRecvAtMs` 计算 `e2e_online_approx`；Prometheus Recording/Alert Rules 与 Grafana 业务/链路大盘；Kafka Lag + `inFlight` + Writer `oldest_age` 同屏视图；Web 单条受控 DLT redrive；6 服务只读 `DiagnosticsProvider`、按需单消息轨迹、单实体缓存与会话 `seq` 驱逐；复用 Go SDK 拨测脚本 | 注入单跳慢故障（PG 慢写 / 单网关阻塞 / 队列暂停）后可在分段耗时面板准确定位到具体 `stage`；单用户/会话/消息诊断零明文泄漏；驱逐会话 `seq` 缓存后新消息序号严格单调无重复 |
| **后置演进（按需立项）** | 扩展 `postdesk` `/api/server/**` 实现群禁言/单群限速/系统广播管理 UI；`ops-cli` 增加有界批量重放参数（`--max-records`/`--rate`/`--max-consecutive-failures`）；`PushProvider` 懒加载重构与推送沙盒；接入真实 RBAC 鉴权实现、多副本 HA、K8s 适配器与灰度泳道 | 按后续实际运营规模独立立项评估 |

### 关联文档同步清单（随各阶段代码提交同步更新）

1. `server/AGENTS.md`：登记 `:ops-api`、`:ops-agent`、`:ops-center` 模块与依赖矩阵，说明管理端口新增 `/ops/**` 内网端点及 DLT 双入口规则。
2. `docs/DLT_RUNBOOK.md`：补充 `ops-center` Web 单条受控 redrive 与 `ops-cli` 共享 `DltOperations` / `im_dlt_redrive_audit` 的边界说明。
3. `docs/OBSERVABILITY.md`：登记新增业务送达率、主串行/并行分段耗时与 `e2e_online_approx` 指标目录。
4. `docs/PROTOCOL.md`、`server/services/postoffice/docs/TCP_PROTOCOL.md`、`apps/CheeseDesk/protocol/ipc_v1.md`：P1 落地时登记 `SERVER_GOAWAY(38)`、`deadline_in_ms` 与客户端迁移语义。
5. `docs/INDEX.md`：登记本设计文档与新增模块 `ARCH.md`。

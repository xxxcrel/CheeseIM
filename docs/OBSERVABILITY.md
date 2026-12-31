# CheeseIM 服务端可观测性

> 状态：权威。主链路 Micrometer 指标与 Grafana 模板说明。

## 指标

所有指标使用 `cheeseim.*` 前缀，不包含 userId、conversationId、messageId 等高基数标签。

| 指标 | 主要标签 | 含义 |
| --- | --- | --- |
| `cheeseim_queue_publish_total` / `cheeseim_queue_publish_latency_seconds` | backend, topic, result | Kafka/Chronicle 发布结果与 broker/append 延迟 |
| `cheeseim_ingress_batch_total` / `cheeseim_ingress_batch_latency_seconds` | result | ingress 批处理结果与延迟 |
| `cheeseim_ingress_messages_total` | result | ingress 消息吞吐 |
| `cheeseim_gateway_connections` | state | 网关当前总连接数与在线用户数（`total` / `online_users`） |
| `cheeseim_gateway_event_total` | event | 网关关键事件计数（`heartbeat_fastpath` / `auth_timeout` / `outbound_unwritable` / `business_queue_full` / `send_prepare_queue_full` / `send_prepare_queue_timeout` / `status_batch_queue_full` / `status_batch_queue_timeout` / `permission_batch_queue_full` / `permission_batch_queue_timeout` 等） |
| `cheeseim_gateway_direct_push_total` / `cheeseim_gateway_direct_push_latency_seconds` | result | 网关直连推流（`:5149`）结果与延迟（`delivered` / `no_conn` / `unwritable` / `rejected` / `failed` / `fallback`） |
| `cheeseim_postmaster_push_by_target_total` / `cheeseim_postmaster_push_by_target_latency_seconds` | target_node, result | postmaster 按目标网关统计在线直推结果与延迟 |
| `cheeseim_postmaster_online_delivery_queue_depth` / `cheeseim_postmaster_online_delivery_queue_capacity` | — | postmaster 在线投递分片微批队列当前总积压与总容量水位 |
| `cheeseim_postoffice_cleanup_queue_depth` / `cheeseim_postoffice_cleanup_queue_capacity` | — | postoffice 断连远端批清理分片队列当前总积压与总容量水位 |
| `cheeseim_postoffice_cleanup_batch_total` / `cheeseim_postoffice_cleanup_items_total` / `cheeseim_postoffice_cleanup_batch_latency_seconds` | kind | postoffice 断连批清理批次数、清理条目数与单批耗时（`route` / `lease`） |
| `cheeseim_gateway_business_executor_queue` | stat | 业务执行器分片队列积压与容量（`total` / `max_shard` / `capacity`） |
| `cheeseim_gateway_send_prepare_queue` | stat | 网关 `send-prepare` 线程池有界队列积压与容量（`queued` / `capacity`） |
| `cheeseim_gateway_send_prepare_wait_seconds` | — | 网关 `send-prepare` 线程池排队等待耗时直方图（超 `send-prepare-max-wait-ms` 触发过载熔断） |
| `cheeseim_gateway_status_batcher_queue` | kind, stat | 网关状态回执微批聚合队列积压与容量（`kind=delivery\|read`，`stat=queued\|capacity`） |
| `cheeseim_gateway_status_batcher_inflight` | kind | 网关状态回执当前在途批量 RPC 并发数（`kind=delivery\|read`） |
| `cheeseim_gateway_status_batch_total` / `cheeseim_gateway_status_batch_items_total` / `cheeseim_gateway_status_batch_latency_seconds` | kind | 网关状态回执微批 RPC 执行批次数、合并条目数与单批耗时（`kind=delivery\|read`） |
| `cheeseim_gateway_permission_batcher_queue` | stat | 网关单聊发送权限微批聚合队列积压与容量（`stat=queued\|capacity`） |
| `cheeseim_gateway_permission_batcher_inflight` | — | 网关单聊发送权限当前在途批量 RPC 并发数 |
| `cheeseim_gateway_permission_batch_total` / `cheeseim_gateway_permission_batch_items_total` / `cheeseim_gateway_permission_batch_latency_seconds` | — | 网关单聊发送权限微批 RPC 执行批次数、合并条目数与单批耗时 |
| `cheeseim_gateway_eventloop_pending_tasks` / `cheeseim_gateway_eventloop_workers` | transport | Netty EventLoop 待处理任务数与工作线程数 |
| `cheeseim_netty_memory_used_bytes` | type | Netty 堆内/堆外池化内存占用（`direct` / `heap`） |
| `cheeseim_online_route_lookup_total` | result | hit/miss/stale |
| `cheeseim_delivery_dedup_claim_total` | status | acquired/delivered/in_progress/unavailable |
| `cheeseim_read_advance_total` | result | advanced/unchanged/invalid/not_found |
| `cheeseim_writer_operation_total` | writer, result | fallback/retry/drop |
| `cheeseim_writer_backlog_depth` | writer, state | read/delivery write-behind 的 queued/inflight 数量 |
| `cheeseim_writer_backlog_oldest_age_milliseconds` | writer, state | 最老 queued/inflight 更新的实时等待时长；依赖卡死后仍持续增长 |
| `cheeseim_typing_signal_total` | result | dispatched/suppressed/rejected/disabled |
| `cheeseim_offline_push_total` / `cheeseim_offline_push_latency_seconds` | provider, result | 厂商推送尝试、结果和延迟 |
| `cheeseim_dlt_operation_total` / `cheeseim_dlt_operation_latency_seconds` | operation, topic, result | DLT 摘要查询与单条 redrive 的结果、耗时 |
| `cheeseim_api_rate_limit_total` | result | API 限流 allowed/rejected/unavailable；unavailable 表示 Redis fail-open |
| `cheeseim_api_auth_total` | result | HTTP 无状态 IM Token 鉴权结果 |
| `cheeseim_cache_invalidation_backlog_depth` / `cheeseim_cache_invalidation_backlog_oldest_age_milliseconds` | — | 提交后缓存失效补偿积压深度与最老等待时长 |
| `cheeseim_chat_send_total` | result | 发送请求最终结果，含 `accepted` / `timeout` / `queue_failed` / `internal_error` / `rejected` / `permission_denied` / `invalid_param` / `content_blocked` |
| `cheeseim_chat_send_first_accepted_total` | — | 首次业务受理计数，幂等复用结果仅计入请求结果 |
| `cheeseim_message_stage_latency_seconds` | `stage`, `chat_type` | 消息全链路分段耗时直方图（含在线近似端到端 `e2e_online_approx`，截至网关写出） |
| `cheeseim_message_stage_samples_total` | `stage`, `result` | 分段样本结果，`e2e_online_approx` 按 `valid` / `missing` / `clock_skew` / `failed` 计数 |
| `cheeseim_content_filter_total` | `action`, `rule_type` | 网关侧消息内容过滤命中计数（`BLOCK` / `MARK`，Aho-Corasick 与 RE2J） |
| `cheeseim_ops_node_drain_state` | `module` | 业务节点生命周期排空状态（`SERVING` / `DRAINING` / `STOPPING`） |

### 标签基数约束与热点定位

- **低基数原则**：Prometheus 指标标签仅限服务、主题、分段、消息类型、结果等低基数维度，严禁将 `conversationId`、`userId`、`messageId` 等高基数标识写入常规指标标签，防止时序基数爆炸。
- **热点定位**：单会话锁竞争或热点群排查使用采样日志与内存有界 Top-K 统计，不靠高基数标签聚合。
- **性能排障**　对照 `gateway_ingress`、`history_persist`、`postmaster_orchestrate` 和 Kafka 分区积压。`delivery_queue_wait` 统计从消息创建（缺失时取网关接收时间）到投递处理的间隔，包含此前的入站处理与持久化时间。

## Grafana 与 Prometheus 规则

- **主链路基础面板**：导入 [`docs/grafana/cheeseim-server.json`](grafana/cheeseim-server.json)。
- **业务质量与流转链路运维面板**：导入 [`distro/grafana/cheeseim-ops-overview.json`](../distro/grafana/cheeseim-ops-overview.json)。
- **Prometheus 规则**：加载 [`distro/prometheus/cheeseim-recording-rules.yml`](../distro/prometheus/cheeseim-recording-rules.yml)（合法请求受理率、首次受理速率、在线直推成功率、分段延迟与样本结果）与 [`distro/prometheus/cheeseim-alert-rules.yml`](../distro/prometheus/cheeseim-alert-rules.yml)（直推成功率、E2E P99、在线延迟样本缺失、Writer RPO、Kafka Lag、DLT 与标记线索丢弃）。
- **运维管理控制台（CheeseOps）**：通过内网 `ops-center`（`127.0.0.1:18090`）+ `CheeseOps`（`127.0.0.1:5180`）聚合集群拓扑、监听端口、动态配置、内容过滤、实体诊断与审计日志，设计见 [`server/docs/architecture/OPS_CENTER.md`](../server/docs/architecture/OPS_CENTER.md)。

## 受理与端到端样本

`postmaster_orchestrate` 包含持久消息的 `history_persist`。后者覆盖 `commitBatch` 的事务内定序和写入，不能重复累加。受理正常但在线延迟上升时，联合检查 INGRESS 积压、历史库锁等待和投递队列等待。详见[分段耗时](../server/docs/architecture/OPS_CENTER.md#72-消息分段耗时)。

- `gatewayRecvAtMs` 由服务器在网关解码后、排队前采集，发送管线补充缺失时间。INGRESS、DELIVERY 使用内部 `queue.proto` 的 `ProtoQueueMessage`（`ProtoMessage msg`、`int64 gateway_recv_at_ms`、`int64 membership_version`、`string payload_fingerprint`），GROUP_FANOUT 使用 JSON 原字段，网关直推帧使用已有字段。缺失或非正数时间计入缺失样本。客户端协议与发送指纹独立于该字段。

- 合法请求受理率覆盖进入 `MessageSendPipeline` 的请求，以 `accepted` 为分子，分母包含 `accepted`、`timeout`、`queue_failed`、`internal_error`、`rejected`。网关在进入发送管线前拒绝的请求通过客户端请求结果单独核账。无合法请求样本时受理率无值。全部合法请求失败时受理率为 0。
- 首次业务受理速率与请求受理率分别展示。端侧真实送达验收使用隔离压测设备收到消息的身份集合。
- 在线近似端到端耗时仅统计 `valid` 样本，样本面板同步展示缺失、时钟倒退与失败。存在在线投递活动且连续三分钟无有效样本时触发告警。

## 健康端点

六个独立服务显式启用 Actuator 和 Prometheus：`postdesk` 使用 `19079`，`postoffice` `19080`，
`postmaster` `19081`，`postman` `19082`，`postbook` `19085`，`postdepot` `19086`
（与 Dubbo `20880–20885` 按模块尾号对应）。只开放 health/info/prometheus，
健康详情默认隐藏。

- `/actuator/health/liveness`：只看 JVM/Spring 可用状态，中间件故障不能触发全副本重启；
- `/actuator/health/readiness`：按模块实际依赖收敛——`postdesk`、`postoffice`、`postman`（`enabled-domains: none`）仅检查 `readinessState,redis`；`postbook`、`postdepot`、`postmaster` 检查 `readinessState,storage,redis`，失败时停止接收新流量；
- `/actuator/prometheus`：供内网 Prometheus 抓取，不得暴露公网。

Kafka 客户端当前没有统一 Actuator health contributor；Kafka 可用性仍以 producer failure、
consumer lag、DLT 和 broker exporter 告警为主，后续补 AdminClient readiness 时必须设置严格超时，
不能在每次 probe 创建新 client。

## write-behind RPO 告警

`read_seq` 与 `delivery_seq` 同时上报 queued 与 inflight。depth 用于判断积压规模，
oldest age 才是灾备 RPO 的主要代理指标；只看队列长度会漏掉单次主存储写入长时间卡住的情况。
建议先以以下 PromQL 建立预警，再用容量压测校准阈值：

```promql
max by (writer) (cheeseim_writer_backlog_oldest_age_milliseconds) > 5000
```

持续 5 分钟超过 5 秒先告警，不自动重启 Pod。主存储（PostgreSQL）故障时重启会丢失进程内 write-behind，
应先摘除写流量、确认主存储状态与 writer oldest age，再决定 drain 或故障切换。
`cheeseim_writer_operation_total{result=~"shutdown_timeout|shutdown_interrupted|shutdown_drop|drop|sync_failed"}`
任一增长都需要人工处置。

postbook 与 postmaster Helm 默认给 120 秒 termination grace、15 秒 preStop，其中 writer 最多等待
30 秒让已取出的批次完成，再 drain 队列。该值是保护基线，不是容量证明；演练需记录 shutdown 前
depth/age、退出耗时与最终失败计数，再决定是否调整队列容量、存储 timeout 或 grace period。

Helm Chart 可选生成 ServiceMonitor 与 PrometheusRule，默认关闭。只有集群已安装 Prometheus Operator
CRD 时才启用，并用 `additionalLabels` 对齐目标 Prometheus 的 rule/serviceMonitor selector。
内置规则覆盖 writer oldest-age warning/critical 和明确持久化失败，查询限定到 release namespace；
NetworkPolicy 的 monitoring namespace selector 也必须与实际 Prometheus namespace 一致。

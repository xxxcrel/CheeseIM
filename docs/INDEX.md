# CheeseIM 文档地图

> 全仓文档唯一入口。所有模块事实归各自 `ARCH.md`，阶段方案和验收记录按原版本归档。
> 与代码冲突时以代码为准。

## 一、入口与通用 AI 开发规范

| 路径 | 说明 |
| --- | --- |
| `README.md` | 项目入口、架构概览、快速开始与测试命令 |
| `README.en.md` | 英文版，与 `README.md` 同步维护 |
| `start.py` | [本地快捷启动](DEPLOYMENT.md#快捷启动)：三种服务端模式、ops-center 与 Web、TUI、桌面客户端 |
| `AGENTS.md` | 通用 AI 开发规范总入口（跨语言硬约束、命名、协作与验证） |
| `server/AGENTS.md` | Java 服务端开发约束、模块依赖与配置矩阵 |
| `sdks/go/AGENTS.md` | Go SDK 开发约束与协议对齐规范 |
| `sdks/ts/AGENTS.md` | TypeScript SDK（`@cheeseim/sdk`，Browser & Node.js）开发约束与验证命令 |
| `sdks/ts/README.md` | TypeScript SDK 模块说明与 Browser / Node.js 使用指南 |
| `apps/CheeseBox/AGENTS.md` | CheeseBox TUI 开发约束 |
| `docs/INDEX.md` | 本文件，全仓文档地图 |
| `docs/assets/cheeseim-architecture.svg` | README 服务总览中文自包含矢量图源（`cheeseim-architecture.html` 为双语离线预览页） |
| `docs/assets/cheeseim-architecture.en.svg` | README 服务总览英文自包含矢量图源，与中文版同步维护 |
| `docs/assets/demo/` | README 与官网演示截图（CheeseDesk / CheeseWeb / CheeseBox / CheeseOps） |
| `website/README.md` | CheeseIM GitHub Pages 开发者文档站工程（Docusaurus 3 + React + TypeScript + MDX）与资产映射 |
| `website/i18n/en/docusaurus-plugin-content-docs/current/` | 开发者文档英文版，含网关线程与心跳、发送管道、送达、撤回与错误码契约 |
| `website/scripts/check-translations.mjs` | 文档构建前的英文页面、侧栏分类与界面翻译键检查 |
| `website/src/theme/DocItem/TOC/Desktop/index.tsx` | 桌面文档目录折叠与布局切换 |
| `website/design/reading-layouts.html` | 消息生命周期双语排版预览，含长文阅读、图文对照与协议速查三种布局 |

## 二、架构评估、存储、压测与协议

| 路径 | 说明 |
| --- | --- |
| `server/docs/architecture/ASSESSMENT.md` | [七服务边界、消息确认与恢复、容量目标及待验项](../server/docs/architecture/ASSESSMENT.md) |
| `server/docs/architecture/SERVER_DESIGN_PLAN.md` | [服务端源码设计与演进执行单](../server/docs/architecture/SERVER_DESIGN_PLAN.md)（待实施，含 20 张任务卡、100 项复核和验证命令） |
| `server/docs/architecture/ERROR_HANDLING_PLAN.md` | [错误码、客户端国际化与日志实施单](../server/docs/architecture/ERROR_HANDLING_PLAN.md)（已落地，保留契约表与验收证据） |
| `contracts/errors/error-codes.json` | 跨语言公共错误码契约真源（由 `:common-api:exportErrorCatalog` 导出，同步至 Go/TS SDK 与四端应用） |
| `website/docs/reference/error-codes.mdx` | 公共错误码、HTTP 状态映射与 `ErrorAction` 恢复契约参考手册 |
| `formal/README.md` | [TLA+ 运行入口](../formal/README.md) · [单聊入站提交、重放与发布模型及反例](../formal/ingress/README.md) |
| `server/docs/architecture/STORAGE.md` | 存储扩展架构（SPI 与端口边界）、PostgreSQL 主实现（分区/Citus/PgBouncer）及 MySQL/Mongo 扩展 |
| `server/docs/architecture/MEDIA_STORAGE.md` | 媒体与对象存储架构设计（`ObjectStorageProvider` SPI、`postdepot`、零 RPC 网关验签与下载鉴权） |
| `server/docs/architecture/OPS_CENTER.md` | 运维管理中心架构设计（开发期版：`ops-center` / `ops-agent` / `CheeseOps`、`SERVER_GOAWAY` 无损排空、`@RuntimeTunable` 动态配置、过滤引擎、分段耗时观测与 DLT 治理） |
| `server/docs/architecture/BENCHMARKS.md` | [重构后 1 万 TCP 复测](../server/docs/architecture/BENCHMARKS.md#tcp-940bb8c7)、1w TCP PostgreSQL 17、6 微服务 MongoDB、分布式集群 Chaos 与[批量分号和历史持久化对照](../server/docs/architecture/BENCHMARKS.md#batch-write)、[PostgreSQL 热点竞争与百万行查重](../server/docs/architecture/BENCHMARKS.md#pg-contention) |
| `docs/PROTOCOL.md` | TCP/WS 与 HTTP 控制面边界、共享模型与送达 ACK 契约 |
| `server/services/postoffice/docs/TCP_PROTOCOL.md` | TCP/WS Protobuf 长连接 wire 协议与帧限制 |
| `server/common/common-api/src/main/proto/message_protocol.proto` | 客户端长连接与控制面唯一 Protobuf 源 |
| `server/common/common-api/src/main/proto/queue.proto` | INGRESS / DELIVERY 内部消息封装、网关时间、成员版本与载荷指纹 |
| `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/protocol/QueueMessageMapper.java` | 内部队列消息转换、网关接收时间编码；回归覆盖 `QueueMessageMapperTest` 和 `IngressMessagePublisherTest` |

## 三、Java 服务端模块事实快照与核心设计（`ARCH.md` / `docs/DESIGN.md`）

| 模块 | 快照文档 | 核心设计文档 | 职责 |
| --- | --- | --- | --- |
| `postdesk` | `server/services/postdesk/ARCH.md` | `server/services/postdesk/docs/DESIGN.md` | 前台柜台：独立 HTTP 入口、验签后两级限流、展示分片聚合与全量禁重试 Dubbo consumer |
| `postbook` | `server/services/postbook/ARCH.md` | `server/services/postbook/docs/DESIGN.md` | 名录账簿：用户、好友、黑名单、群、会话增量同步、送达/已读高水位与权限分离模型 |
| `postdepot` | `server/services/postdepot/ARCH.md` | `server/docs/architecture/MEDIA_STORAGE.md` | 包裹仓：对象存储封装（S3 / Local）、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理 |
| `postoffice` | `server/services/postoffice/ARCH.md` | `server/services/postoffice/docs/DESIGN.md` | TCP/WS 网关、三池隔离（独立 `authExecutor`）、在线路由（600s TTL）与本地异步发送 |
| `postbox` | `server/services/postbox/ARCH.md` | `server/services/postbox/docs/DESIGN.md` | 独立离线推送服务（零 DB 依赖、纯 Redis 状态机、按厂商隔离并发与 OEM 路由） |
| `postmaster` | `server/services/postmaster/ARCH.md` | `server/services/postmaster/docs/DESIGN.md` | 历史事务内批量定序与 `commitBatch` 原子持久化、`INGRESS` 跨会话批处理、已提交读视图、普通群写扩散与超级群游标轮转提示 |
| `postman` | `server/services/postman/ARCH.md` | `server/services/postman/docs/DESIGN.md` | 纯内网多通道合帧直推、AIMD 分离熔断、控制事件分片批补偿与失败目标定向重投 |
| `common-api` | `server/common/common-api/ARCH.md` | — | 跨模块领域模型、RPC 契约、事件、枚举与 Protobuf 源 |
| `common-core` | `server/common/common-core/ARCH.md` | — | 共享 port/model、无状态 `ConversationSeqAllocator` 与核心不变量 |
| `infra-queue` | `server/infra/infra-queue/ARCH.md` | `server/infra/infra-queue/docs/DESIGN.md` | Kafka（`CooperativeStickyAssignor`）/ Chronicle 队列运行时、单条毒消息隔离与 `.DLT` |
| `infra-state` | `server/infra/infra-state/ARCH.md` | `server/infra/infra-state/docs/DESIGN.md` | Redis Cluster 零 `CROSSSLOT` 批执行、键空间容量模型、single-flight 缓存与集群守卫 |
| `storage-jdbc` | `server/infra/storage-jdbc/ARCH.md` | 见 `STORAGE.md` | 关系型存储共享内核（jOOQ DDL 代码生成、`SqlDialect` SPI、保留期调度与共享 TCK） |
| `storage-postgres` | `server/infra/storage-postgres/ARCH.md` | 见 `STORAGE.md` | **PostgreSQL 主实现**：方言、30 表 DDL（25 业务 + 5 历史）、32 路分区/Citus 与自动装配 |
| `storage-mysql` | `server/infra/storage-mysql/ARCH.md` | 见 `STORAGE.md` | MySQL 8.0+ 扩展方言适配器、DDL 与自动装配 |
| `storage-mongo` | `server/infra/storage-mongo/ARCH.md` | 见 `STORAGE.md` | MongoDB 扩展双域适配器（业务与分块历史） |
| `bootstrap-all` | `server/runtime/bootstrap-all/ARCH.md` | — | 单 JVM 开发联调装配（Chronicle + injvm） |
| `ops-cli` | `server/runtime/ops-cli/ARCH.md` | — | 独立 Kafka DLT 查询与受控单条 redrive 工具 |

## 四、客户端与联调

| 路径 | 说明 |
| --- | --- |
| `docs/CLIENT_RUNBOOK.md` | Go SDK / CheeseBox / CheeseDesk / CheeseWeb 联调与双端 E2E 手册 |
| `apps/CheeseBox/README.md` | CheeseBox TUI 使用指南与命令说明 |
| `apps/CheeseBox/arch.md` | CheeseBox TUI 架构与本地状态边界 |
| `apps/CheeseDesk/README.md` | CheeseDesk 桌面端运行、环境变量与构建说明 |
| `apps/CheeseDesk/AGENTS.md` | CheeseDesk 桌面端开发约束与验证命令 |
| `apps/CheeseDesk/arch.md` | CheeseDesk（Go Core + Wails v3 + `@cheeseim/ui` 跨平台桌面端）轻内存架构与存储边界 |
| `apps/CheeseDesk/protocol/ipc_v1.md` | CheeseDesk 本地 Unix Domain Socket NDJSON IPC v1 协议契约 |
| `apps/CheeseWeb/README.md` | CheeseWeb 浏览器端运行、Vite 代理、环境变量与构建说明 |
| `apps/CheeseWeb/AGENTS.md` | CheeseWeb Web 客户端开发约束与验证命令 |
| `apps/CheeseWeb/arch.md` | CheeseWeb（React 19 + TS + WebSocket Binary Protobuf）架构与设计边界 |
| `apps/CheeseWeb/DESIGN_SYSTEM.md` | CheeseWeb 舞台扩展与设计系统规范（核心令牌与共享组件归口至 `@cheeseim/ui`） |
| `apps/CheeseOps/package.json` | CheeseOps 运维管理控制台前端（React 19 + TS + Vite，监听 `127.0.0.1:5180` 代理至 `ops-center`） |
| `apps/shared/cheese-ui/DESIGN_SYSTEM.md` | `@cheeseim/ui` 跨端设计系统规范（Warm Alabaster / Obsidian Optics 令牌与 Web/全平台桌面端复用契约） |

## 五、部署、观测、运维与压测

| 路径 | 说明 |
| --- | --- |
| `docs/DEPLOYMENT.md` | all-in-one / standalone / cluster 部署矩阵与端口说明 |
| `docs/OBSERVABILITY.md` | Micrometer `cheeseim_*` 指标目录与 Grafana 面板说明 |
| `docs/DLT_RUNBOOK.md` | Kafka DLT 摘要查询、受控 redrive 与审计处置手册 |
| `docs/DISASTER_RECOVERY.md` | PostgreSQL（主存储）/ Redis / Kafka / Consul 分级灾备与恢复边界 |
| `distro/helm/cheeseim/README.md` | 七服务 Helm Chart 部署、Secret 边界与 NetworkPolicy |
| `distro/postgres/schema-business.sql` | PostgreSQL 业务存储全量 25 张表、索引与热点表 HOT 更新调优脚本 |
| `distro/postgres/schema-history.sql` | PostgreSQL 消息历史 5 张表（含 `im_conversation_sequence`）建表与索引脚本 |
| `distro/postgres/schema-ops.sql` | PostgreSQL `cheeseim_ops` 运维控制面 4 张核心表建表脚本（兼容 H2 PostgreSQL 模式） |
| `distro/prometheus/cheeseim-recording-rules.yml` | Prometheus 业务受理率、直推成功率、阶段耗时与样本 Recording Rules |
| `distro/prometheus/cheeseim-alert-rules.yml` | Prometheus 核心告警规则（在线直推成功率、E2E P99、在线样本缺失、Writer RPO、Kafka Lag、DLT、线索丢弃） |
| `distro/grafana/cheeseim-ops-overview.json` | Grafana 预置业务质量与集群流转链路总览面板 |
| `distro/postgres/schema-history-partitioned.sql` | 百万 DAU PostgreSQL 声明式 32 路 HASH 分区消息历史脚本 |
| `distro/postgres/citus-sharding.sql` | PostgreSQL Citus 水平分片共置分布脚本 |
| `distro/postgres/pgbouncer.ini` | PostgreSQL 生产级 PgBouncer Transaction Pooling 配置模板 |
| `distro/mysql/schema-business.sql` | MySQL 8.0+ 扩展业务表与索引脚本 |
| `distro/mysql/schema-history.sql` | MySQL 8.0+ 扩展消息历史与索引脚本 |
| `distro/mysql/schema-history-partitioned.sql` | MySQL 8.0+ 声明式 32 路 KEY 分区消息历史脚本 |
| `distro/mongo/README.md` | MongoDB 扩展分片迁移（`enable-im-sharding.js`）说明 |
| `server/perf/README.md` | k6 长连接容量压测与多节点 chaos 验证手册 |
| `server/perf/k6/verify-summary.test.mjs` | WS 设备集合对账与异常样本回归 |
| `server/perf/tcp-1w/README.md` | WSL 1w TCP 双模式（`bootstrap-all` vs 微服务）压测手册与 Go 压测器入口 |
| `server/perf/tcp-loadgen/runner_test.go` | TCP 压测器设备会话水位、回执处理及消息身份核账回归 |

## 六、历史归档

现行设计和待验项见[架构评估](../server/docs/architecture/ASSESSMENT.md)。

<details>
<summary>消息链路重构、专项复验与旧版容量计划</summary>

| 文档 | 状态 | 原版本范围 |
| --- | --- | --- |
| [CONVERGENCE](../server/docs/architecture/archive/CONVERGENCE.md) | 过程 | 收敛方案与对照实验 |
| [MESSAGE_CONVERGENCE_PLAN](../server/docs/architecture/archive/MESSAGE_CONVERGENCE_PLAN.md) | 过程 | 发送身份与历史事务交付及复测记录 |
| [MILLION_DAU_REMEDIATION](../server/docs/architecture/archive/MILLION_DAU_REMEDIATION.md) | 过程 | 原链路整改计划与验收矩阵，集群容量仍待验收 |
| [P0_01_ACCEPTANCE_REVIEW](../server/docs/architecture/archive/P0_01_ACCEPTANCE_REVIEW.md) | 过程 | 入站消费位点专项验收 |
| [P0_02_IMPLEMENTATION](../server/docs/architecture/archive/P0_02_IMPLEMENTATION.md) | 过程 | 会话创建与删除重放专项实施 |
| [P0_02_ACCEPTANCE_REVIEW](../server/docs/architecture/archive/P0_02_ACCEPTANCE_REVIEW.md) | 过程 | 会话恢复与续扫专项复验 |

</details>

## 维护规则

1. 新增 `.md` 必须登记到本文对应章节；不再保留重复 README、早期未落地草案或工具专属 AI 文档。
2. 模块实现变化同步更新对应 `ARCH.md`；架构级瓶颈与路线变化同步更新 `ASSESSMENT.md`。
3. `README.md` 与 `README.en.md` 同步维护。

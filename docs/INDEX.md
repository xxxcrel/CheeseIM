# CheeseIM 文档地图

> 全仓文档唯一入口。所有模块事实归各自 `ARCH.md`，不再保留早期草案、重复 README 或工具专属 AI 提示词。
> 与代码冲突时以代码为准。

## 一、入口与通用 AI 开发规范

| 路径 | 说明 |
| --- | --- |
| `README.md` | 项目入口、架构概览、快速开始与测试命令 |
| `README.en.md` | 英文版，与 `README.md` 同步维护 |
| `AGENTS.md` | 通用 AI 开发规范总入口（跨语言硬约束、命名、协作与验证） |
| `server/AGENTS.md` | Java 服务端开发约束、模块依赖与配置矩阵 |
| `sdks/go/AGENTS.md` | Go SDK 开发约束与协议对齐规范 |
| `apps/CheeseBox/AGENTS.md` | CheeseBox TUI 开发约束 |
| `docs/INDEX.md` | 本文件，全仓文档地图 |
| `docs/assets/cheeseim-architecture.svg` | README 服务总览中文自包含矢量图源（`cheeseim-architecture.html` 为双语离线预览页） |
| `docs/assets/cheeseim-architecture.en.svg` | README 服务总览英文自包含矢量图源，与中文版同步维护 |
| `docs/assets/demo/` | README 多端客户端演示截图（CheeseDesk / CheeseWeb / CheeseBox） |

## 二、架构评估、协议与修复账本

| 路径 | 说明 |
| --- | --- |
| `server/docs/architecture/ASSESSMENT.md` | 服务端架构评估、百万级连接瓶颈分析与演进路线 |
| `server/docs/architecture/MILLION_SCALE_REDESIGN.md` | （已归档/已落地）百万级连接重设计架构文档、分层验收标准与实现 Review |
| `server/docs/architecture/POSTBOX_RESHAPE_AND_HARDENING_PLAN.md` | （已归档/已落地）`postbox` 离线推送独立化重塑与百万并发热路径加固改造方案（Phase 1–5，含 Phase 1–4 实测结果） |
| `server/docs/architecture/NEXT_STAGE_BOTTLENECK_OPTIMIZATION_PLAN.md` | （已归档/已落地）Phase 6 瓶颈优化设计方案（`postmaster-ingress` 整批流水线、接入去阻塞、直推多连接批帧与多节点压测） |
| `server/docs/architecture/PERFORMANCE_OPTIMIZATION_EVOLUTION.md` | （已归档/已落地）服务端四轮性能瓶颈优化演进记录、根因剖析与 1w TCP 同口径实测对比 |
| `server/docs/architecture/STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md` | 存储架构同构收敛、同构物理拆库、JDBC 并发/DDL 加固与历史冷热分层设计方案 |
| `server/docs/architecture/MILLION_DAU_TRANSFORMATION_DESIGN.md` | 百万 DAU 架构改造详细设计（12 项 P0 / 7 项 P1 瓶颈与 Phase 1–3 分阶段改造及进度账本） |
| `server/docs/architecture/CODE_SIMPLIFICATION_DESIGN.md` | 服务端架构精简与减法设计方案（保留百万并发护城河、消除双轨与重复原语、面向千万 DAU 扩展路径） |
| `server/docs/architecture/OPTIMIZATION_PATH_AND_BENCHMARKS.md` | 服务端近期优化演进路径（存储收敛、百万 DAU 全链路加固、代码减法）与 1w TCP + PostgreSQL 17 实测报告 |
| `docs/review-remediation-plan-2026-09-30.md` | 源码审查修复任务（R01–R25 / V / M）验收标准与执行状态 |
| `docs/PROTOCOL.md` | TCP/WS 与 HTTP 控制面边界、共享模型与送达 ACK 契约 |
| `server/services/postoffice/docs/TCP_PROTOCOL.md` | TCP/WS Protobuf 长连接 wire 协议与帧限制 |
| `server/common/common-api/src/main/proto/message_protocol.proto` | 客户端长连接与控制面唯一 Protobuf 源 |

## 三、Java 服务端模块事实快照（`server/*/*/ARCH.md`）

| 模块 | 文档 | 职责 |
| --- | --- | --- |
| `api-server` | `server/services/api-server/ARCH.md` | 独立 HTTP 入口、Controller/Facade、无状态 IM Token 鉴权、S2S 管理面与显式 Dubbo consumer |
| `business` | `server/services/business/ARCH.md` | 用户、好友、黑名单、群、会话、访问权限与同步模型 |
| `postoffice` | `server/services/postoffice/ARCH.md` | TCP/WS 网关、连接生命周期、在线路由、本地异步发送接入与本地投递 |
| `postbox` | `server/services/postbox/ARCH.md` | 独立离线推送服务（5 厂商 SDK 适配、推送状态机、设备 Token 与失败补偿） |
| `postmaster` | `server/services/postmaster/ARCH.md` | seq 分配、ingress 编排、历史块持久化与查询、S2S `MessageSender`、群 fanout 与撤回 |
| `postman` | `server/services/postman/ARCH.md` | 纯内网在线投递调度、批量直推、离线事件转发与控制事件补偿 |
| `common-api` | `server/common/common-api/ARCH.md` | 跨模块领域模型、RPC 契约、事件、枚举与 Protobuf 源 |
| `common-core` | `server/common/common-core/ARCH.md` | 共享 port/model、序列状态机与核心不变量 |
| `infra-queue` | `server/infra/infra-queue/ARCH.md` | Kafka / Chronicle 队列运行时与 DLT 实现 |
| `infra-state` | `server/infra/infra-state/ARCH.md` | Redis 状态、缓存、seq 与撤销态运行时 |
| `storage-mongo` | `server/infra/storage-mongo/ARCH.md` | MongoDB 业务与消息历史双域存储适配器（默认引擎，按 `enabled-domains` 条件装配） |
| `storage-jdbc` | `server/infra/storage-jdbc/ARCH.md` | 关系型存储共享内核（jOOQ DDL 代码生成与 DSL、`SqlDialect` SPI、JDBC 历史与全量业务实现、保留期调度、事务执行器与共享 TCK） |
| `storage-postgres` | `server/infra/storage-postgres/ARCH.md` | PostgreSQL 存储方言、历史/业务建表脚本与条件自动装配 |
| `storage-mysql` | `server/infra/storage-mysql/ARCH.md` | MySQL 8.0+ 存储方言、历史/业务建表脚本与条件自动装配 |
| `bootstrap-all` | `server/runtime/bootstrap-all/ARCH.md` | 单 JVM 开发联调装配（Chronicle + injvm） |
| `ops-cli` | `server/runtime/ops-cli/ARCH.md` | 独立 Kafka DLT 查询与受控单条 redrive 工具 |

## 四、客户端与联调

| 路径 | 说明 |
| --- | --- |
| `docs/client-runbook.md` | Go SDK / CheeseBox 与服务端联调及双端 E2E 手册 |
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
| `apps/shared/cheese-ui/DESIGN_SYSTEM.md` | `@cheeseim/ui` 跨端设计系统规范（Warm Alabaster / Obsidian Optics 令牌与 Web/全平台桌面端复用契约） |

## 五、部署、观测、运维与压测

| 路径 | 说明 |
| --- | --- |
| `docs/DEPLOYMENT.md` | all-in-one / standalone / cluster 部署矩阵与端口说明 |
| `docs/observability.md` | Micrometer `cheeseim_*` 指标目录与 Grafana 面板说明 |
| `docs/dlt-runbook.md` | Kafka DLT 摘要查询、受控 redrive 与审计处置手册 |
| `docs/disaster-recovery.md` | Mongo / Redis / Kafka / Consul 分级灾备与恢复边界 |
| `distro/helm/cheeseim/README.md` | 六服务 Helm Chart 部署、Secret 边界与 NetworkPolicy |
| `distro/mongo/README.md` | Mongo 分片 migration（`enable-im-sharding.js`）执行与回滚约束 |
| `distro/postgres/schema-history.sql` | 消息历史 PostgreSQL 建表与索引脚本 |
| `distro/postgres/schema-history-partitioned.sql` | 百万 DAU PostgreSQL 声明式 32 路 HASH 分区消息历史脚本 |
| `distro/postgres/pgbouncer.ini` | PostgreSQL 生产级 PgBouncer Transaction Pooling 配置模板 |
| `distro/postgres/schema-business.sql` | 业务存储 PostgreSQL 全量 21 张表、索引与热点表 HOT 更新调优脚本 |
| `distro/mysql/schema-history.sql` | 消息历史 MySQL 8.0+ 建表与索引脚本 |
| `distro/mysql/schema-history-partitioned.sql` | 百万 DAU MySQL 8.0+ 声明式 32 路 KEY 分区消息历史脚本 |
| `distro/mysql/schema-business.sql` | 业务存储 MySQL 8.0+ 全量 21 张表与索引脚本 |
| `server/perf/README.md` | k6 长连接容量压测与多节点 chaos 验证手册 |
| `server/perf/tcp-1w/README.md` | WSL 1w TCP 双模式（`bootstrap-all` vs 微服务）压测手册与 Go 压测器入口 |
| `server/perf/M05_CLUSTER_VERIFICATION_REPORT.md` | M05 单机全栈分布式集群压测、分片验证与 4 项 Chaos 实测报告 |

## 维护规则

1. 新增 `.md` 必须登记到本文对应章节；不再保留重复 README、早期未落地草案或工具专属 AI 文档。
2. 模块实现变化同步更新对应 `ARCH.md`；架构级瓶颈与路线变化同步更新 `ASSESSMENT.md`。
3. `README.md` 与 `README.en.md` 同步维护。

# CheeseIM 文档地图

> 全仓文档唯一入口。所有模块事实归各自 `ARCH.md`，核心架构边界与待验项归口 `ASSESSMENT.md`。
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
| `docs/assets/cheeseim-architecture.svg` | 六服务、普通群扇出和网关直推的中文矢量图源（`cheeseim-architecture.html` 为双语离线预览页） |
| `docs/assets/cheeseim-architecture.en.svg` | README 服务总览英文自包含矢量图源，与中文版同步维护 |
| `docs/assets/demo/` | README 与官网演示截图（CheeseCode / CheeseDesk / CheeseWeb / CheeseBox / CheeseOps） |
| `website/README.md` | CheeseIM GitHub Pages 开发者文档站工程（Docusaurus 3 + React + TypeScript + MDX）与资产映射 |
| `website/i18n/en/docusaurus-plugin-content-docs/current/` | 开发者文档英文版，含网关线程与心跳、发送管道、送达、撤回与错误码契约 |
| `website/scripts/check-translations.mjs` | 文档构建前的英文页面、侧栏分类与界面翻译键检查 |
| `website/src/theme/DocItem/TOC/Desktop/index.tsx` | 桌面文档目录折叠与布局切换 |
| `website/design/reading-layouts.html` | 消息生命周期双语排版预览，含长文阅读、图文对照与协议速查三种布局 |

## 二、架构评估、存储、压测与协议

| 路径 | 说明 |
| --- | --- |
| `server/docs/architecture/ASSESSMENT.md` | [六服务边界、消息确认与恢复、容量目标及待验项](../server/docs/architecture/ASSESSMENT.md) |
| `contracts/errors/error-codes.json` | 跨语言公共错误码契约真源（由 `:common-api:exportErrorCatalog` 导出，同步至 Go/TS SDK 与四端应用） |
| `website/docs/reference/error-codes.mdx` | 公共错误码、HTTP 状态映射与 `ErrorAction` 恢复契约参考手册 |
| `formal/README.md` | [TLA+ 运行入口](../formal/README.md) · [单聊入站提交、重放与发布模型及反例](../formal/ingress/README.md) |
| `server/docs/architecture/STORAGE.md` | 存储端口边界与 PostgreSQL 部署（分区/Citus/PgBouncer） |
| `server/docs/architecture/MEDIA_STORAGE.md` | 媒体与对象存储架构设计（`ObjectStorageProvider` SPI、`postdepot`、零 RPC 网关验签与下载鉴权） |
| `server/docs/architecture/OPS_CENTER.md` | 运维管理中心架构设计（开发期版：`ops-center` / `ops-agent` / `CheeseOps`、`SERVER_GOAWAY` 无损排空、`@RuntimeTunable` 动态配置、过滤引擎、分段耗时观测与 DLT 治理） |
| `server/docs/architecture/BENCHMARKS.md` | [Linux 5w / 10w 压测基线账本、三形态能力边界与 5w→50w 阶梯及复杂混合测试总览](../server/docs/architecture/BENCHMARKS.md) |
| `docs/PROTOCOL.md` | TCP/WS 与 HTTP 控制面边界、共享模型与送达 ACK 契约 |
| `server/services/postoffice/docs/TCP_PROTOCOL.md` | TCP/WS Protobuf 长连接 wire 协议与帧限制 |
| `server/common/common-api/src/main/proto/message_protocol.proto` | 客户端长连接与控制面唯一 Protobuf 源 |
| `server/common/common-api/src/main/proto/queue.proto` | INGRESS 内部消息封装、网关时间、成员版本与载荷指纹 |
| `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/group/GroupFanoutReceivePermissionResult.java` | 内部群扇出接收权限结果，含当前成员版本与授权成员交集 |
| `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/protocol/QueueMessageMapper.java` | 内部队列消息转换、网关接收时间编码；回归覆盖 `QueueMessageMapperTest` 和 `IngressMessagePublisherTest` |

## 三、Java 服务端模块事实快照与核心设计（`ARCH.md` / `docs/DESIGN.md`）

| 模块 | 快照文档 | 核心设计文档 | 职责 |
| --- | --- | --- | --- |
| `postdesk` | `server/services/postdesk/ARCH.md` | `server/services/postdesk/docs/DESIGN.md` | 前台柜台：独立 HTTP 入口、验签后两级限流、展示分片聚合与全量禁重试 Dubbo consumer |
| `postbook` | `server/services/postbook/ARCH.md` | `server/services/postbook/docs/DESIGN.md` | 名录账簿：用户、好友、黑名单、群、收件箱（`postbox`）的会话增量同步、账号送达与已读水位、逻辑隐藏和权限分离模型 |
| `postdepot` | `server/services/postdepot/ARCH.md` | `server/docs/architecture/MEDIA_STORAGE.md` | 包裹仓：对象存储封装（S3 / Local）、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理 |
| `postoffice` | `server/services/postoffice/ARCH.md` | `server/services/postoffice/docs/DESIGN.md` | TCP/WS 网关、三池隔离（独立 `authExecutor`）、在线路由（600s TTL）与本地异步发送 |
| `postman` | `server/services/postman/ARCH.md` | `server/services/postman/docs/DESIGN.md` | 独立离线推送服务（零 DB 依赖、纯 Redis 状态机、按厂商隔离并发与 OEM 路由） |
| `postmaster` | `server/services/postmaster/ARCH.md` | `server/services/postmaster/docs/DESIGN.md` | 历史事务内批量定序与 `commitBatch` 原子持久化、`INGRESS` 跨会话批处理、已提交读视图、普通群写扩散、多通道合帧直推 `postoffice` 与离线批量发布 |
| `common-api` | `server/common/common-api/ARCH.md` | — | 跨模块领域模型、RPC 契约、事件、枚举与 Protobuf 源 |
| `common-core` | `server/common/common-core/ARCH.md` | — | 共享 port/model、无状态 `ConversationSeqAllocator` 与核心不变量 |
| `infra-queue` | `server/infra/infra-queue/ARCH.md` | `server/infra/infra-queue/docs/DESIGN.md` | Kafka（`CooperativeStickyAssignor`）/ Chronicle 队列运行时、单条毒消息隔离与 `.DLT` |
| `infra-state` | `server/infra/infra-state/ARCH.md` | `server/infra/infra-state/docs/DESIGN.md` | Redis Cluster 零 `CROSSSLOT` 批执行、键空间容量模型、single-flight 缓存与集群守卫 |
| `storage-jdbc` | `server/infra/storage-jdbc/ARCH.md` | 见 `STORAGE.md` | 关系型存储共享内核（jOOQ DDL 代码生成、`SqlDialect` SPI、保留期调度与共享 TCK） |
| `storage-postgres` | `server/infra/storage-postgres/ARCH.md` | 见 `STORAGE.md` | **PostgreSQL 主实现**：方言、24 表 DDL（19 业务 + 5 历史）、32 路分区/Citus 与自动装配 |
| `posthub` | `server/runtime/posthub/ARCH.md` | — | 单 JVM 开发联调装配（Chronicle + injvm） |
| `ops-cli` | `server/runtime/ops-cli/ARCH.md` | — | 独立 Kafka DLT 查询与受控单条 redrive 工具 |

业务入口校验见 `server/common/common-core/src/main/java/com/cheeseocean/im/common/core/startup/BusinessRuntimeMode.java` 与同包测试 `BusinessRuntimeModeTest`。聚合配置为 `server/infra/config/src/main/resources/application-posthub.yml`，拆分配置导入 `shared/dubbo-standard.yml`。

## 四、客户端与联调

| 路径 | 说明 |
| --- | --- |
| `docs/CLIENT_RUNBOOK.md` | Go SDK / CheeseBox / CheeseDesk / CheeseWeb 联调与双端 E2E 手册 |
| `docs/CheeseMobile-Architecture.md` | [CheeseMobile 原生移动端架构评审稿](CheeseMobile-Architecture.md)（草案，含 Go 复用边界、离线恢复、推送缺口与真机验收） |
| `apps/CheeseMobile/README.md` | CheeseMobile（iOS 原生 SwiftUI / UIKit）目录结构、依赖边界与验证状态 |
| `sdks/mobile/README.md` | 移动端 Go 核心模块（单账号 SQLite Store、`gomobile` 薄绑定与构建脚本） |
| `sdks/swift/Package.swift` | 原生 Swift SDK（`CheeseIMSDK`：`IMClient`、`CheeseIMClient`、可插拔桥接与离线回归测试） |
| `docs/VSCODE_EXTENSION.md` | [VS Code Desktop 研发协作方案](VSCODE_EXTENSION.md)（P0 项目协作、P1 Diff 与 PR/Issue 卡片、P2 `CheeseBot` CI/富卡片桥接与验收边界） |
| `apps/CheeseCode/README.md` | CheeseCode VS Code 扩展功能矩阵、命令与配置表、安全边界、构建/测试与 VSIX 打包指南 |
| `apps/CheeseBot/README.md` | CheeseBot（Go 1.26，独立单二进制 `send-ci` / `send-card` CLI 与 GitHub/GitLab/Gitea Webhook 桥接器）配置与使用说明 |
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
| `apps/shared/cheese-ui/DESIGN_SYSTEM.md` | `@cheeseim/ui` 跨端设计系统规范（Warm Amber / Obsidian Amber 令牌、只读研发卡片与 Web/桌面端复用契约） |

## 五、部署、观测、运维与压测

| 路径 | 说明 |
| --- | --- |
| `docs/DEPLOYMENT.md` | standalone / standard / cluster 部署矩阵与端口说明 |
| `docs/OBSERVABILITY.md` | Micrometer `cheeseim_*` 指标目录与 Grafana 面板说明 |
| `docs/DLT_RUNBOOK.md` | Kafka DLT 摘要查询、受控 redrive 与审计处置手册 |
| `docs/DISASTER_RECOVERY.md` | PostgreSQL（主存储）/ Redis / Kafka / Consul 分级灾备与恢复边界 |
| `distro/helm/cheeseim/README.md` | 六服务 Helm Chart 部署、Secret 边界与 NetworkPolicy |
| `distro/postgres/schema-business.sql` | PostgreSQL 业务存储全量 19 张表、索引与热点表 HOT 更新调优脚本 |
| `distro/postgres/schema-history.sql` | PostgreSQL 消息历史 5 张表（含 `im_conversation_sequence`）建表与索引脚本 |
| `distro/postgres/schema-ops.sql` | PostgreSQL `cheeseim_ops` 运维控制面 4 张核心表建表脚本（兼容 H2 PostgreSQL 模式） |
| `distro/prometheus/cheeseim-recording-rules.yml` | Prometheus 业务受理率、直推成功率、阶段耗时与样本 Recording Rules |
| `distro/prometheus/cheeseim-alert-rules.yml` | Prometheus 核心告警规则（在线直推成功率、E2E P99、在线样本缺失、Writer RPO、Kafka Lag、DLT、线索丢弃） |
| `distro/grafana/cheeseim-ops-overview.json` | Grafana 预置业务质量与集群流转链路总览面板 |
| `distro/postgres/schema-history-partitioned.sql` | 百万 DAU PostgreSQL 声明式 32 路 HASH 分区消息历史脚本 |
| `distro/postgres/citus-sharding.sql` | PostgreSQL Citus 水平分片共置分布脚本 |
| `distro/postgres/pgbouncer.ini` | PostgreSQL 生产级 PgBouncer Transaction Pooling 配置模板 |
| `server/perf/CAPACITY_PLAN.md` | [Linux 5w/10w/20w/30w/50w 阶梯压测计划、三部署形态极限/瓶颈与复杂业务混合测试方案](../server/perf/CAPACITY_PLAN.md) |
| `server/perf/tcp-loadgen/ledger.go`、`ledger_test.go` | 分片落盘、设备身份对账、分档速率与 P99 门禁及回归 |
| `server/perf/tcp-1w/verify-postgres.sh` | TCP 正常持久发送的 PostgreSQL 历史与映射双向核对 |
| `server/perf/README.md` | k6 长连接容量压测与多节点 chaos 验证手册 |
| `server/perf/k6/verify-summary.test.mjs` | WS 设备集合对账与异常样本回归 |
| `server/perf/tcp-1w/README.md` | Linux Go TCP 压测套件与双模式脚本手册（支持 5w/10w 多源 IP 与 PostgreSQL 核账） |
| `server/perf/tcp-loadgen/runner_test.go` | TCP 压测器设备会话水位、回执处理及消息身份核账回归 |

## 维护规则

1. 新增 `.md` 必须登记到本文对应章节；不再保留重复 README、早期未落地草案或工具专属 AI 文档。
2. 模块实现变化同步更新对应 `ARCH.md`；架构级瓶颈与路线变化同步更新 `ASSESSMENT.md`。
3. `README.md` 与 `README.en.md` 同步维护。

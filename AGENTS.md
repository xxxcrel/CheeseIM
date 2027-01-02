# AGENTS.md — CheeseIM 通用 AI 开发规范

> 本文件是所有 AI 编码代理进入 CheeseIM 仓库的**唯一入口**（通用 `AGENTS.md` 规范，不区分具体 AI 工具）。
> 与代码冲突时以代码为准，并在文末「勘误记录」追加勘误。

## 0. 入门 3 步（每个 session 开始必做）

1. **读 `docs/INDEX.md`**：全仓文档地图，知道哪些是权威/草案/废弃，别把废弃 doc 当事实。
2. **按工作子目录读对应 AGENTS.md**：
   - 改 Java 服务端 → `server/AGENTS.md` + 对应模块 `ARCH.md`
   - 改 Go SDK → `sdks/go/AGENTS.md`
   - 改 TypeScript SDK → `sdks/ts/AGENTS.md`
   - 改 CheeseBox → `apps/CheeseBox/AGENTS.md`
3. **做架构级改动前**读 `server/docs/architecture/ASSESSMENT.md`，了解阻断性问题与演进路线，不要触碰未在路线图里的新设计。

**核心原则：不要泛读全仓**。文档已分层，按需加载即可省 token。

---

## 1. 仓库形态

CheeseIM 是**多语言混合 Monorepo**，三块独立工程：

```
server/      Java 25 + Spring Boot 4 + Dubbo 3 + Gradle 多模块（20 个子模块）
sdks/go      通用 IM Client SDK（Go 1.26.0）
sdks/ts      通用 IM Client SDK（TypeScript / ESM，支持 Browser & Node.js，包名 @cheeseim/sdk）
apps/        CheeseBox（Go TUI）、CheeseBot（Go CI Webhook / 卡片桥接器）、CheeseDesk（Go Core + Wails v3 全平台桌面端）、CheeseWeb（React 19 Web 端）、CheeseCode（VS Code Desktop 研发协作扩展）、CheeseOps（React 19 运维管理控制台）与共享 UI 包 shared/cheese-ui（@cheeseim/ui）
```

- 三块工程**不共享构建**，分别用 `./gradlew` / `go test`。
- **不要给 Go 代码引入 Java 依赖**，反之亦然。
- `server/common/common-api` 是所有 Java 模块的共享契约（领域模型 + Protobuf + 事件 + 枚举）；任何字段变更需评估对 postoffice/postman/postmaster/postbook/postdesk/postdepot 的影响。

## 2. 架构心智模型（一句话版）

```
Client ──TCP/WS──> postoffice ──ingress(async)──> postmaster ──DirectPush──> postoffice ──> Client
                                                      │
                                                      ├──OFFLINE_PUSH──> postman ──> APNs/FCM/Huawei/Xiaomi/JPush
                                                      └──> history tx (seq + PostgreSQL)
```

详细链路、模块边界、阻断性问题见 `server/docs/architecture/ASSESSMENT.md`。

## 3. 全局硬约束（不分语言）

1. **不要新增魔法值**：持久化、wire、跨进程或业务状态枚举需含稳定 `code`/`desc`/`fromCode`；仅用于 HTTP 展示或节点本地生命周期、且从不按 code 序列化的枚举可只含 `desc`，但必须在类注释说明边界。
2. **中文注释优先**：公共类/接口/公共方法/枚举/重要字段使用中文注释，仅写简明的设计表述（职责、约束、边界、并发/幂等语义）。
3. **领域与持久化分离**：领域对象（domain）不得依赖具体存储框架类型（`org.jooq.*` / `org.springframework.jdbc.*` / `org.springframework.data.*`）。
4. **构造器注入**，禁止字段注入（`@Autowired` 字段注入）。
5. **不要把 HTTP Request/Response 下沉**：HTTP DTO 只允许存在于 `postdesk` Controller 层，下层 Service 返回领域对象或基础结果。
6. **不要降级到 JSON 命令体**：TCP/WS 协议以 `message_protocol.proto` 为准；两者当前均使用 typed Protobuf envelope，WS 使用 Binary Frame。节点内部 Redis 队列 JSON 不属于客户端命令协议。
7. **禁止 AI 式解释文字**：文档（README、HTML、架构图）与代码注释只陈述架构与设计本身，禁止自我解释、免责声明、读图教学、样板重复注释或用注释替代 commit message。
8. **不要尝试单测里硬连真实 DB/Redis**：用嵌入式（H2 / 嵌入式存储）或 mock，CI 不可依赖外部中间件。
9. **会话 seq 只走 `ConversationSeqAllocator`**。由历史存储本地事务按会话升序锁行后，经无状态 `ConversationSeqAllocator` 依据已提交上界批量分号并随消息历史、映射、附件同事务原子提交。禁止普通 `INCRBY`、并存两条分配路径、独立 Redis 号段预分配或提前对外暴露未提交的号。
10. **不要新增 `localhost` 等单机存储地址到集群 profile**：本地联调为 `standalone`，集群 profile 为 `profiles/cluster.yml`，中间件地址统一走环境变量。

## 4. 跨语言约定

### 4.1 命名

| 语言 | 类类型 → 后缀示例 |
| --- | --- |
| Java | `*Service` / `*ServiceImpl` / `*Repository` / `*DTO` / `*Request` / `*Response` / `*Enum` / `*Document` / `*Converter` / `*Exception` |
| Java Dubbo | **禁止** `*DubboService` / `*RpcService` / `doIt` / `process` / `handle` / `test` |
| Go | `CamelCase` 导出，包名小写；接口不加 `I` 前缀 |

### 4.2 错误码与异常

- Java：统一 `BusinessException` + `ErrorCodeEnum`（含 `code`/`desc`/`fromCode`），技术异常不要原样暴露到上层。
- Go：返回 `error`，业务错误用 `errors.New` 或 sentinel 错误变量。
- 跨进程：错误码集中在 `common-api`，新错误码先加进枚举再用。

### 4.3 日志与校验

- **参数化日志**，禁止字符串拼接；不打印敏感信息。
- 优先 `jakarta.validation`（Java）或 SDK 自带校验（Go），禁止完全依赖前端校验。
- 记录关键业务节点（鉴权、seq 分配、消息持久化、推送回执）。

## 5. 改动协作流程

1. **小步改动**：按关注点划分可审查的 diff。跨模块契约及实现按同一交付单元集成，避免拆出无法运行的提交。提交权限按下一条执行。
2. **不主动 commit/push**：除非用户明确要求。commit message 统一采用 `<type>: <summary>` 格式（如 `fix:` / `perf:` / `feat:` / `refactor:` / `chore:` / `docs:`），**禁止在 type 后加括号 scope**（如禁止 `fix(storage):`），只阐述具体修复或优化的问题，不写阶段编号或宣传性标签（风格见 `git log --oneline -20`）。
3. **不修改 `server/.claude/settings.local.json` 与 `.claude/settings.local.json`**：这些是本地权限配置。
4. **跑测试**：按第 11 节确定本轮验证范围。大重构在整轮集成后集中执行，普通独立改动完成后按模块验证，证据先于断言。
5. **不修改协议文件**未与人对齐前：`server/common/common-api/src/main/proto/message_protocol.proto` 任何字段增删需要先评估所有消费方；改完必须 `./gradlew :common-api:generateProto` 重生成。

## 6. 文档维护协议

- 改动涉及**架构/模块边界/链路流向**：同步更新 `server/docs/architecture/ASSESSMENT.md`。
- 改动涉及**新文件/新文档**：在 `docs/INDEX.md` 登记。
- 改动涉及**协议字段**：同步更新 `server/services/postoffice/docs/TCP_PROTOCOL.md`。
- 改动涉及**部署端口/中间件**：同步更新 `server/AGENTS.md` 配置矩阵。
- **过时文档**不要直接删，先在 `docs/INDEX.md` 标记状态降级（草案/过程/废弃），下季度评估是否删除。

## 7. 节省 Token 实践

- **不要贴整文件**给 agent 阅读用，先用 `grep`/`glob`/task explore 精确定位再 `read`。
- 改一个模块前，先读该模块 `ARCH.md` 事实快照（如果存在），避免读全部源码。
- 跨模块工作按第 11 节分配互不重叠的写入范围。优先复用已完成的定位和已有执行者，避免重复探查。
- 评估类长文档（ASSESSMENT）只需读章节标题与结论，深入时再按 file:line 跳源码。

## 8. 当前已知「**不要做**」清单

| 行为 | 原因 |
| --- | --- |
| 新增 `ConversationId` 前缀 | 仅允许 `s:/g:/n:/ng:`；不得新增其它前缀 |
| 在 `postdesk` Controller 调用存储 Repository | 违反分层 |
| 给新消息字段在 `message_protocol.proto` 用 `int32` 装复杂结构 | 用类型化 nested message |
| 在 `MessageSendPipeline` / `MessageSender` 同步链路新增 Dubbo 调用 | 已有权限聚合单次调用，禁止再加同步 RPC |
| 在 `postmaster` / `OnlineDeliveryDispatcher` 直连 `KafkaTemplate.send` | 必须经 `OfflinePushEventProducer` → `QueueAdapter.send` / `sendBatch` |
| 不读 `RouteSnapshot.gatewayNode` 就调在线投递降级路径 | 跨节点在线投递优先经 `NettyGatewayPushTransport` 按 node 直推 |
| 将进程本地生命周期状态写入 Redis | `connectionId` 级投递去重等属于 L0 本地态，入 Redis 会按连接/消息线性放大内存与命令数 |
| 为每条消息叠加热路径分布式租约或线性创建 `idem:*` 临时键 | 持久消息幂等与指纹冲突由 `postmaster` 历史库事务内 `im_message_id_mapping` 唯一裁决 |

## 9. 验证命令速查

```bash
# Java 服务端编译
cd server && ./gradlew compileJava

# Java 服务端单模块测试
./gradlew :postdesk:test
./gradlew :postbook:test
./gradlew :postdepot:test
./gradlew :postoffice:test
./gradlew :postmaster:test
./gradlew :postman:test

# Go SDK
cd sdks/go && go test ./...

# CheeseBox & CheeseBot
cd apps/CheeseBox && go test ./... && go run ./cmd/cheesebox
cd apps/CheeseBot && go test -race ./...

# CheeseCode (VS Code 扩展) & CheeseWeb
cd apps && npm run typecheck -w cheeseim-vscode && npm test -w cheeseim-vscode && npm run build -w cheeseim-vscode
cd apps && npm test -w cheeseweb && npm run build -w cheeseweb

# 端到端联调
# 1. 启动 PostgreSQL（导入 distro/postgres/schema-{business,history}.sql）+ Redis
# 2. CHEESEIM_STORAGE_TYPE=postgres CHEESEIM_POSTGRES_URL=... cd server && ./gradlew :posthub:bootRun
# 3. 两个 CheeseBox 客户端登录不同用户验证
```

## 10. 架构收敛与复核

1. **开发期只维护当前版本**。内部契约、表结构、配置与调用方一起替换，直接删除旧路径。默认不做旧版本兼容、双写、迁移或混部。保留同版本重试、重启、故障恢复与权限校验，客户端协议变更仍遵守第 5 节。
2. **按发送、持久化、投递、同步四条链路判断影响**。沿用六服务分工，每个业务事实明确一个最终判定者。Broker 受理、历史提交、设备接收和已读分别核对。允许未使用的空号和重复传输，禁止序号复用、重复可见消息、越权可见和已承诺历史静默丢失。允许在线提示失败的前提是授权端能通过正常同步发现最后一条消息。
3. **先做减法**。依次考虑接受有界代价、删除重复职责、收口到既有接口。新增事件、Topic、持久状态、Redis key、锁、后台任务、线程池或服务前，给出可复现反例或同口径实测瓶颈、简化方案为何不足、恢复责任及可删除项。容量目标本身不能证明需要新机制。
4. **复核按影响分级**。阻断项须有违反上述约束或现行验收标准的证据，重大项说明触发条件、影响范围和恢复方式。优化需有对照数据。已接受的取舍记录代价与重评条件，假设只列验证方法。后两类不自动进入整改计划。
5. **按验收条件结束**。先写明本次范围、允许的退化、验证方式和停止条件。已有取舍仅在需求变化、新反例或实测越界时重开。同一根因合并处理，复核只检查本次变化及其直接影响。区分源码推断、离线回归和真实集群结果，未验证项不得标为通过。

## 11. AI 开发团队与架构管理

**一个交付轮次由一位架构负责人统筹。** 角色按工作分配，同一人可兼任多角。默认强推理模型负责决策，低额度模型负责实际执行。模型随工具和配额选择，不在仓库绑定具体型号。简单改动由一位执行者完成，负责人直接看差异，无需凑齐四个独立会话。

| 角色 | 负责的工作 | 交付与边界 |
| --- | --- | --- |
| Arch Leader · 架构负责人 | 强推理主模型。确定本轮用户目标、不可破坏的业务约束、可接受代价、唯一状态归属、删除项和结束条件。划分文件归属并处理跨模块冲突 | 维护一张执行单，裁决设计分歧，直接阅读高风险 diff，决定是否放行。常规编码、扫描和跑测下放 |
| Programmer · 开发 | 低额度模型。按任务卡修改实现和相应测试，处理关联配置与文档，完成差异自查 | 返回改动路径、行为变化、删除项、剩余调用方、待验事项。不得自行引入第 10 节的新机制、扩大兼容范围或再派子代理 |
| Reviewer · 复核 | 默认由负责人直接承担。跨事务、鉴权、协议、消费位点等高风险改动可由另一位低额度模型独立审查一次 | 只看本轮 diff、直接上下游和已有验收断言。按影响给出文件与符号、触发输入、错误结果、最小修正。只读，不另开架构评估；修复后仅复核相关差异 |
| Tester · 验证 | 低额度模型。合并各任务的测试场景，整轮集成后统一执行，管理隔离数据和清理 | 返回版本、命令、通过/失败/跳过、日志位置与首个根因。区分原型、单测、真实服务及容量结论。不改业务逻辑或放宽断言 |

### 11.1 派工与执行

1. **一轮一张执行单**。复用现有计划，记录基线、目标、非目标、任务依赖、写入范围、验收和交接。消息链路以[架构评估](server/docs/architecture/ASSESSMENT.md)为准，已完成的执行单仅保留交付证据。
2. **先冻结最小契约，再分开写**。派工只发任务编号、必要文档锚点、可改文件、输入输出、禁改项和完成条件。默认同时 1–2 名开发，按独立写入面调整。有依赖的任务串行。一个文件同时只有一名写入者，公共接口和执行单分别指定唯一维护者。
3. **代码优先**。开发同步修改回归用例。小阶段只读 `git diff -- <范围>`、检查新增文件、调用点和 `git diff --check`。不逐阶段启动编译、测试、服务或压测，不重复派发检查任务。代码生成确为后续编辑依赖时按需执行。阶段完成记为「已改待验」。
4. **集中复核与验证**。写入合并后冻结测试范围，先一次跨模块差异复核，再集中编译、测试与门禁。失败按根因合并，开发修复后复跑受影响集合。共享契约、事务或装配变化须覆盖依赖方。仅当影响无法界定时重跑整套。测试未执行、跳过或受阻均须明确，不能据静态检查判定行为通过。
5. **按需升级**。仅在业务语义冲突、破坏既有硬约束、需要改变支持范围或可复现阻断项无法局部解决时交负责人裁决。已定任务可连续推进，不为普通阶段切换重复请示。用户临时变更优先。外部写入、破坏性操作及协议变更沿用原授权边界。

### 11.2 交接与额度管理

- 每完成一张卡或切换写入者，由负责人更新执行单对应行。状态使用「待做 / 进行中 / 已改待验 / 已验证 / 受阻」。部分完成保留下一处文件和方法，区分实现完成与验收完成。只记录决策变化、待验项和证据路径，避免复制对话、源码和大段日志。
- 到达额度上限前优先保存工作区与执行单。突然中断时，接手者用 `git status --short`、`git diff HEAD --stat`、目标路径差异和未跟踪文件核对实际进度，确认原写入者已停，再接管第一张未完成的卡。保留用户改动，不重置工作区，不因换模型重跑已有验证。
- 工具不支持派工或可用额度不足时，保留原有分工边界，单会话按顺序执行并注明代行角色。避免轮询、重复启动同一失败模型和无差异复审。主模型耗尽时，接手模型可继续已定任务，未决架构取舍单列。凭据只经安全运行时输入，禁止写入任务卡、源码和日志。

## 12. 勘误记录

- 2026-12-21　修正 `server/services/postmaster/ARCH.md` 第 4 节。当前入站在 HISTORY 发布确认并准备会话后登记 pending，依据 `IngressEventListener.java` 第 437–483 行。
- 2026-12-21　上一条记录适用于旧链路。`IngressEventListener` 在 `commitBatch` 返回后编排投递，独立 HISTORY 队列和 pending 登记已移除。子模块数按 `server/settings.gradle` 的 23 项 include 统计。

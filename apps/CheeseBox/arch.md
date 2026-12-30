# CheeseBox 架构

> **状态：权威。** CheeseBox 是 CheeseIM 的终端交互客户端；仅负责 TUI 视图状态、交互编排与渲染，不重复实现 IM 协议或同步状态机。

## 边界

```text
CheeseBox TUI (internal/ui + AppStore 纯展示投影)
    ├──> sdks/go/engine (唯一状态机 / 覆盖区间补洞 / Delivery ACK / 消息变更分页 / Tombstone / 内存 Typing / 黑名单与设置)
    │       ├──> sdks/go/client (HTTP 控制面 18079 + TCP Binary Protobuf 5148)
    │       └──> internal/store (JSONEngineStore：按 userId 隔离的原子 JSON v2 存储，满足 engine.Store & CoverageStore)
    └──> internal/devauth (仅联调态可选：本地 HS256 签发与 S2S /api/server/tokens、/api/server/groups)
```

- 服务端 `message_protocol.proto` 是 TCP/WS 的唯一协议源。CheeseBox 不维护第二份协议模型，所有消息与控制面操作经 `sdks/go/engine` 下发。
- HTTP 承载同步、社交、黑名单、会话/用户设置与设备踢线；实时消息、单聊送达确认、撤回与输入中走 TCP Binary Protobuf。消息写入本地存储后才登记单聊 pending delivery ACK，使用同一 operationId 重试并在服务端响应后清除。
- CheeseBox 不直连 PostgreSQL、Redis、Kafka 或 Dubbo。

## 目录

| 路径 | 职责 |
| --- | --- |
| `cmd/cheesebox` | 唯一 TUI 应用入口，装配 `RuntimeConfig`、`sdks/go/client` 与 `RootModel`。 |
| `cmd/dev-assertion` | 本地联调 HS256 IM Token 签发小工具。 |
| `internal/config` | 读取 `CHEESEBOX_*` 与可选联调凭据 `CHEESEIM_TOKEN_SECRET` / `CHEESEIM_SERVER_API_SECRET`。 |
| `internal/devauth` | 本地 HS256 IM Token 生成与 S2S 联调客户端（Quick Dev 登录与群组管理）。 |
| `internal/domain` | TUI 展示层领域值对象（会话摘要、消息项、好友/群/请求摘要、连接状态、导航键）。 |
| `internal/store` | `JSONEngineStore`（实现 `engine.Store` & `CoverageStore` 的用户隔离原子 JSON v2 存储）与 `AppStore`（纯 UI 投影）。 |
| `internal/ui` | Bubble Tea 视图与控制器：`RootModel`、`LoginModel`、`AppModel`、`Theme`（True-Color `slate`/`paper`/`mono`）、`palette`（`Ctrl+K`）、`slash_menu`、右侧 `inspector` 与联系人详情、`helpView`、`DebugLogModel`。 |

## 视图与交互结构

- **视觉体系**：采用 True-Color 语义配色（`slate` 对齐 `@cheeseim/ui` Obsidian Optics、`paper` 对齐 Warm Alabaster、`mono` 高对比单色）；主工作区使用无重框细线分栏（`─`/`│`）配合底部圆角悬浮 Composer 输入框。
- **登录页（`LoginModel`）**：居中卡片，默认 `Quick Dev` 模式，支持 `Quick Dev` / `IM Token` 切换（`F2` / `Ctrl+E`）与内嵌「连接设置」面板（`F3` / `Ctrl+O` 编辑 API、TCP、Device ID 与 S2S Secret）。
- **全局命令面板（`Ctrl+K`）**：居中模态浮层，实时模糊检索会话、好友、群组、本地消息与快捷工作区操作，支持 `↑↓` 与 `Enter` 一键跳转/执行。
- **主工作区（`AppModel`）**：
  - 顶部单行状态栏：品牌名、连接态胶囊、当前 `userId@deviceId`、未读总数、四个顶层标签（`[1] 会话`、`[2] 联系人`、`[3] 设置`、`[4] 日志`）、`Ctrl+K` 提示与当前主题标记。
  - `[1] 会话`：细线分栏；左侧带 `全部 / 未读 / 群聊` 筛选条（`f` 轮换）与置顶优先列表（`▪` 置顶、`⊘` 免打扰、时间/未读角标、预览）；右侧为消息时间轴（日期分割线、3 分钟同发送者合并、送达/已读勾号 `⋯`/`✓`/`✓✓`、撤回斜体占位）、输入中提示条、交互式 `/` 斜杠命令补全浮层（`↑↓` 选择、`Tab` 补全）与圆角 Composer 输入框；支持 `Ctrl+O` / `i` 开关右侧会话详情抽屉。
  - `[2] 联系人`：左侧聚合好友、入站/出站好友申请、群组与黑名单，右侧呈现选中条目名片与快捷操作（`Enter` 开聊/同意、`x` 拒绝/撤回/解封、`b` 拉黑）。
  - `[3] 设置`：支持 `↑↓` + `Enter` 交互式配置全局接收策略（`0/1/2`）、主题、语言、紧凑密度、重连与退出登录（同时兼容 `n/b/d/L` 快捷键）。
  - `[4] 日志`：全屏事件日志视口（环形缓冲区持续记录发送、接收、历史拉取、连接态与错误，同时支持 `Ctrl+D` 右侧抽屉）。
  - 底部单行上下文快捷键提示栏，右侧内联呈现操作反馈 Toast。

## 生命周期

1. 读取 `CHEESEBOX_*` 与可选 `CHEESEIM_*` 环境变量。
2. 登录阶段获取无状态 HS256 IM Token（直接粘贴、本地 `CHEESEIM_TOKEN_SECRET` 签发，或经 S2S `/api/server/tokens` 签发），交由 `engine.LoginWithToken` 建立 TCP 长连接并完成会话、水位快照与消息变更同步。
3. 登录完成后按需拉取黑名单与用户全局接收策略，并持续订阅 `engine.Events()` 将状态单向投影到 `AppStore`。
4. 断线后支持手动重连（`R`），服务端下发 `FORCE_LOGOUT` 或用户执行 `/logout` 后清理内存投影并返回登录页，用户隔离的磁盘历史予以保留。

## 验证

```bash
cd apps/CheeseBox
go test -race ./...
go build ./...
```

# CheeseBox 架构

> **状态：权威。** CheeseBox 是 CheeseIM 的终端交互客户端；仅负责 TUI 视图状态、交互编排与渲染，不重复实现 IM 协议或同步状态机。

## 边界

```text
CheeseBox TUI (internal/ui + AppStore 纯展示投影)
    ├──> sdks/go/engine (唯一状态机 / 覆盖区间补洞 / Delivery ACK / 控制事件分页 / Tombstone / 内存 Typing / 黑名单与设置)
    │       ├──> sdks/go/client (HTTP 控制面 18079 + TCP Binary Protobuf 5148)
    │       └──> internal/store (JSONEngineStore：按 userId 隔离的原子 JSON v2 存储，满足 engine.Store & CoverageStore)
    └──> internal/devauth (仅联调态可选：本地 HS256 签发与 S2S /api/server/tokens、/api/server/groups)
```

- 服务端 `message_protocol.proto` 是 TCP/WS 的唯一协议源。CheeseBox 不维护第二份协议模型，所有消息与控制面操作经 `sdks/go/engine` 下发。
- HTTP 承载同步、社交、黑名单、会话/用户设置与设备踢线；实时消息、送达确认、撤回与输入中走 TCP Binary Protobuf。
- CheeseBox 不直连 MongoDB、Redis、Kafka 或 Dubbo。

## 目录

| 路径 | 职责 |
| --- | --- |
| `cmd/cheesebox` | 唯一 TUI 应用入口，装配 `RuntimeConfig`、`sdks/go/client` 与 `RootModel`。 |
| `cmd/dev-assertion` | 本地联调 HS256 IM Token 签发小工具。 |
| `internal/config` | 读取 `CHEESEBOX_*` 与可选联调凭据 `CHEESEIM_TOKEN_SECRET` / `CHEESEIM_SERVER_API_SECRET`。 |
| `internal/devauth` | 本地 HS256 IM Token 生成与 S2S 联调客户端（Quick Dev 登录与群组管理）。 |
| `internal/domain` | TUI 展示层领域值对象（会话摘要、消息项、好友/群/请求摘要、连接状态、导航键）。 |
| `internal/store` | `JSONEngineStore`（实现 `engine.Store` & `CoverageStore` 的用户隔离原子 JSON v2 存储）与 `AppStore`（纯 UI 投影）。 |
| `internal/ui` | Bubble Tea 视图与控制器：`RootModel`、`LoginModel`、`AppModel`、`Theme`（`slate`/`paper`/`mono`）、`helpView`、`DebugLogModel`。 |

## 视图与交互结构

- **登录页（`LoginModel`）**：居中卡片，支持 `IM Token` 直连与 `Quick Dev (S2S)` 两种模式切换（`F2` / `Ctrl+E`），内联展示服务端点与错误提示。
- **主工作区（`AppModel`）**：
  - 顶部单行状态栏：品牌名、连接态胶囊、当前 `userId@deviceId`、未读总数、四个顶层标签（`[1] Chats`、`[2] Contacts`、`[3] Settings`、`[4] Logs`）与当前主题标记。
  - `[1] Chats`：左右双栏分屏；左侧按置顶优先展示会话列表（`▪` 置顶、`⊘` 免打扰、右对齐未读数、预览），右侧展示会话头（类型徽标 `DM`/`GROUP`、高水位 `R/D`、输入中提示、搜索过滤）、可滚动消息视口（时间/发送者对齐、送达/已读勾号 `⋯`/`✓`/`✓✓`、撤回斜体占位）与带斜杠命令补全提示的输入框。
  - `[2] Contacts`：聚合好友、待处理入站/出站好友申请、群组与黑名单。
  - `[3] Settings`：展示连接与运行时信息、全局接收策略（`0/1/2`）、设备踢线与退出登录入口、主题/语言设置。
  - `[4] Logs`：全屏事件日志视口（环形缓冲区持续记录发送、接收、历史拉取、连接态与错误，同时支持 `Ctrl+D` 侧边抽屉）。
  - 底部单行快捷键提示栏，右侧内联呈现操作反馈 Toast。

## 生命周期

1. 读取 `CHEESEBOX_*` 与可选 `CHEESEIM_*` 环境变量。
2. 登录阶段获取无状态 HS256 IM Token（直接粘贴、本地 `CHEESEIM_TOKEN_SECRET` 签发，或经 S2S `/api/server/tokens` 签发），交由 `engine.LoginWithToken` 建立 TCP 长连接并完成会话与控制事件同步。
3. 登录完成后按需拉取黑名单与用户全局接收策略，并持续订阅 `engine.Events()` 将状态单向投影到 `AppStore`。
4. 断线后支持手动重连（`R`），服务端下发 `FORCE_LOGOUT` 或用户执行 `/logout` 后清理内存投影并返回登录页，用户隔离的磁盘历史予以保留。

## 验证

```bash
cd apps/CheeseBox
go test -race ./...
go build ./...
```

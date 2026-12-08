# apps/CheeseDesk/AGENTS.md — CheeseDesk 桌面端约束

> 基于无头 Go 核心（`internal/core` + `sdks/go/engine`）与 Wails v3 + `@cheeseim/ui` 跨端统一界面的轻内存桌面端 IM 客户端（覆盖 macOS / Windows / Linux）。
> 改动前先读根 `AGENTS.md` + `sdks/go/AGENTS.md` + 本文件 + `apps/CheeseDesk/arch.md` + `apps/shared/cheese-ui/DESIGN_SYSTEM.md`。

## 1. 目录边界

| 路径 | 职责 |
| --- | --- |
| `main.go` + `internal/service` | Wails v3 全平台宿主装配、Service 绑定、系统托盘与 24ms 合批事件转发 |
| `internal/core` | 无 UI 依赖的共享核心业务运行时（Auth / Chat / Roster / Search / Settings / Events） |
| `cmd/cheesecore` + `internal/ipc` | 可选的无头 Go Core 独立进程入口与本地 UDS NDJSON IPC v1 服务端 |
| `internal/config` | 环境变量读取、桌面偏好与持久化设备 ID |
| `internal/bizauth` | 仅本地联调使用的模拟手机登录桥（调用 `/api/server/tokens` 代签 IM Token），生产应由独立业务后端签发 |
| `internal/store` | 按 `userId` 隔离的 SQLite WAL + FTS5 持久化实现（满足 `sdks/go/engine.Store`） |
| `assets/icon` | 应用图标源与多平台图标构建产物（`appicon.png` / `appicon.icon` / `icons.icns` / `Assets.car`） |
| `frontend/bindings` | `wails3 generate bindings` 自动生成的 TS 绑定，**不得手改** |
| `frontend/src` | 跨平台 Wails v3 展示壳层，复用共享 `@cheeseim/ui` 视图并通过 `deskStore` 实现 `IMUIStore` 契约 |
| `protocol/ipc_v1.md` | 本地 UDS NDJSON IPC v1 契约文档 |

## 2. 硬约束

- **不重造协议与状态机**：所有 HTTP / TCP Binary Protobuf / 同步 / 送达确认 / 撤回 / 控制事件分页必须经 `sdks/go`、`sdks/go/engine` 与 `internal/core`。
- **UI 外壳保持纯展示层**：前端不得直连服务端、不得解析 Protobuf、不得常驻全量历史消息；WebView 侧 Zustand 仅保留会话摘要与当前激活会话滑动窗口（默认上限 200 条），切换会话释放旧窗口。
- **跨端视觉统一**：所有桌面端（macOS / Windows / Linux）均复用 `@cheeseim/ui`（Warm Alabaster / Obsidian Optics），不在桌面壳层重复实现业务视图或私有视觉令牌。
- **先落盘后 ACK**：实时消息与 `pending_delivery_acks` 必须在同一 SQLite 事务提交后，由 `engine` 提交设备送达高水位。
- **关闭窗口托盘省内存**：默认关闭主窗销毁 WebView 仅留 Go 进程维持 TCP 长连接与 SQLite，唤醒时从本地 SQLite 重建视图。
- **Typing 仅驻内存**：输入中状态不得落盘 SQLite。

## 3. 验证命令

```bash
cd apps/CheeseDesk
go test -race -count=1 ./internal/... ./cmd/...
wails3 generate bindings -ts -d frontend/bindings
cd frontend && npm run build
```

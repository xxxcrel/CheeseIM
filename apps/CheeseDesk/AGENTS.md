# apps/CheeseDesk/AGENTS.md — CheeseDesk 桌面端约束

> 基于 Wails v3 + React/TypeScript + `sdks/go`（含 `sdks/go/engine`）的轻内存桌面端 IM 客户端。
> 改动前先读根 `AGENTS.md` + `sdks/go/AGENTS.md` + 本文件 + `apps/CheeseDesk/arch.md`。

## 1. 目录边界

| 路径 | 职责 |
| --- | --- |
| `main.go` | Wails v3 宿主装配、系统托盘、本地媒体中间件与强类型事件注册 |
| `internal/config` | 环境变量读取与持久化设备 ID |
| `internal/devauth` | 仅本地联调使用的 HS256 断言签发器，生产禁用 |
| `internal/store` | 按 `userId` 隔离的 SQLite WAL + FTS5 持久化实现（满足 `sdks/go/engine.Store`） |
| `internal/service` | Wails v3 Service 绑定与 24ms 合批事件转发 |
| `frontend/bindings` | `wails3 generate bindings` 自动生成的 TS 绑定，**不得手改** |
| `frontend/src` | React + TS + Zustand + 虚拟滚动展示层 |

## 2. 硬约束

- **不重造协议与状态机**：所有 HTTP / TCP Binary Protobuf / 同步 / 送达确认 / 撤回 / 控制事件分页必须经 `sdks/go` 与 `sdks/go/engine`。
- **WebView 保持纯展示层**：前端不得直连服务端、不得解析 Protobuf、不得常驻全量历史消息；Zustand 仅保留会话摘要与当前激活会话滑动窗口（默认上限 200 条），切换会话释放旧窗口。
- **先落盘后 ACK**：实时消息与 `pending_delivery_acks` 必须在同一 SQLite 事务提交后，由 `engine` 提交设备送达高水位。
- **关闭窗口托盘省内存**：默认关闭主窗销毁 WebView 仅留 Go 进程维持 TCP 长连接与 SQLite，唤醒时从本地 SQLite 重建视图。
- **Typing 仅驻内存**：输入中状态不得落盘 SQLite。

## 3. 验证命令

```bash
cd apps/CheeseDesk
go test -race ./internal/...
wails3 generate bindings -ts -d frontend/bindings
cd frontend && npm run build
```

# CheeseDesk

基于无头 Go 核心（`cheesecore` + `sdks/go/engine`）的 CheeseIM 轻内存桌面端客户端，提供 **macOS 原生 SwiftUI（Liquid Glass）** 与 **Wails v3 + React/TypeScript** 两套外壳。

## 运行与开发

```bash
# 1. 启动服务端 all-in-one（默认 HTTP 18079 / TCP 5148）
cd server && ./gradlew :bootstrap-all:bootRun

# 2A. 原生 macOS SwiftUI 应用（内嵌 cheesecore，经 UDS IPC 通信）
cd apps/CheeseDesk
task mac:run        # 构建 cheesecore + SwiftUI CheeseDesk.app 并启动

# 2B. 跨平台 Wails v3 开发模式（热重载前端 + 原生 WebView）
cd apps/CheeseDesk
wails3 dev

# 3. 核心测试与构建
task core:test      # go test -race -count=1 ./internal/... ./cmd/...
task core:build     # 仅构建无头 bin/cheesecore
wails3 generate bindings -ts -d frontend/bindings
cd frontend && npm run build
```

## 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CHEESEDESK_API_BASE_URL` | `http://127.0.0.1:18079` | HTTP 控制面地址 |
| `CHEESEDESK_TCP_ADDR` | `127.0.0.1:5148` | TCP Binary Protobuf 长连接地址 |
| `CHEESEDESK_DATA_DIR` | `~/.cheesedesk` | 用户隔离 SQLite 数据库与设备 ID 目录 |
| `CHEESEDESK_DEVICE_ID` | 自动生成并持久化 | 设备唯一标识 |
| `CHEESEDESK_PLATFORM` | 自动探测（`macos`/`windows`/`linux`） | 登录平台标识 |
| `CHEESEIM_SERVER_API_SECRET` | 本地默认测试密钥 | 仅用于本地 `internal/bizauth` 模拟手机登录调用 `/api/server/tokens` 代签 IM Token，生产应由独立业务后端签发 |

架构、IPC 协议与约束详见 [`arch.md`](./arch.md)、[`protocol/ipc_v1.md`](./protocol/ipc_v1.md) 与 [`AGENTS.md`](./AGENTS.md)。

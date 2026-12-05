# CheeseDesk

基于 **Wails v3 + React/TypeScript + `sdks/go`（含 `sdks/go/engine`）** 的 CheeseIM 轻内存桌面端客户端。

## 运行与开发

```bash
# 1. 启动服务端 all-in-one（默认 HTTP 18079 / TCP 5148）
cd server && ./gradlew :bootstrap-all:bootRun

# 2. 开发模式运行 CheeseDesk（热重载前端 + 原生 WebView）
cd apps/CheeseDesk
wails3 dev

# 3. 生产构建与测试
go test -race ./internal/...
wails3 generate bindings -ts -d frontend/bindings
cd frontend && npm run build
cd .. && go build -o bin/CheeseDesk .
```

## 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CHEESEDESK_API_BASE_URL` | `http://127.0.0.1:18079` | HTTP 控制面地址 |
| `CHEESEDESK_TCP_ADDR` | `127.0.0.1:5148` | TCP Binary Protobuf 长连接地址 |
| `CHEESEDESK_DATA_DIR` | `~/.cheesedesk` | 用户隔离 SQLite 数据库与设备 ID 目录 |
| `CHEESEDESK_DEVICE_ID` | 自动生成并持久化 | 设备唯一标识 |
| `CHEESEDESK_PLATFORM` | 自动探测（`macos`/`windows`/`linux`） | 登录平台标识 |
| `CHEESEDESK_DEV_ASSERTION_SECRET` | 空 | 仅本地联调模拟外部账户域签发断言（≥32 字节），生产禁用 |

架构与约束详见 [`arch.md`](./arch.md) 与 [`AGENTS.md`](./AGENTS.md)。

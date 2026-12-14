# Client Runbook

当前客户端体系包含通用 Go SDK（`sdks/go`）、终端客户端 **CheeseBox**、跨平台桌面端 **CheeseDesk** 与浏览器端 **CheeseWeb**，三端共用同一套 Protobuf 协议与服务端接口。

## Workspace

| 路径 | 说明 |
| --- | --- |
| `sdks/go` | 通用 Go IM Client SDK，封装 HTTP 登录/会话同步、TCP 长连接与消息收发引擎。 |
| `apps/CheeseBox` | Bubble Tea TUI 终端聊天应用，集成 `sdks/go`，用于命令行联调与 E2E 验证。 |
| `apps/CheeseDesk` | 跨平台轻内存桌面端（Go Core + Wails v3 + `@cheeseim/ui`）。 |
| `apps/CheeseWeb` | 浏览器客户端（React 19 + TS + WebSocket Binary Protobuf + `@cheeseim/ui`）。 |
| `apps/shared/cheese-ui` | 跨端共享设计系统与组件包（`@cheeseim/ui`）。 |
| `server/services/postoffice` | TCP/WS 长连接网关，协议以 `message_protocol.proto` 为准。 |
| `server/services/api-server` | HTTP 控制面与 `/api/server/**` S2S 入口。 |

## Protocol Boundary

- HTTP API 用于登录、刷新 token、申请长连接 ticket、会话同步、好友和用户设置。
- TCP/WebSocket 用于实时长连接消息，统一承载 `ProtoClientEnvelope` / `ProtoServerEnvelope`。
- WebSocket 不再使用 JSON envelope；TCP/WS 都以 `message_protocol.proto` 为准。
- `server/common/common-api/src/main/proto/message_protocol.proto` 是唯一协议源；在 SDK 根目录执行 `go generate ./proto` 生成 Go 产物，禁止维护 SDK 内 Proto 副本或手改 `message_protocol.pb.go`。
- 客户端本地只缓存展示状态和同步游标，服务端消息历史以 PostgreSQL（或启用的扩展存储引擎）为准。

## Common Commands

### Server

```bash
cd server
./gradlew :bootstrap-all:bootRun
```

### Go SDK

```bash
cd sdks/go
go generate ./proto
go test ./...
```

### CheeseBox / CheeseWeb / CheeseDesk

```bash
# CheeseBox TUI
cd apps/CheeseBox && go test ./... && go run ./cmd/cheesebox

# CheeseWeb（默认 http://127.0.0.1:5173/）
cd apps/CheeseWeb && npm test && npm run dev

# CheeseDesk（Go Core + Wails v3）
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245
```

### Automated dual-client E2E

安装 Docker、Docker Compose 与 Go 1.26.0 后，可用一条命令启动 Mongo 单节点 replica set、Redis、all-in-one，并执行双用户真实链路测试：

```bash
./distro/docker/run-cheesebox-e2e.sh
```

测试覆盖 assertion 登录、ticket、TCP 鉴权、好友申请与双向关系、typing START/STOP、broker accepted ACK、对端实时接收、设备 delivery ACK/notify、peer read notify、撤回 notify、历史最终可见和 readSeq 推进。脚本默认在结束时关闭中间件；设置 `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` 可保留 Mongo/Redis 供手工 TUI 验证。

### Local identity assertion

CheeseBox 不再把密码伪装成 IM 登录凭据。本地联调时，服务端与开发签发工具使用同一个仅本机可见的 32 字节以上密钥：

```bash
export CHEESEIM_LOGIN_ASSERTION_ENABLED=true
export CHEESEIM_LOGIN_ASSERTION_SECRET='local-integration-secret-at-least-32-bytes'

cd apps/CheeseBox
go run ./cmd/dev-assertion -user user-1
```

将输出的一次性、60 秒有效 assertion 粘贴到 TUI 第二个登录框。该工具只模拟仓库外的账户域，不属于 SDK，生产客户端禁止持有此密钥。两个客户端登录后可输入 `/chat <otherUserId>` 直接打开规范单聊会话，无需预置好友数据。

## Manual Smoke Test

1. 启动 PostgreSQL（导入 `distro/postgres/schema-{business,history}.sql`）与 Redis（也可按需通过 `CHEESEIM_STORAGE_TYPE=mysql|mongo` 切换扩展存储）。
2. 启动 `server:bootstrap-all`（设置 `CHEESEIM_STORAGE_TYPE=postgres` 及对应连接串）。
3. 打开两个客户端实例（CheeseBox / CheeseWeb / CheeseDesk 任意组合）。
4. 使用两个不同用户登录。
5. 通过好友/会话入口发送消息。
6. 验证在线消息到达。
7. 重启其中一个客户端，验证会话同步与历史消息拉取。

## Current Coverage

- Go SDK：HTTP 控制面、TCP 长连接认证、消息发送、typing/revoke/read/delivery/force-logout 控制事件、broker ACK、会话增量同步与离线控制事件 cursor 补拉。
- CheeseBox / CheeseDesk / CheeseWeb：三端实时互通、好友与群聊管理、送达/已读回执与撤回、强制下线回登录页与本地状态收敛。
- Server：all-in-one 本地联调、Protobuf TCP/WS 长连接协议、会话同步 HTTP API 与 PostgreSQL 主实现（可扩展 MySQL / MongoDB）。

## Current Limitations

- 文件、图片、语音等富媒体对象的外部对象存储上传/下载链路仍需按目标云环境接入。
- CheeseBox 的设备送达高水位在消息落盘后才发送；未收到服务端响应的 pending ACK 会跨重启保留，并以稳定 opId 重试。
- 分模块部署需按 [`DEPLOYMENT.md`](DEPLOYMENT.md) 配置 Consul、Kafka 与主存储参数。

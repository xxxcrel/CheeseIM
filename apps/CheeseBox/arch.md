# CheeseBox 架构

> **状态：权威。** CheeseBox 是 CheeseIM 当前唯一的交互式联调客户端；它只负责 TUI 状态和渲染，不拥有 IM 协议或业务规则。

## 边界

```text
CheeseBox TUI (internal/ui + AppStore 纯展示投影)
    -> sdks/go/engine (唯一状态机 / 覆盖区间补洞 / Delivery ACK / 控制事件分页 / Tombstone / 内存 Typing)
        ├──> sdks/go/client (HTTP 控制面 18079 + TCP Binary Protobuf 5148)
        └──> internal/store (JSONEngineStore：按 userId 隔离的原子 JSON v2 存储，满足 engine.Store & CoverageStore)
```

- 服务端 `message_protocol.proto` 是 TCP/WS 的唯一协议源。CheeseBox 只能使用 `sdks/go/proto` 的生成类型，不能维护 JSON envelope、手写协议模型或第二份 Proto。
- HTTP 仅承载登录、ticket 和查询/同步控制面；实时消息和控制通知走 TCP Protobuf。
- CheeseBox 不直连 MongoDB、Redis、Kafka 或 Dubbo，也不在 UI 层复写 SDK 的鉴权、重连、seq 同步策略。

## 目录

| 路径 | 职责 |
| --- | --- |
| `cmd/cheesebox` | 唯一应用入口，装配运行时配置和 TUI。 |
| `internal/config` | 环境变量读取；默认 all-in-one API 为 `http://127.0.0.1:18079`，TCP 为 `127.0.0.1:5148`。 |
| `internal/store` | `JSONEngineStore`（实现 `sdks/go/engine.Store` 与 `CoverageStore` 的用户隔离原子 JSON v2 持久化）与 `AppStore`（纯 UI 展示投影）。 |
| `internal/ui` | Bubble Tea Model、View 与用户交互状态；仅委托 `sdks/go/engine` 并订阅其类型化事件。 |
| `sdks/go` | 通用客户端协议、同步与状态机（`sdks/go/engine`）的唯一提供方。 |

## 生命周期

1. 读取 `CHEESEBOX_*` 环境变量，未配置时使用 all-in-one 默认地址。
2. 通过 SDK 调用 HTTP 登录并申请 TCP ticket。
3. SDK 建立 TCP Binary Protobuf 连接，负责认证、心跳、重连与同步游标修复。
4. UI 订阅 SDK 的消息与控制事件；实时消息与 pending delivery 高水位同步落入用户隔离 store 后，SDK 才提交设备级 delivery 高水位；服务端响应后删除 pending，登录/重连会使用同一 opId 重放未完成确认。发送方按 broker ACK、delivery notify 和单聊 peer read notify 更新展示状态。
   撤回 notify 以 `serverMsgId + mutationVersion` 幂等覆盖消息；通知先到时暂存 tombstone，消息后到仍必须隐藏原内容。
   输入中信号仅保存在内存：客户端对 START 节流，按服务端 `expiresAt` 自动清理，并在提交、清空或离开输入框时尽力发送 STOP；不得写入本地消息历史。
5. 断线或重启后，SDK 从服务端拉取同步结果；本地状态不是真相来源。
6. 服务端发出 `FORCE_LOGOUT` 后，SDK 先清除 token、用户身份与同步游标，再向 UI 发布类型化事件；UI 清理当前账号内存态并回到登录页。按用户隔离的磁盘历史不删除，且强制下线后不自动重连。

会话生命周期显式区分 `logged_out → connecting → syncing → connected`，普通断线进入 `disconnected` 并允许手工重连，强制下线回到 `logged_out`。登录与重连后只有会话增量和可靠控制事件都同步完成，才进入 `connected`。

离线控制事件按用户维度 cursor 分页拉取：每页先幂等应用已读、送达和撤回，再持久化 `nextCursor`；持久化失败时停止后续分页。typing 仍是短 TTL 尽力通知，不从离线事件恢复。

好友申请列表与处理走 SDK HTTP API；TCP 70–72 仅作为 roster 失效信号触发刷新，不作为聊天消息写入本地历史。
会话删除走 SDK HTTP API；只有服务端确认成功后，UI 才删除本地会话摘要、缓存消息与派生高水位。该操作不删除服务端历史消息。

## 开发与验证

```bash
cd sdks/go
go generate ./proto
go test ./...

cd ../../apps/CheeseBox
go test ./...
go run ./cmd/cheesebox
```

新增 UI 能力前，先在 SDK 提供通用契约；CheeseBox 只负责将其绑定到界面。富媒体与管理类入口尚未实现时，应显式展示能力缺口，不得绕过 SDK 直连服务端基础设施。

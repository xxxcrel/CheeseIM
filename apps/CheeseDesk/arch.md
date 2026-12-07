# CheeseDesk 架构

> **状态：权威。** CheeseDesk 是 CheeseIM 的轻内存桌面端客户端，核心采用无 UI 依赖的 Go 引擎（`cheesecore`），通过两套原生外壳呈现：macOS 原生 SwiftUI（Liquid Glass）与跨平台 Wails v3 + React/TypeScript。

## 分层架构

```text
Shell A（macOS 原生）: SwiftUI + CheeseCoreClient (macos/)
    -> Unix Domain Socket NDJSON IPC v1 (protocol/ipc_v1.md)
    -> cmd/cheesecore + internal/ipc (子进程 Helpers/cheesecore)

Shell B（跨平台 WebView）: React + TypeScript (OS Native WebView: WKWebView / WebView2 / WebKitGTK)
    -> Wails v3 Auto-Generated Service Bindings & 24ms Batched Events
    -> internal/service (Auth / Chat / Roster / Search / Settings / Window)

共享无头核心（Go）:
    -> internal/core (Runtime / Auth / Chat / Roster / Search / Settings / Events)
    -> sdks/go/engine (状态机 / 缺口修复 / Delivery ACK / 控制事件分页 / Tombstone / 内存 Typing)
        ├──> sdks/go/client (HTTP 控制面 18079 + TCP Binary Protobuf 5148，无状态 HS256 IM Token 鉴权)
        └──> internal/store (按 userId 隔离 SQLite WAL + FTS5)
```

## 内存控制边界

- **无内置 Chromium**：macOS 原生外壳纯 SwiftUI 零 WebView；跨平台外壳直接复用系统原生 WebView。
- **Go 持有重负载**：长连接、Protobuf 编解码、SQLite 历史库、FTS5 全文检索、合批事件推送均在 `internal/core`（Go）侧完成。
- **前端窗口化渲染**：原生 SwiftUI 与 React 前端均按需窗口化渲染（WebView 侧使用 `@tanstack/react-virtual` 与上限 200 条的激活会话滑动窗口），切换会话即时释放旧消息数组。
- **托盘常驻模式**：Wails 模式下默认关闭主窗销毁 WebView 进程，仅保留 Go 引擎维持 TCP 长连接、落盘新消息并发送设备送达 ACK；点击托盘重建主窗并从 SQLite 恢复界面。
- **独立副窗与本地媒体流**：Wails 外壳支持 `WindowService.OpenPopoutConversation` 独立副窗及 `/local-media/*` 磁盘流式中间件，不向 JS 堆注入 Base64 媒体数据。

## 协议不变量

- `SaveIncomingWithDeliveryAck` 在单个 SQLite 事务内原子写入消息与 `pending_delivery_acks`，提交后再调用 `AckDeliveredWithOperationID`；重连按原 `operationId` 重放。
- `ApplyControlEventPage` 在单个 SQLite 事务内幂等应用已读、送达、撤回并推进 `control_cursor`，失败立即中止后续分页。
- `FORCE_LOGOUT` 清除内存态与 token 并断开连接，保留 `{dataDir}/users/{base64url(userId)}/im.db` 历史库，且不自动重连。
- 会话删除必须先获服务端 HTTP 确认成功，再清理本地 SQLite 记录。

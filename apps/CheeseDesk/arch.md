# CheeseDesk 架构

> **状态：权威。** CheeseDesk 是 CheeseIM 基于 Wails v3 + React/TypeScript 的轻内存桌面端客户端。

## 分层架构

```text
React + TypeScript (OS Native WebView: WKWebView / WebView2 / WebKitGTK)
    -> Wails v3 Auto-Generated Service Bindings & 24ms Batched Events
    -> internal/service (Auth / Chat / Roster / Search / Window)
    -> sdks/go/engine (状态机 / 缺口修复 / Delivery ACK / 控制事件分页 / Tombstone / 内存 Typing)
        ├──> sdks/go/client (HTTP 控制面 18079 + TCP Binary Protobuf 5148)
        └──> internal/store (按 userId 隔离 SQLite WAL + FTS5)
```

## 内存控制边界

- **无内置 Chromium**：直接复用系统原生 WebView。
- **Go 持有重负载**：长连接、Protobuf 编解码、SQLite 历史库、FTS5 全文检索、合批事件推送均在 Go 侧完成。
- **前端窗口化渲染**：会话列表与聊天消息流均采用 `@tanstack/react-virtual` 虚拟滚动；Zustand 仅保留当前激活会话滑动窗口（上限 200 条），切换会话即时释放旧消息数组。
- **托盘常驻模式**：默认关闭主窗销毁 WebView 进程，仅保留 Go 引擎维持 TCP 长连接、落盘新消息并发送设备送达 ACK；点击托盘重建主窗并从 SQLite 恢复界面。
- **独立副窗**：支持通过 Wails v3 `WindowService.OpenPopoutConversation` 打开独立会话副窗，关闭即销毁。
- **本地媒体流**：预留 `/local-media/*` Asset Middleware 从磁盘缓存流式返回，不向 JS 堆注入 Base64 媒体数据。

## 协议不变量

- `SaveIncomingWithDeliveryAck` 在单个 SQLite 事务内原子写入消息与 `pending_delivery_acks`，提交后再调用 `AckDeliveredWithOperationID`；重连按原 `operationId` 重放。
- `ApplyControlEventPage` 在单个 SQLite 事务内幂等应用已读、送达、撤回并推进 `control_cursor`，失败立即中止后续分页。
- `FORCE_LOGOUT` 清除内存态与 token 并断开连接，保留 `{dataDir}/users/{base64url(userId)}/im.db` 历史库，且不自动重连。
- 会话删除必须先获服务端 HTTP 确认成功，再清理本地 SQLite 记录。

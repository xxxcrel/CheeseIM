# sdks/mobile

CheeseMobile 独立 Go 核心模块，封装单账号隔离 SQLite 存储与 gomobile 进程内薄绑定。SQLite 驱动（`modernc.org/sqlite`）隔离在本模块内，不引入 `sdks/go`。

## 目录结构

| 路径 | 职责 |
|---|---|
| `store/` | 单账号 SQLite Store：实现 `engine.Store`、`CoverageStore`、`SendRejectionStore`、`MutationCursorStore` 及移动端 Outbox、分页、草稿、附件、归属校验与版本化迁移 |
| `binding/` | gomobile 进程内绑定：仅导出 `Start`、`Submit`、`Cancel`、`Close` 与 `EventSink`（基础类型与 `[]byte`）；提供有界请求队列、`(sessionEpoch, requestID)` 至多一次完成、25ms 会话事件合并及代际隔离 |
| `scripts/build-xcframework.sh` | 构建 `CheeseIMCore.xcframework` 并生成 SHA-256 校验清单 |
| `scripts/build-aar.sh` | 构建 Android `cheeseim-core.aar` 并生成 SHA-256 校验清单 |

## 核心约束

- **归属与版本**：打开库时强制核对 `account_meta` 的 `(env, app_id, user_id, install_id)`，不匹配返回 `ErrOwnershipMismatch`；schema 版本高于 `CurrentSchemaVersion` 时拒绝降级写入（`ErrSchemaVersionTooNew`）。
- **稳定行标识与唯一索引**：`messages` 以 `local_id` 为稳定主键，对 `(conversation_id, seq) WHERE seq > 0`、`(conversation_id, server_msg_id) WHERE server_msg_id != ''`、`(conversation_id, sender_id, client_msg_id) WHERE client_msg_id != ''` 和 `(conversation_id, intent_id) WHERE intent_id != ''` 建部分唯一索引。
- **持久发送**：`EnqueueText` 在单事务内写入消息、Outbox、更新会话预览并清除草稿；`client_msg_id` 限制 ≤ 16 字节；相同意图幂等返回原 `local_id`，同 ID 不同载荷返回 `ErrPayloadConflict`。
- **事件合并与高优先级**：同会话 `messages_changed` 在 25ms 窗口内合并；`force_logout`、`auth_error`、`request_result` 直通不合并、不丢弃。

## 验证与构建

```bash
# 离线竞态单测
cd sdks/mobile && go test -race -count=1 ./...

# 构建 iOS XCFramework（需预先安装 gomobile）
./scripts/build-xcframework.sh

# 构建 Android AAR（需预先安装 gomobile）
./scripts/build-aar.sh
```

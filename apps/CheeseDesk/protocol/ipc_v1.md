# CheeseDesk Local IPC Protocol (v1)

## 1. 传输与帧格式

- 传输通道：Unix Domain Socket（`AF_UNIX` / `SOCK_STREAM`，套接字文件权限 `0600`）。
- 帧格式：NDJSON（UTF-8 JSON 单行消息，`\n` 结尾，单帧上限 8 MiB）。
- 单连接双工：同一连接同时承载客户端 RPC 请求/响应与服务端事件推送。

## 2. 消息信封

### RPC 请求（Client → Core）

```json
{"id": 1, "method": "auth.getDefaults", "params": {}}
```

### RPC 响应（Core → Client）

```json
{"id": 1, "result": {"apiBaseUrl": "http://127.0.0.1:18079", "tcpAddr": "127.0.0.1:5148"}}
```

```json
{"id": 1, "error": {"code": "invalid_params", "message": "手机号和密码不能为空"}}
```

### 服务端推送事件（Core → Client，无 `id` 字段）

```json
{"event": "chat:batch_update", "data": {}}
```

事件类型：
- `session:state`
- `chat:batch_update`
- `chat:typing`
- `roster:updated`
- `session:force_logout`
- `app:error`
- `desk:incoming_notification`

## 3. RPC 方法清单

| 命名空间 | 方法 |
| --- | --- |
| `system` | `system.ping`, `system.shutdown` |
| `auth` | `auth.getDefaults`, `auth.getSession`, `auth.loginWithPhone`, `auth.loginWithToken`, `auth.reconnect`, `auth.logout` |
| `chat` | `chat.listConversations`, `chat.openConversation`, `chat.loadOlderMessages`, `chat.sendText`, `chat.markRead`, `chat.revokeMessage`, `chat.sendTyping`, `chat.setActiveConversation`, `chat.deleteConversation`, `chat.setConversationPinned`, `chat.setConversationReceiveOpt` |
| `roster` | `roster.get`, `roster.refresh`, `roster.addFriend`, `roster.acceptFriendRequest`, `roster.rejectFriendRequest`, `roster.cancelFriendRequest`, `roster.listBlacklist`, `roster.blockUser`, `roster.unblockUser`, `roster.createGroup`, `roster.addGroupMembers`, `roster.removeGroupMembers`, `roster.dismissGroup` |
| `search` | `search.messages` |
| `settings` | `settings.getPreferences`, `settings.savePreferences`, `settings.getUserReceiveOption`, `settings.updateUserReceiveOption`, `settings.updateNickname`, `settings.kickoffAllDevices`, `settings.kickoffDevice`, `settings.getDiagnostics` |

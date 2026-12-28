# CheeseIM 协议总览

> 状态：权威。协议字段的唯一事实源是 `server/common/common-api/src/main/proto/message_protocol.proto`。

## 传输边界

- TCP 与 WebSocket 使用 `ProtoClientEnvelope` / `ProtoServerEnvelope`；WebSocket 只接受 Binary Frame。
- HTTP 控制面保持 JSON 编码和既有 URL，HTTP Request/Response 只存在于 postdesk Controller 层。
- conversation、friend、group 的跨语言字段语义由同一 proto 中的 `ProtoConversation*`、`ProtoFriend*`、`ProtoGroupSummary` 定义。JSON 使用 Protobuf 默认 lowerCamelCase 字段名。
- Redis/Kafka/Chronicle 的内部消息不是客户端控制协议。

## 实时命令

| 能力 | 客户端 payload | 服务端 payload |
| --- | --- | --- |
| 发消息 | `ProtoMessage` | `ProtoChatSendAck` / `ProtoMessage` |
| 设备送达 | `ProtoChatDeliveryAckCommand` | `ProtoChatDeliveryNotify` |
| 已读 | `ProtoChatReadCommand` | `ProtoChatReadNotify` |
| 撤回 | `ProtoChatRevokeCommand` | `ProtoChatRevokeNotify` |
| 输入中 | `ProtoChatTypingCommand` | `ProtoChatTypingNotify` |
| 强制下线 | — | `ProtoForceLogoutNotify` |

发送成功回执 `ProtoChatSendAck.accepted_state = CHAT_SEND_BROKER_ACCEPTED` 仅确认队列受理。持久消息由 `postmaster` 在历史事务内分配最终 `seq`，提交后再发布投递。若已获队列受理的群消息在 `postmaster` 权威权限复核中被拒绝（且无已提交历史映射），服务端持久化 `ControlEventTypeEnum.MESSAGE_SEND_REJECTED(7)` 并尽力向发送方在线推送 `CHAT_RECV`（`content_type = 7004`），客户端据此将消息状态收敛为 `failed`（离线端通过 `/api/im/conversations/control-events` 补齐）。已读水位由独立的已读命令推进。

设备送达 ACK 只能在消息成功写入客户端持久化存储后发送。客户端必须持久化待确认的 `operationId + conversationId + maxDeliveredSeq`，以同一 operationId 重试，并在收到对应服务端响应后删除。

## 控制面模型

`ProtoMessageOptions` 包含 5 个生效布尔选项（原 tag `2, 6, 8` 已标记 `reserved`）。客户端经 TCP/WS `CHAT_SEND` 提交的 `options` 会被网关置空，仅服务端策略与内部 `NotificationSender` 生效：

| 字段 | 状态 | 执行方与语义 |
| --- | --- | --- |
| `needHistory` | 已执行 | `postmaster` 控制是否写入历史消息块 |
| `needUnreadCount` | 已执行 | `postmaster` 热未读累加与历史存储层（`storage-jdbc` / 扩展适配器）冷重算均按该位计入未读 |
| `needOnlinePush` | 已执行 | `postmaster` 控制是否发布在线投递事件 |
| `needOfflinePush` | 已执行 | `common-core` 发送管线（`postoffice`/`postmaster`）免打扰策略覆盖、`postman` 离线事件门控与 `postbox` 离线推送读取该位 |
| `notification` | 已执行 | `common-core` / `postoffice` / `postmaster` / `postman` 用于区分通知流（含 `n:`/`ng:` 路由与免打扰判断） |

- 好友：`ProtoFriend`、`ProtoFriendRequest`、`ProtoSendFriendRequestCommand`、`ProtoHandleFriendRequestCommand`
- 群摘要：`ProtoGroupSummary`
- 会话：`ProtoConversation`、`ProtoConversationSyncCursor`、`ProtoConversationSyncResult`、`ProtoConversationCommand`

这些类型约束跨语言字段名称、类型和可选性，但不允许下层 Service 依赖 HTTP DTO。协议演进必须保持字段号，删除字段时使用 `reserved`，修改后同时生成 Java 与 Go 代码。

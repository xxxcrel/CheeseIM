# TCP / WebSocket Protocol

CheeseIM 的 TCP 与 WebSocket 长连接协议统一使用 Protobuf envelope。协议事实以 `server/common/common-api/src/main/proto/message_protocol.proto` 为准；本文只描述当前实现的交互约束。

## 连接入口

| 协议 | 默认端口 | 说明 |
| --- | --- | --- |
| TCP | `5148` | 原始 TCP 连接，使用长度帧承载 Protobuf envelope。 |
| WebSocket | `5147` | 默认 path `/ws`，二进制消息承载同一套 Protobuf envelope。 |

## 认证流程

客户端必须先通过 HTTP 登录并申请长连接 ticket：

1. `POST /api/auth/login` 获取 access token。
2. `POST /api/im/ws-ticket` 使用 access token 获取 ticket。
3. 建立 TCP/WS 连接。
4. 发送 `ProtoClientEnvelope.auth.ticket`。
5. 服务端返回 `ProtoServerEnvelope.auth`。

连接认证成功后，`postoffice` 会将连接绑定到 user/device/platform，并写入在线路由。

## Envelope

客户端上行使用 `ProtoClientEnvelope`：

| oneof | 说明 |
| --- | --- |
| `auth` | 长连接认证请求，包含 HTTP 签发的 ticket。 |
| command `HEARTBEAT` | 心跳无 payload，不属于 `ProtoClientEnvelope.oneof`。 |
| `chat_message` | 客户端发送的 `ProtoMessage`。 |
| `chat_read` | 已读高水位控制命令。服务端校验会话成员与 `maxSeq` 后单调推进 readSeq。 |
| `chat_revoke` | 消息撤回控制命令。服务端校验发送者与两分钟窗口后写入 mutation overlay。 |
| `chat_typing` | 输入中瞬时控制命令。仅通知当前在线目标，服务端 TTL 固定在 3-5 秒，不写入普通消息链路。 |
| `chat_delivery_ack` | 仅限规范单聊（`s:<min>:<max>`）设备按会话批量确认 `max_delivered_seq`；必须携带当前连接 `device_id` 与幂等 `op_id`。群聊（`g:`）与通知（`n:`/`ng:`）不上报设备送达，网关直接返回 `INVALID_PARAM`。 |

服务端下行使用 `ProtoServerEnvelope`：

| oneof | 说明 |
| --- | --- |
| `connect` | 建连响应。 |
| `auth` | 认证结果。 |
| `heartbeat` | 心跳响应。 |
| `chat_send_ack` | broker 已可靠接收消息的 ACK；`accepted_state=CHAT_SEND_BROKER_ACCEPTED`，不代表历史已持久化或接收设备已送达。 |
| `chat_message` | 服务端投递给客户端的消息。 |
| `error` | 协议或业务错误。 |
| `chat_read_notify` | 已读高水位变更通知。通过 control-event outbox 可靠补偿，客户端可按 cursor 补齐。 |
| `chat_revoke_notify` | 撤回 mutation 通知。通过 control-event outbox 可靠补偿，历史查询仍以 mutation overlay 为准。 |
| `chat_typing_notify` | 输入中通知。短 TTL 瞬时状态，不触发离线推送；到期即失效。 |
| `chat_delivery_notify` | 接收设备送达高水位变化；单聊发送方可据此派生 `seq <= delivered_seq` 已送达。 |
| `force_logout` | 强制下线通知，含 reason/session/device/occurred_at。 |
| `server_goaway` | 网关节点优雅排空通知（`CommandType.SERVER_GOAWAY(38)`），含 reason 与建议重连抖动区间；客户端收到后应主动切换并重连其他健康网关节点。 |

## Error

TCP 与 WebSocket 网关统一通过 `GatewayErrorMapper` 输出公共业务数字码与安全英文提示，不再返回 HTTP 样式数字（如 `400`/`401`/`403`/`500`/`503`）或透传内部异常原文。

- **TCP 命令 `90`（`TCP_ERROR_RESP`）**：32 字节固定帧头携带 `msgType = 90` 与 16 字节 `requestId`（协议解码前无法提取请求 ID 时保持全零空值，不伪造客户端请求），payload 为 `ProtoErrorResponse` 字节（`int32 code = 1; string message = 2;`）。
- **WebSocket**：发送 `BinaryWebSocketFrame`，payload 为 `ProtoServerEnvelope`（`command = 90`、`request_id` 沿用客户端请求外层 `request_id`、`error = ProtoErrorResponse(code, message)`）。

### 常见网关与业务错误码

| 业务码 | 枚举名 | 动作建议 | 连接语义 | 典型场景 |
| --- | --- | --- | --- | --- |
| `1001` | `INVALID_PARAM` | `REJECT` | 保持连接 | 请求体缺失、Protobuf 解析失败、参数校验不合法 |
| `1003` | `TOKEN_INVALID` | `REAUTHENTICATE` | 关闭连接 | `AUTH` 或会话复核发现令牌无效或已过期 |
| `1004` | `MSG_SEND_FAILED` | `REJECT` | 保持连接 | 单聊拉黑或拒收 |
| `1005` | `INTERNAL_ERROR` | `UNKNOWN` | 视阶段而定 | 网关内部或下游返回未知/空结果 |
| `1006` | `RATE_LIMITED` | `BACKOFF` | 认证阶段关闭；发送阶段保持 | `AUTH` 准入限流；`CHAT_SEND` 单连接在途并发超限 |
| `1009` | `AUTHENTICATION_FAILED` | `REJECT` | 关闭连接 | 令牌已被撤销或登录态失效 |
| `1010` | `USER_BANNED` | `REJECT` | 关闭连接 | 账号已被封禁 |
| `1501` | `MESSAGE_REVOKE_WINDOW_EXPIRED` | `REJECT` | 保持连接 | `CHAT_REVOKE` 超出撤回时间窗口 |
| `1502` | `MESSAGE_NOT_FOUND` | `REJECT` | 保持连接 | 目标消息不存在或会话内不可见 |
| `1503` | `MESSAGE_REVOKE_FORBIDDEN` | `REJECT` | 保持连接 | 无权撤回目标消息 |
| `1504` | `MESSAGE_MUTATION_CONFLICT` | `BACKOFF` | 保持连接 | 撤回并发冲突 |
| `1701` | `CONNECTION_NOT_AUTHENTICATED` | `RECONNECT` | 保持连接 | 未认证连接发送受保护业务命令 |
| `1702` | `FRAME_TOO_LARGE` | `REJECT` | 保持连接 | `CHAT_SEND` 信封体或消息内容超过长度上限 |
| `1703` | `NODE_DRAINING` | `RECONNECT` | 关闭连接 | 节点正在排空期间收到 `AUTH` |
| `1901` | `SERVICE_MAINTENANCE` | `BACKOFF` | 保持连接 | 维护只读或群发送关闭 |
| `1902` | `SERVICE_UNAVAILABLE` | `BACKOFF` | 保持连接 | 业务队列满载或下游依赖暂不可用 |

### 协议错误示例

1. **撤回超时限（`CHAT_REVOKE`，`request_id = "req-revoke-1501"`）**
   - 服务端不关闭连接，返回 `command = 90`、`request_id = "req-revoke-1501"`：
   - `error.code = 1501`
   - `error.message = "Message can no longer be recalled because the time limit has expired."`
2. **未认证命令（`CHAT_SEND`，`request_id = "req-unauth-1701"`）**
   - `error.code = 1701`
   - `error.message = "Connection is not authenticated."`
3. **帧超限（`CHAT_SEND`，`request_id = "req-large-1702"`）**
   - `error.code = 1702`
   - `error.message = "Message frame exceeds the maximum allowed size."`
4. **节点排空认证拒绝（`AUTH`，`request_id = "req-drain-1703"`）**
   - 服务端回写错误后主动关闭连接：
   - `error.code = 1703`
   - `error.message = "Server is temporarily unavailable. Please reconnect."`

## Message

消息 `options` 的逐字段支持矩阵见 `docs/PROTOCOL.md`：网关接收客户端 `CHAT_SEND` 时会清除客户端传入的 `options`；服务端侧支持 `needHistory`、`needUnreadCount`、`needOnlinePush`、`needOfflinePush`、`notification` 五个策略位。

`ProtoMessage` 是长连接与历史同步共享的消息结构，核心字段包括：

| 字段 | 说明 |
| --- | --- |
| `client_msg_id` | 客户端生成的幂等 ID。 |
| `server_msg_id` | 服务端生成的消息 ID。 |
| `sender_id` / `receiver_id` | 发送方与接收方。 |
| `group_id` | 群聊群 ID；单聊为空。会话 ID 由 `chat_type` 与发送/接收/群标识派生，不是 `ProtoMessage` 字段。 |
| `chat_type` | 聊天类型，例如单聊、群聊。 |
| `content_type` | 内容类型。 |
| `seq` | 会话内消息序列，由服务端分配。 |
| `send_time` / `create_time` | 发送与创建时间。 |
| `options` | 消息选项，例如是否计未读、是否持久化、是否离线推送。 |
| `offline_push_info` | 离线推送展示信息。 |
| `content` | 业务内容 bytes。 |

## 约束

- 客户端不能自增或信任本地 seq，最终 seq 由 `postmaster` 分配。
- 客户端发送消息后应以 `chat_send_ack.accepted_state` 判断 broker 接入结果；该 ACK 不能冒充设备送达。
- 客户端成功解析并写入本地单聊消息（规范 `s:<min>:<max>`）后，按 `(userId, deviceId, conversationId)` 合并最大 seq，再发送 `chat_delivery_ack`；服务端在单槽 `uc:s`（字段 `d:<deviceId>`）经 Redis Lua 单调推进并批量异步持久化。群聊（`g:`）与通知（`n:`/`ng:`）不上报 `chat_delivery_ack`，网关收到非单聊送达请求时直接返回 `INVALID_PARAM`。
- 历史补拉的回执范围由 SDK 决定。Go 打开会话读取历史不会补发设备送达。TS 的 `pullSeqRange` 仅在原登录会话仍有效时合并消息并对单聊收到的对端消息推进送达。
- 网关 `Channel.write` 成功仅表示传输层接受写请求，不更新 deliveredSeq；只有客户端显式 `chat_delivery_ack` 才能推进单聊设备送达状态。
- 历史同步通过 HTTP 会话同步接口按 seq range 拉取，不通过长连接补偿全部历史。
- `chat_read` / `chat_revoke` / `chat_typing` 均为已上线的类型化控制命令；客户端必须使用对应 oneof，不得伪装成 `chat_message` 或 JSON 命令体；`chat_read` 是唯一已读入口。
- 已读、撤回与 ACK 后群发送拒绝（`ControlEventType = 7` / 在线 `CHAT_RECV content_type = 7004`）均追加 `conversation_control_event`，离线端可经 HTTP control-events cursor 补齐；单聊送达（`chat_delivery_notify`）不写入 `conversation_control_event` outbox，改为 50ms 微批尽力在线直推，离线发件人通过 `/read-snapshots` 聚合返回的 `peerDeliveredSeq` 收敛最新水位；输入中仅使用 Redis 短 TTL 状态并尽力通知在线端，不进入可靠补偿。
- TCP 与 WebSocket frame 默认最大 64 KiB；`CHAT_SEND` envelope body 同样默认 64 KiB。文本默认最大 16 KiB，自定义内容 64 KiB，富媒体 metadata 与其他内容 32 KiB，均可通过 `CHEESEIM_POSTOFFICE_*_MAX_FRAME_LENGTH` 和 `CHEESEIM_MESSAGE_MAX_*` 环境变量调整。
- 已废弃 JSON 命令体和旧回执枚举等历史协议概念。

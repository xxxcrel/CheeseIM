# CheeseWeb 架构说明

## 分层设计

```
src/
├── types/im.ts             # 领域模型与协议枚举（与 server/common-api 数值编码对齐）
├── protocol/
│   ├── jwt.ts              # 客户端无密钥解析 HS256 IM Token Claims
│   ├── protoCodec.ts       # 零代码生成膨胀的二进制 Protobuf Wire 编解码器
│   ├── httpClient.ts       # HTTP 控制面客户端（会话/消息/社交/群组/用户设置/S2S 开发接口）
│   └── wsClient.ts         # WebSocket Binary Frame 网关客户端（鉴权/心跳/Full Jitter 重连/指令收发）
├── engine/
│   ├── storage.ts          # localStorage（配置/会话）+ 有界 IndexedDB 用户缓存（内存降级）
│   └── syncEngine.ts       # 同步与状态协调引擎（增量同步、按 seq 拉取、控制事件追赶、乐观发送与水位派生）
├── store/webStore.ts       # Zustand 状态桥接层
└── components/             # 工作台视图组件（LoginView / NavRail / ConversationList / ChatPane / ConversationInspector / ContactsPane / SearchModal / CreateGroupModal / SettingsPane）
```

## 协议与同步链路

1. **建连与鉴权**：`CheeseWsClient` 连接 `/ws`（`binaryType = "arraybuffer"`），`onopen` 后立即发送 `CommandType.AUTH (10)` 携带 `ProtoAuthRequest{token}`；收到 `ProtoAuthResponse` 后进入 `connected` 状态，启动 25s 心跳（`CommandType.HEARTBEAT (20)`）并触发 `SyncEngine` 增量同步。
2. **会话与消息同步**：
   - 会话列表优先走 `GET /api/im/conversations/sync/incremental`，同步合并 `GET /api/im/conversations/read-snapshots` 与 `GET /api/im/conversations/max-seqs`。
   - 控制事件走 `GET /api/im/conversations/control-events` 追赶已读、撤回与送达高水位。
   - 消息历史按 `seq` 区间调用 `POST /api/im/conversations/sync/pull` 分页拉取。
3. **消息发送与状态机**：
   - 本地先插入 `deliveryState = "sending"` 的乐观消息；经 WS 发送 `CommandType.CHAT_SEND (30)`。
   - 收到 `CommandType.CHAT_SEND_ACK (31)` 后关联 `clientMsgId` 写入 `serverMsgId`，状态推进至 `broker_accepted`。
   - 收到对端 `CommandType.CHAT_DELIVERY (37)` 或 `CommandType.CHAT_READ (33)` 高水位通知后，自动派生 `seq <= watermark` 的己方消息状态为 `delivered` / `read`。
4. **本地缓存**：按 `userId` 分区持久化最近会话与每会话最多 200 条消息到 IndexedDB；主动登出或收到 `FORCE_LOGOUT` 时清理当前用户缓存，同时保留端点与外观偏好。

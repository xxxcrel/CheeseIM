# CheeseWeb 架构说明

## 分层设计

底层协议编解码、HTTP 控制面、WebSocket 网关与同步引擎已独立抽离至 `sdks/ts`（`@cheeseim/sdk`），CheeseWeb 仅维护浏览器宿主适配与界面装配：

```
src/
├── types/im.ts             # 复用 @cheeseim/sdk/types 与 @cheeseim/ui/types，扩展 Web 端专有配置类型
├── engine/
│   └── storage.ts          # Web 端 localStorage（设备 ID/端点/偏好/会话）与 @cheeseim/sdk IndexedDBUserCacheStore 复用
├── store/webStore.ts       # 实例化 @cheeseim/sdk CheeseSyncEngine（注入浏览器 readImageDimensions）的 Zustand 桥接层
└── components/             # Web 端舞台与顶栏扩展组件（共享业务视图归口至 @cheeseim/ui）
```

## 协议与同步链路

1. **建连与鉴权**：`CheeseWsClient` 连接 `/ws`（`binaryType = "arraybuffer"`），`onopen` 后立即发送 `CommandType.AUTH (10)` 携带 `ProtoAuthRequest{token}`；收到 `ProtoAuthResponse` 后进入 `connected` 状态，启动 25s 心跳（`CommandType.HEARTBEAT (20)`）并触发 `SyncEngine` 增量同步。
2. **会话与消息同步**：
   - 会话列表优先走 `GET /api/im/conversations/sync/incremental`，同步合并 `GET /api/im/conversations/read-snapshots` 与 `GET /api/im/conversations/max-seqs`。
   - 单聊读/送达高水位由 `GET /api/im/conversations/read-snapshots` 收敛；撤回通过会话 mutation 分页同步；待确认发送通过 `POST /api/im/conversations/{conversationId}/send-status` 核对。
   - 消息历史按 `seq` 区间调用 `POST /api/im/conversations/sync/pull` 分页拉取。
3. **消息发送与状态机**：
   - 本地先插入 `deliveryState = "sending"` 的乐观消息；经 WS 发送 `CommandType.CHAT_SEND (30)`。
   - 收到 `CommandType.CHAT_SEND_ACK (31)` 后关联 `clientMsgId` 写入 `serverMsgId`，状态推进至 `broker_accepted`。
   - 收到对端 `CommandType.CHAT_DELIVERY (37)` 或 `CommandType.CHAT_READ (33)` 高水位通知后，自动派生 `seq <= watermark` 的己方消息状态为 `delivered` / `read`。
4. **本地缓存**：按 `userId` 分区持久化最近会话与每会话最多 200 条消息到 IndexedDB；主动登出或收到 `FORCE_LOGOUT` 时清理当前用户缓存，同时保留端点与外观偏好。缓存没有服务端版本失效机制，启动同步按增量游标合并已缓存内容。

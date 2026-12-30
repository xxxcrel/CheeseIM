# @cheeseim/sdk

CheeseIM 官方 TypeScript / JavaScript 客户端 SDK，零运行时依赖，同时支持 **浏览器** 与 **Node.js (18+)**。

## 包含模块

- `types`：协议枚举（`CommandType`、`ChatType`、`ContentType`、兼容旧客户端的 `ControlEventType`、`PlatformType` 等）与 IM 领域模型。
- `protocol`：
  - `protoCodec`：零代码生成膨胀的二进制 Protobuf Wire 编解码器（对齐 `message_protocol.proto`）。
  - `jwt`：无密钥解析 HS256 IM Token Claims。
  - `CheeseHttpClient`：HTTP 控制面客户端（会话、消息、社交、群组、媒体直传与下载授权），支持注入自定义 `fetch`。
  - `CheeseWsClient`：WebSocket Binary Frame 网关客户端（鉴权、心跳测速、Full Jitter 重连），支持注入自定义 `WebSocket` 构造器并兼容 Node `Buffer` 帧。
- `engine`：
  - `CheeseSyncEngine`：增量同步、按 `seq` 拉取、会话消息 mutation 分页、乐观发送与已读/单聊送达高水位派生。撤回状态从 mutation 同步；`/api/im/conversations/control-events` 只保留空页兼容响应。
  - 发送拒收处理：网关实时 `MESSAGE_SEND_REJECTED` 通知与历史拉取返回的拒收状态都会收敛未提交的乐观消息；已提交消息不会被拒收降级。
  - `MemoryUserCacheStore` / `IndexedDBUserCacheStore`：可替换的本地缓存实现（无 `indexedDB` 时自动降级内存），按用户隔离并限制每会话缓存消息数量。

## 快速使用

### 浏览器端

```ts
import { CheeseSyncEngine, IndexedDBUserCacheStore } from "@cheeseim/sdk";

const engine = new CheeseSyncEngine(
  { apiBaseUrl: "http://127.0.0.1:18079", wsUrl: "ws://127.0.0.1:5147/ws" },
  {
    onConversationsChanged: (list) => console.log("conversations", list.length),
    onMessagesChanged: (convId, msgs) => console.log(convId, msgs.length),
  },
  {
    cacheStore: new IndexedDBUserCacheStore(),
  },
);
```

### Node.js 端

Node.js 22+ 已内置全局 `fetch` 与 `WebSocket`，可直接运行；Node.js 18–20 可通过 `options.webSocket` 注入 `ws`：

```ts
import { CheeseSyncEngine, MemoryUserCacheStore, PlatformType } from "@cheeseim/sdk";
// Node.js 18-20 如无全局 WebSocket，可传入 ws：
// import WebSocket from "ws";

const engine = new CheeseSyncEngine(
  { apiBaseUrl: "http://127.0.0.1:18079", wsUrl: "ws://127.0.0.1:5147/ws" },
  {
    onConnectionChanged: (state) => console.log("ws state:", state),
  },
  {
    cacheStore: new MemoryUserCacheStore(),
    // webSocket: WebSocket,
  },
);

await engine.startSession({
  token: "<IM_TOKEN>",
  userId: "user-1",
  deviceId: "node-bot-1",
  platformId: PlatformType.CLI,
  nickname: "Bot",
  loginMode: "token",
});
```

## 构建与测试

```bash
cd sdks/ts
npm install
npm run build
npm run typecheck
npm test
```

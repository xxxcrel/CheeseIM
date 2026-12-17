# AGENTS.md — CheeseIM TypeScript SDK 开发规范

## 模块定位与边界

- `sdks/ts`（包名 `@cheeseim/sdk`）是 CheeseIM 官方独立 TypeScript/JavaScript 客户端 SDK，支持 **Browser** 与 **Node.js (18+)** 双运行时，**零运行时外部依赖**。
- 与 `apps/`（`@cheeseim/ui`、`CheeseWeb`、`CheeseDesk`）、`server/`、`sdks/go/` 保持单向解耦：`apps/*` 消费 `@cheeseim/sdk`，SDK 不得反向引入 React / Zustand / DOM 强依赖或 UI 包。
- 协议唯一事实来源为 `server/common/common-api/src/main/proto/message_protocol.proto` 与 `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/*`。

## 核心约束

1. **严禁降级为 JSON WebSocket**：`CheeseWsClient` 仅使用 Binary Frame 收发 `ProtoClientEnvelope` / `ProtoServerEnvelope`，编解码集中在 `src/protocol/protoCodec.ts`。
2. **双运行时兼容**：
   - 禁止在顶层直接假定 `window`、`document`、`localStorage` 或 `indexedDB` 存在。
   - HTTP / WebSocket / 缓存 / 图片尺寸探测均支持构造器选项注入（`fetch`、`webSocket`、`cacheStore`、`readImageDimensions`）。
   - `CheeseWsClient` 接收二进制帧必须兼容 `ArrayBuffer`、`Blob` 与 `ArrayBufferView`（如 Node.js `Buffer` / `Uint8Array`）。
3. **认证与会话 ID 契约**：统一使用无状态 HS256 IM Token（`Authorization: Bearer <token>`）；会话 ID 仅允许 `s:` / `g:` / `n:` / `ng:` 前缀。

## 验证命令

```bash
cd sdks/ts
npm install
npm run build
npm run typecheck
npm test
```

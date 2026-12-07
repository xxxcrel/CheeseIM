# AGENTS.md — CheeseWeb 开发规范

## 模块边界

- `apps/CheeseWeb/` 为独立前端工程，与 `server/`、`sdks/go/`、`apps/CheeseDesk/` 解耦，不得引入 Wails 运行时或跨工程源码依赖。
- 协议变更必须以 `server/common/common-api/src/main/proto/message_protocol.proto` 和 `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/*` 为唯一事实来源。

## 核心约束

1. **严禁降级为 JSON WebSocket**：WebSocket 仅允许使用 Binary Frame 收发 `ProtoClientEnvelope` / `ProtoServerEnvelope` 二进制帧，编解码集中在 `src/protocol/protoCodec.ts`。
2. **认证契约**：统一使用无状态 HS256 IM Token（`Authorization: Bearer <token>`）；不得引入已废弃的 `/api/auth/login` 或 `/api/im/ws-ticket`。
3. **会话 ID 规范**：仅允许 `s:` / `g:` / `n:` / `ng:` 前缀，禁止新增其他前缀。
4. **状态分层**：UI 组件只通过 `useWebStore` 读写状态，不直接调用 `fetch` 或操作 `WebSocket`。
5. **视觉基线**：保持克制的工作台编辑风格（浅色暖石纸面 / 深色石墨表面 + 单一钴蓝强调色 + 1px 细线分隔），禁止堆叠渐变、发光阴影、多层毛玻璃与装饰性 emoji。

## 验证命令

```bash
cd apps/CheeseWeb
npm test
npm run build
```

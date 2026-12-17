# AGENTS.md — CheeseWeb 开发规范

## 模块边界

- `apps/CheeseWeb/` 为 Web 端工程，通过 `apps/` npm workspace 复用共享展示包 `@cheeseim/ui`（`apps/shared/cheese-ui`）与独立通信 SDK `@cheeseim/sdk`（`sdks/ts`）；与 `server/`、`sdks/go/`、`apps/CheeseDesk/` 运行时解耦，不得引入 Wails 运行时或服务端源码依赖。
- 底层 Protobuf 编解码、HTTP 控制面、WebSocket Binary Frame 网关与 `CheeseSyncEngine` 同步引擎统一归口在 `sdks/ts`，CheeseWeb 仅保留 Web 端 `localStorage` 偏好/会话持久化和 Zustand 桥接层。
- 协议变更必须以 `server/common/common-api/src/main/proto/message_protocol.proto` 和 `server/common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/*` 为唯一事实来源。

## 核心约束

1. **严禁降级为 JSON WebSocket**：WebSocket 仅允许使用 Binary Frame 收发 `ProtoClientEnvelope` / `ProtoServerEnvelope` 二进制帧，编解码集中在 `sdks/ts/src/protocol/protoCodec.ts`。
2. **认证契约**：统一使用无状态 HS256 IM Token（`Authorization: Bearer <token>`）；不得引入已废弃的 `/api/auth/login` 或 `/api/im/ws-ticket`。
3. **会话 ID 规范**：仅允许 `s:` / `g:` / `n:` / `ng:` 前缀，禁止新增其他前缀。
4. **状态分层**：共享 UI 组件仅经 `IMStoreProvider` / `useIMStore` 访问 `useWebStore` 实现的 `IMUIStore` 契约，不直接调用 `fetch` 或操作 `WebSocket`。
5. **视觉基线**：共享设计令牌、基础原语与业务视图归口在 `apps/shared/cheese-ui`（见 `apps/shared/cheese-ui/DESIGN_SYSTEM.md`）；`apps/CheeseWeb/src/components/` 仅保留 Web 舞台与顶栏扩展（`StageBackdrop`、`DynamicIslandPill`、`WallpaperSettingsSection`）。

## 验证命令

```bash
cd apps/CheeseWeb
npm test
npm run build
```

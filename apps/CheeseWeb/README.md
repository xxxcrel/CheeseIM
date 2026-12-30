# CheeseWeb

CheeseIM 的产品化 Web 客户端（React 19 + TypeScript + Vite 8 + Tailwind CSS v4），通过浏览器原生 WebSocket Binary Frame（Protobuf）与 HTTP 控制面直接接入 CheeseIM 服务端。

## 功能特性

- **无状态 HS256 IM Token 认证**：支持直接粘贴 IM Token 登录（客户端解析 `sub`/`did`/`pid` 声明），同时提供本地开发手机号快捷登录（调用 `/api/server/tokens`）。
- **二进制 Protobuf WebSocket 网关**：完整实现 `ProtoClientEnvelope` / `ProtoServerEnvelope` 编解码、心跳 RTT 测速、Full Jitter 指数退避重连、发送 ACK 关联、自动送达回执、已读水位、撤回、输入中提示与强制下线处理。
- **三栏工作台布局**：导航栏 + 会话列表（置顶分区、未读数、免打扰/屏蔽标记、草稿预览） + 虚拟化消息区（`@tanstack/react-virtual`、按时间分组、加载更早历史、引用回复、撤回、送达/已读状态） + 可折叠右侧会话详情抽屉。
- **社交与群组**：好友列表、好友申请（发出/收到/接受/拒绝/撤回）、黑名单管理、建群弹窗与群成员增删/解散。
- **全局检索与诊断**：`⌘K` / `Ctrl+K` 检索会话与本地缓存消息；设置页提供主题（浅色/深色/跟随系统）、密度、发送快捷键、全局接收策略、设备踢出与实时连接诊断。

## 本地开发

1. 启动 CheeseIM 服务端（PostgreSQL + Redis + `bootstrap-all`）：
   - HTTP API 默认监听 `127.0.0.1:18079`
   - WebSocket 网关默认监听 `127.0.0.1:5147/ws`
2. 启动 CheeseWeb：

```bash
cd apps/CheeseWeb
npm install
npm run dev
```

Vite 开发服务器默认监听 `http://127.0.0.1:5173`，并自动将 `/api` 代理至 `http://127.0.0.1:18079`、`/ws` 代理至 `ws://127.0.0.1:5147`（可通过环境变量 `CHEESEWEB_API_TARGET`、`CHEESEWEB_WS_TARGET` 覆盖）。

## 测试与构建

```bash
npm test
npm run build
```

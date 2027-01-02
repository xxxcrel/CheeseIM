# CheeseIM for VS Code (`CheeseCode`)

CheeseIM 面向研发协作的 VS Code 桌面端扩展（`cheeseim.cheeseim-vscode`）。在编辑器内提供完整的单群聊实时通讯、项目群绑定、精确版本代码与单 Hunk Diff 分享、脱敏日志、受信任 PR/MR/Issue 链接卡片、CI 流水线状态聚合以及声明式富文本 Bot 卡片。

## 核心能力

### 1. 基础 IM 与多视图布局
- **双模式登录与密钥隔离**：支持标准 IM Token 登录与本地开发测试手机号登录；凭据保存在操作系统级 `SecretStorage`，按 `(apiBaseUrl, wsUrl, userId)` 隔离。
- **三视图协同**：左侧 Activity Bar 会话与通讯录视图（`cheeseim.conversations`）、编辑器主聊天 Tab（`cheeseim.chat`）、可拖放至辅助侧边栏或底部的轻量侧栏聊天（`cheeseim.sideChat`），多视图共享同一长连接与同步引擎。
- **完整社交与会话管理**：添加好友、处理好友申请、发起单聊、创建群聊、双 Tab（`概览 | 设置`）会话详情抽屉（群公告、成员角色/禁言/移除、**独立群机器人分区**、置顶、通知策略、拉黑、删除会话、同步水位与工作区绑定）。
- **消息交互与媒体附件**：支持消息复制、引用回复、二次确认撤回（居中胶囊展示）、断线继续编辑草稿，以及经 Host 代理上传/下载/内联预览的图片、语音、视频和文件附件。
- **独立个人设置面板**：支持修改昵称、上传更换头像、配置发送快捷键（`Enter` / `Ctrl/⌘+Enter`）、消息密度（`舒适` / `紧凑`）、全局接收策略、在线设备管理与连接诊断。

### 2. 研发协作与 Git 集成
- **项目群绑定**：按规范化 Git 仓库标识绑定多个项目群与默认群，本地偏好存储不侵入仓库文件。
- **代码片段与版本定位（`[CheeseIM Code v1]`）**：
  - 干净提交文件锚定完整提交哈希与半开区间坐标，接收端在任意工作树状态下只读打开对应提交并高亮原文，不改写工作树；
  - 未提交改动标注「工作区快照」，仅在目标文件唯一匹配时定位，多处匹配安全降级；
  - 支持「仅片段」剥离仓库与路径信息。
- **Commit 摘要与原生 Diff（`[CheeseIM Commit v1]`）**：分享提交摘要，点击「查看提交」按需懒加载打开 VS Code 原生 `vscode.diff`（单文件）或 `vscode.changes`（多文件）；本机缺少提交对象且命中受信任托管域时，确认后可跳转托管平台提交页。
- **单文件单 Hunk Diff 分享（`[CheeseIM Diff v1]`）**：支持从工作树、暂存区或两次提交对比中选取单个 hunk，预览确认后发送；接收端具备两端对象时直接打开只读 `vscode.diff` 并定位到对应行号，否则安全展示只读补丁视图。
- **脱敏日志分享（`[CheeseIM Log v1]`）**：从选区或主动粘贴读取一次内容，自动清理 ANSI 转义并屏蔽认证头、令牌、Cookie 与个人路径，直接拒发私钥块，预览确认后方可发送。

### 3. PR / Issue 链接、CI 状态聚合与富文本 Bot 卡片
- **受信任 PR / MR / Issue 链接卡片**：纯本地识别 GitHub / GitLab / Gitee 及自定义受信任域的 HTTPS 链接，Host 端二次校验白名单并经确认后通过 `vscode.env.openExternal` 打开。
- **CI 状态卡片与流水线聚合条（`[CheeseIM CI v1]`）**：配合独立 Go 机器人 `apps/CheeseBot` 接收 GitHub Actions / GitLab CI / Gitea 构建通知；会话顶部按最高单调 `version` 聚合展示各流水线最新状态（迟到低版本不回退）；配置 `cheeseim.trustedBotUserIds` 后，非可信发件人模仿正文自动降级为纯文本。
- **声明式富文本 Bot 卡片（`[CheeseIM Card v1]`）**：内置 `alert` / `release` / `digest` / `custom` 四套模板与 `amber` / `emerald` / `rose` / `sky` / `violet` / `slate` 六种语义色条，支持 KPI 指标条、2 列字段网格、安全 Markdown 子集（`**加粗**`、`` `code` ``、无序列表）与受信任外链动作，全部以纯文本节点渲染，零 raw HTML。
- **侧边栏 CI / Bot 集成助手**：群聊「设置」内独立展示当前群机器人、一键复制群 ID / `cheesebot.json` / GitHub Actions YAML / `send-card` 示例命令，并一键维护本机可信 Bot 列表。

## 命令列表

| 命令 ID | 说明 |
| --- | --- |
| `cheeseim.signIn` / `cheeseim.signOut` | 登录 / 退出 CheeseIM |
| `cheeseim.openChat` / `cheeseim.openSideChat` | 打开编辑器聊天 Tab / 轻量侧栏聊天 |
| `cheeseim.openSettingsPanel` | 打开独立个人与常规设置面板 |
| `cheeseim.addFriend` / `cheeseim.manageFriendRequests` | 添加好友 / 处理好友申请 |
| `cheeseim.startDirectChat` / `cheeseim.createGroup` | 发起单聊 / 创建群聊 |
| `cheeseim.manageProjectGroups` | 关联当前 Git 仓库的项目群与默认群 |
| `cheeseim.sendSelection` | 分享当前编辑器选中代码到项目群 |
| `cheeseim.shareCommit` | 选择最近提交分享 Commit 摘要 |
| `cheeseim.shareDiffHunk` | 选取单文件单个 Git Diff hunk 分享到项目群 |
| `cheeseim.shareLog` | 脱敏分享选中或粘贴的日志 |

## 配置项

所有配置均为 `scope: "application"`（仅用户级生效，仓库无权覆盖）：

| 配置键 | 默认值 | 说明 |
| --- | --- | --- |
| `cheeseim.apiBaseUrl` | `http://127.0.0.1:18079` | CheeseIM HTTP 控制面地址（远端强制 `https://`） |
| `cheeseim.wsUrl` | `ws://127.0.0.1:5147/ws` | CheeseIM WebSocket 网关地址（远端强制 `wss://`） |
| `cheeseim.sendKey` | `enter` | 发送快捷键：`enter` 或 `mod+enter` |
| `cheeseim.density` | `comfortable` | 消息列表密度：`comfortable` 或 `compact` |
| `cheeseim.trustedHostingDomains` | `["github.com","gitlab.com","gitee.com"]` | 受信任的代码托管域白名单（用于 PR/MR/Issue、CI 与 Bot 卡片外链校验） |
| `cheeseim.trustedBotUserIds` | `[]` | 可信 CI / Bot 发送者用户 ID 列表；非空时仅白名单 Bot 渲染可信卡片并参与状态聚合 |
| `cheeseim.maxMessageBytes` | `16384` | 单条分享正文最大 UTF-8 字节数（范围 `1024–65536`） |
| `cheeseim.logRedactionPatterns` | `[]` | 额外自定义日志脱敏正则表达式列表 |
| `cheeseim.devServerApiSecret` | `""` | 仅限本地 standalone 开发测试手机号快速登录使用，生产分发保持为空 |

## 安全边界

- **Webview 强隔离**：CSP 默认拒绝并强制 `connect-src 'none'`，脚本采用随机 nonce，Webview 与共享协议层零 `vscode` / `node:*` / `@cheeseim/sdk` 导入，媒体预览由 Host 校验后经 Data URL 代理传入。
- **零自动网络与凭据转发**：不代查第三方仓库 API，不向 Webview 暴露 Token，不内置默认服务端管理密钥。
- **Workspace Trust 与非破坏性定位**：未受信工作区自动禁用 Git 与日志分享；代码与 Diff 定位严格只读，禁止自动 `checkout`、`pull` 或应用补丁。
- **零 HTML 注入**：所有外部消息与富文本卡片均以 React 文本节点渲染，禁止 `dangerouslySetInnerHTML` 与任意命令 URI。

## 本地开发、测试与打包

先编译 TypeScript SDK，再在 `apps/` 目录执行验证与 VSIX 打包：

```bash
cd sdks/ts && npm ci && npm run typecheck && npm test && npm run build

cd ../apps
npm ci
npm run typecheck -w cheeseim-vscode
npm test -w cheeseim-vscode
npm run build -w cheeseim-vscode
npm run test:host -w cheeseim-vscode
npm run package:vsix -w cheeseim-vscode
```

本地安装生成的 VSIX：

```bash
code --install-extension apps/CheeseCode/dist/cheeseim-vscode-*.vsix --force
```

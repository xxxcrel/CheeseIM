# CheeseIM for VS Code 研发协作与首版实施方案

**首版交付目标**是让两名开发者在不同目录打开同一仓库，用真实账号在项目群讨论一段代码，接收方能核对版本并定位原文。接收方的分支、暂存区和未保存内容保持原样。没有对应版本时仍能读到片段并知道定位失败的原因。

本文基线为 `9494fa5b`，按 `1.0.0` 分支 `96285f9c` 核对 [应用工作区](../apps/package.json)、[TS SDK](../sdks/ts/src/engine/syncEngine.ts) 和[消息协议](PROTOCOL.md)。P0 V1–V8 已落地 `apps/CheeseCode` 与 `sdks/ts`，完成单测 56/56、SDK 单测 60/60、宿主集成 A1–A9 17/17 与本地 VSIX 白名单打包；A10 主题/输入法/缩放手工验收与双人实机联调待在 VS Code Desktop 执行。

[工作区体验](#1-一次登录三个工作区视图) · [工程边界](#2-工程边界) · [SDK 接入](#3-真实接入与消息一致性) · [Webview 通信](#4-webview-通信与代码分享) · [执行单](#5-执行单与验收) · [项目与代码](#6-以仓库和代码位置组织协作) · [消息格式](#7-消息承载与跨端兼容) · [Bot](#8-bot-与-webhook) · [Agent](#9-agent-通讯与实施顺序)

| 范围 | 交付内容 | 验收入口 |
| --- | --- | --- |
| P0 基础聊天 | VS Code Desktop 本地扩展、Token 登录、会话列表、双视图、单聊和群聊文本 | 第 1–4 节定义行为，第 5 节执行 V1–V4 |
| P0 项目协作 | 本机群绑定、选区分享与高亮、只读版本定位、提交摘要、脱敏日志、本地 VSIX | 第 6–7 节定义格式与降级，第 5 节执行 V5–V8 |
| P1–P3 | Diff 与评审链接、结构化卡片、CI 通知、Agent 任务 | 第 6–9 节按阶段单独验收 |

首版沿用现有好友关系和群成员资格。好友管理、建群、通话、屏幕共享、成员在线状态、附件和市场发布不在交付范围内。

## 1. 一次登录，三个工作区视图

| 入口 | 展示与行为 | 生命周期 |
| --- | --- | --- |
| Activity Bar → CheeseIM | `cheeseim.conversations` WebviewView。搜索会话名、最近消息，按全部、未读、群聊筛选。展示头像、时间、未读数和当前选中项 | 列表隐藏后仍由宿主更新未读总数。空列表、同步中、离线、鉴权失败分开显示 |
| 点击会话或运行 `cheeseim.switchConversation` | Quick Pick 和列表使用相同数据。复用一个 `cheeseim.chat` WebviewPanel，在编辑器区域展示日期、消息、状态、输入区 | 重复打开聚焦现有标签。关闭只释放该视图订阅 |
| `cheeseim.openSideChat` | 显示独立的 `cheeseim.sideChat` WebviewView，与编辑器复用聊天组件。用户通过 VS Code 的“移动视图”把它放到辅助侧栏 | 两个聊天视图可显示不同会话。移动的是视图，编辑器标签保留。焦点决定当前会话 |

### 1.1 从打开项目到回复

1. 小林打开 `team/order`，在 CheeseIM 标题区登录。会话列表上方显示当前项目和“关联项目群”。选择“订单研发”和“订单值班”，将“订单研发”设为默认。两群排在项目分组内，最近会话区按 `conversationId` 去重。
2. 小林在 `src/Retry.java` 选中三行，右键分享。选择器预选“订单研发”，同时显示群 ID。切到“订单值班”只影响本次分享。预览先展示接收方、提交或快照标记，再展示实际发送的全文与字节数。
3. 小周在辅助侧栏收到消息。卡片提供“复制片段”和“定位代码”。点击定位后，在编辑器显示核对过的范围，侧栏保留会话和滚动位置。若缺少提交，显示短 ID 和“本地缺少该版本”，可复制完整 ID，不跳转到当前分支的同一行。
4. 小周回到输入区发送普通文本。小林切换到另一项目时，列表只改变项目分组。已打开的聊天、现有草稿和发送目标保持原会话，避免回复串群。

### 1.2 命令与空状态

下表命令 ID 统一加 `cheeseim.` 前缀。菜单条件仅控制可见性，命令处理器每次重新检查登录、信任和目标。

| 命令 | 入口 | 前置条件与结果 |
| --- | --- | --- |
| `signIn` / `signOut` | 命令面板、会话标题区 | 未配置端点时先打开设置。已登录时显示账号和服务地址，退出流程见第 3 节 |
| `switchConversation` / `openSideChat` | 命令面板、列表、聊天标题区 | 使用已有会话或选择器。没有可选会话时提示在其他客户端建立联系或关联已加入的群 |
| `manageProjectGroups` | 项目分组标题、命令面板 | 选择仓库、添加或解除绑定、设为默认。无活动文件且有多个根时先选仓库 |
| `shareSelection` | 编辑器右键“Send Selection to CheeseIM” | `editorHasSelection && isWorkspaceTrusted`，校验失败时说明原因并保留选区 |
| `shareCommit` | 命令面板、项目分组标题 | 选择已确认仓库的本地提交。Git 不可用时禁用并说明原因 |
| `shareLog` | 命令面板、编辑器右键 | 选择编辑器片段或主动粘贴。脱敏后无有效内容时禁用确认 |

搜索只在已加载会话的名称和末条预览中匹配，筛选条件取交集。无匹配时提供“清除筛选”。列表加载失败保留同一登录期间已有结果并提供重试。未读徽标按去重后的可见业务会话汇总，筛选和项目排序不修改 SDK 的未读数或服务端置顶。

### 1.3 布局与输入

- 以视图容器宽度切换布局。小于 420 px 时只显示当前聊天和返回按钮，返回同一视图的会话选择页。标题省略、正文任意断行，代码块内部横向滚动。宽屏保留完整时间、消息状态与重试操作。
- Activity Bar 图标适配宿主前景色，标题区与发送按钮保留黄色 C 品牌色。使用 Codicons 和 `--vscode-*` 颜色、字号、焦点边框。高对比下同时提供文字和图标。Tab 遍历、方向键选择、Enter 打开、Esc 返回。
- 草稿按账号、端点和会话隔离，存于宿主内存。切换前提交当前草稿。同一会话多视图只允许焦点视图编辑，版本过期先刷新。Enter 发送，Shift+Enter 换行，组合输入期间及结束该次选词的 Enter 均不发送。发送中防连击，列表向上翻页后保持首条可见消息的滚动位置。

## 2. 工程边界

在 [apps/package.json](../apps/package.json) 登记 `CheeseCode`，使用 npm workspace，包名 `cheeseim-vscode`，展示名 CheeseIM。沿用 [CheeseWeb](../apps/CheeseWeb/package.json) 的 `file:../../sdks/ts`、React 19、TypeScript、Vite 和 Vitest。宿主与 UI 独立编译。

| 拟建路径（相对 apps/CheeseCode） | 职责 |
| --- | --- |
| `package.json`、`.vscode/launch.json` | 注册命令、菜单、视图、配置和 F5 启动项。桌面宿主运行，端点仅从用户级配置获取 |
| `src/extension.ts`、`src/host/session.ts` | activate/deactivate、单账号会话、SecretStorage、SDK 监听与清理。宿主打成 Node CJS，打入 ESM SDK，外置 vscode |
| `src/host/views.ts`、`src/host/share.ts` | 面板注册、可见性、焦点、未读、选区快照、原生确认、限权分发 |
| `src/shared/events.ts` | 双向事件联合类型、运行时解析、版本与大小限制。禁止引入 vscode、React 或凭据类型 |
| `src/webview/` | Vite 生成本地静态资源。复用 [共享 UI](../apps/shared/cheese-ui/src/index.ts) 的 Avatar、预览和格式化工具。先核对 ChatComposer 的文件、录音、快捷键依赖，无法关闭时采用受控 textarea |
| `test/`、`.vscodeignore` | Vitest、宿主集成测试、VSIX 允许文件清单检查。产物只含运行文件、图标、许可证和说明 |

同一 Extension Host 实例内只有一个会话。并发打开多个视图共享启动 Promise。不同 VS Code 窗口不承诺共享进程或连接。首版不引入跨窗口守护进程、服务端变更、新协议字段或独立消息库。

品牌图标统一复用 CheeseDesk 资产，位于 `apps/shared/cheese-ui/src/assets/icons/`（`appicon.png`、`icon-256.png`、`activity-bar.svg`）及 `apps/CheeseCode/media/{icon.png,activity-bar.svg}`。

### 2.1 运行位置与权限

拟将 `main` 指向 `./dist/host/extension.cjs`，`extensionKind` 设为 `["ui"]`。不提供浏览器入口。按[扩展宿主位置](https://code.visualstudio.com/api/advanced-topics/extension-host)和[工作区信任](https://code.visualstudio.com/api/extension-guides/workspace-trust)声明 `capabilities.untrustedWorkspaces.supported = "limited"` 并说明受限功能。仅在打开视图或调用命令时初始化会话。

| 环境 | 允许能力 | 明确限制 |
| --- | --- | --- |
| 受信的本地 `file:` 工作区 | 聊天、绑定、选区、日志、提交和定位 | 每次操作重新校验所属根和真实路径。无 Git 时保留目录绑定、片段和日志 |
| 空窗口或受限模式 | 用户主动登录和普通聊天 | 不探测仓库、不读取选区、不恢复项目绑定、不提供项目分享和本地跳转 |
| Desktop 远程或虚拟工作区 | 首版仅在本地宿主可用时开放普通聊天 | SSH、WSL、容器和虚拟 URI 的跨宿主 Git 与文件访问另验，禁止把远端路径当成本机文件 |
| VS Code for the Web | P0 不交付 | 不打包 Web Extension |

### 2.2 数据归属与清理

| 数据 | 存放位置 | 失效条件 |
| --- | --- | --- |
| `cheeseim.apiBaseUrl`、`cheeseim.wsUrl` | 用户设置，[配置作用域](https://code.visualstudio.com/api/references/contribution-points#contributes.configuration)取 `application`，默认空 | 任一变更使旧会话失效，重新确认完整地址对 |
| Token | `SecretStorage`，键区分规范地址对与 `userId` | 主动退出、认证被拒或强退时删除对应项。停用插件保留 |
| 当前账号引用、项目群偏好 | `globalState`，只存本机偏好，不登记 Settings Sync | 退出清除活动账号引用。保留分账号偏好，用户可解除绑定 |
| 消息、发送中状态、分页进度 | 每次登录独立的 SDK 实例与内存缓存 | 切号、切端点、停用时释放。重新登录从服务端恢复可见历史 |
| 草稿、预览、跳转引用 | 宿主内存。Webview 只收当前显示所需的投影 | 草稿随登录结束清空。预览和引用在取消、视图销毁或对应内容失效时释放 |

宿主构建只从 [SDK 导出入口](../sdks/ts/package.json) 导入。Webview 构建禁入 `vscode`、Node 文件模块、SDK 会话和网络客户端。`src/host/projects.ts` 负责绑定，`src/host/git.ts` 负责只读定位，`src/shared/shareFormat.ts` 只做文本编解码。打包时检查宿主与 Webview 两份依赖图，避免从共享 UI 间接带入完整应用状态。

## 3. 真实接入与消息一致性

### 3.1 登录与传输

1. **端点**。参照 [Web 代理](../apps/CheeseWeb/vite.config.ts) 和 [部署说明](DEPLOYMENT.md)，本地显式选择 `http://127.0.0.1:18079` 与 `ws://127.0.0.1:5147/ws`。远程要求 HTTPS/WSS。禁止工作区覆盖、URL 内凭据和跨端点自动复用 Token。修改地址先停止旧连接，再确认新目标。
2. **登录**。命令 `cheeseim.signIn` 用密码输入框接收由可信业务方签发的 IM Token。沿用 [loginWithToken](../apps/CheeseWeb/src/store/webStore.ts) 去掉 Bearer 前缀，以 `decodeImTokenClaims` 映射 sub、did、pid、jti、exp 到 SessionState，过期时间转毫秒。解析只用于构造会话。以网关认证成功为准，不能把 start 返回当作已认证。凭据仅存 SecretStorage，按端点和账号隔离。
3. **接入缺口**。[loginWithPhone](../sdks/ts/src/protocol/httpClient.ts) 调用服务端同步用户和签发 Token 的管理接口，依赖服务端密钥。插件不携带该密钥，不接手机号快捷登录。没有可信续签接口时，失效后提示重新输入 Token。无凭据时展示登录入口，网络失败显示重试，不自动使用演示数据。
4. **传输**。使用 [CheeseSyncEngine](../sdks/ts/src/engine/syncEngine.ts)，通过 `cacheStore` 注入 [MemoryUserCacheStore](../sdks/ts/src/engine/cache.ts)。按 [Node 兼容测试](../sdks/ts/src/engine/nodeCompat.test.ts) 验证宿主 fetch 和 WebSocket，缺失时通过构造参数注入兼容实现。复用 [protoCodec.ts](../sdks/ts/src/protocol/protoCodec.ts) 的二进制编解码。协议真源为 [message_protocol.proto](../server/common/common-api/src/main/proto/message_protocol.proto)，插件不生成第二套绑定。SDK 的 generate:errors 只生成错误码。

### 3.2 会话生命周期

宿主为每次登录分配递增的 `epoch`。新登录、切端点和退出先递增代次，再释放旧实例。所有异步结果写入视图、密钥或绑定前核对代次。`start` 会同时启动 WS 和 HTTP 初始化，二者允许任意顺序完成。

| 输入或 SDK 信号 | 宿主动作 | 用户可见结果 |
| --- | --- | --- |
| 无凭据、Token 解析失败或 `exp * 1000 <= Date.now()` | 不启动连接。缺少 `exp` 时交给网关判断有效期 | 显示登录或重新输入入口 |
| `connecting` / `authenticating` | 共用启动 Promise，暂存同代次快照，禁止发送 | 连接中 / 正在认证 |
| [WS 客户端](../sdks/ts/src/protocol/wsClient.ts) 收到 AUTH 并进入 `connected` | 确认当前代次后保存凭据，开放会话视图 | 已连接。列表同步独立展示加载、成功或错误 |
| `reconnecting` / 非主动 `disconnected` | 保留内存内容，撤销分享确认和已读资格，由 SDK 重连 | 显示离线状态，允许编辑草稿，禁止排队发送 |
| `onForceLogout` | 清除本地登录，关闭旧视图内容，停止重连 | 提示凭据失效，重新登录 |
| `signOut` | 保存原地址和 Token 的临时引用，先 `stop(true)`，再用原客户端尝试 `http.logout(token)`。本地清理不依赖远端成功 | 远端失败时提示“已在本机退出，服务端注销未确认” |
| `deactivate` | `stop()` 并释放监听、定时器和所有视图引用 | 下次激活用已授权凭据重新认证 |

[Token 解析器](../sdks/ts/src/protocol/jwt.ts) 只解析声明，缺失设备或平台字段时有默认值。测试账号使用独立设备标识。密码输入框取消时不保存输入，不覆盖原凭据。HTTP 同步先返回也不得提前展示新账号数据。

### 3.3 会话与历史

- 监听 `onConversationsChanged`、`onMessagesChanged`、`onConnectionChanged`，列表与 Quick Pick 仅收录 `direct` 和 `group`。只渲染 SDK 已合并的快照，`onIncomingMessage` 不再次追加消息。
- 打开会话先用 `getMessages` 回显，再用 `pullLatestMessages` 同步。切换时更新视图绑定代次。旧请求可更新所属会话的 SDK 缓存，禁止覆盖新会话的列表、错误或加载状态。
- 顶部翻页以会话为单位串行执行 `loadOlderMessages`。记录首条可见消息标识与顶端偏移，渲染后恢复锚点。`hasMore=false` 时结束。当前 [SDK](../sdks/ts/src/engine/syncEngine.ts) 每页 40 条，合并保留最近 200 条。在窗口已满或最早正 `seq` 未前移时停止自动加载，区分“达到本地显示上限”和“已到最早消息”。请求失败保留原位置并允许手动重试。
- 重连后 SDK 的 `syncAfterConnected` 会刷新会话并拉取活动会话。对未被 SDK 自动拉取的可见会话，若发现 `maxSeq` 高于本地已加载上界，宿主触发一次补拉，同会话合并在途请求。隐藏视图恢复时重新读取快照。验收必须覆盖断线期间仅有最后一条消息，重新上线后不再发送任何消息。

### 3.4 发送、拒收与重试

宿主每次确认只调用一次 `sendTextMessage`。SDK 自行生成 `clientMsgId` 并产生乐观消息，方法返回值不能覆盖较新的监听快照。已提交消息按会话和 `serverMsgId` 定位，乐观消息按会话、`senderId` 和 `clientMsgId` 关联。两位发送者使用相同客户端 ID 时必须分别显示。

| 观测结果 | 展示与操作 |
| --- | --- |
| `sending` / `sent` | 发送中 / 已发送。禁用这次提交的重复操作 |
| `broker_accepted` | 显示“已受理”。[发送状态核对](PROTOCOL.md)仅对本人此状态的消息执行 `reconcilePendingSendStatus`，每批最多 100 个 ID |
| `PENDING` / `COMMITTED` / `REJECTED` | 分别保持待核对、按提交结果更新、显示失败。`MESSAGE_SEND_REJECTED` 属于控制通知，不占聊天行、不增加未读 |
| `committed` / `delivered` / `read` | 分别显示已提交、已送达、已读。按 SDK 实际返回展示，群聊不推断全员送达或全员已读 |
| 同步拒绝且 SDK 移除乐观消息 | 显示失败原因，保留可修改的普通草稿。分享内容重新预览，无原消息时不提供原地重试 |
| 超时或仍有本人 `failed` 记录 | 先同步历史核对，不能用 `reconcilePendingSendStatus` 查询所有失败消息。仍未确认时明确提示结果未知，仅用户主动重试才调用 `retryFailedMessage`，沿用原 ID 和正文。已撤回、明确禁止发送或群失效时禁用 |

发送成功只清除提交时的草稿版本，之后键入的文字保留。重新编辑正文或换目标视为新发送。重启不恢复内存中的待核对记录，不自动重发。

### 3.5 已读条件与设备送达

宿主只允许一个视图拥有已读资格。窗口聚焦、视图可见、聊天区有焦点、滚动到底部且最新一批内容已渲染时，才将会话传给 `setActiveConversation`。任一条件失效立即传空串。列表选中、预览、编辑器聚焦和后台标签均不算阅读。

`markConversationRead` 会把 `conv.maxSeq` 纳入计算。视图回报已渲染的最高正 `seq`，宿主与本轮下发快照和 SDK 最新上界比对，落后时先补拉。`isConversationActivelyViewed` 使用同一判定，防止 SDK 收到新消息时提前自动已读。由宿主在渲染追平后补调 `markConversationRead`，相同水位不重复提交。

**本地持久化与设备送达**：宿主通过 `FileUserCacheStore` 将会话与消息缓存按 `(apiBaseUrl|wsUrl, userId)` 哈希隔离并原子落盘至 `context.globalStorageUri/user-cache`（登出时清除），据此开启 `autoDeliveryAck: true`，使单聊实时推送与历史补拉按 [PROTOCOL.md](PROTOCOL.md) 正常回发 `CHAT_DELIVERY`（发送端可见送达双勾）。无持久化目录（仅内存回退）时自动降级为 `autoDeliveryAck: false`。已读回执仍严格按上述五条件上报。

## 4. Webview 通信与代码分享

### 4.1 视图与宿主事件

宿主从注册的 Webview 实例识别请求来源。`ready` 只协商版本，宿主返回当前登录代次 `epoch`、视图绑定代次 `binding` 和递增的快照序号 `revision`。重新加载、切换会话或重新登录后先完整同步，再接收该绑定上的操作。旧代次请求和旧序号快照直接丢弃。

| 视图请求 | 最小载荷 | 宿主校验与响应 |
| --- | --- | --- |
| `ready` / `open` | 版本 / 候选 `conversationId` | 返回 `sessionStatus`、`conversations`。仅从当前账号可访问列表选取会话，更新绑定后返回 `messages` 和 `draftChanged` |
| `older` | 已显示的最早正 `seq` | 校验绑定、分页锚点和在途请求，返回更新后的快照及是否还能翻页 |
| `draft` / `sendText` | 草稿版本与文本 / 待发送的已确认草稿版本 | 仅焦点视图可写。版本冲突返回最新草稿，发送从宿主取正文，禁止请求另带目标 |
| `retry` | `clientMsgId` | 只查绑定会话中的本人失败消息，按第 3.4 节处理 |
| `focus` / `atBottom` | 焦点标志 / 是否到底、已渲染上界与快照序号 | 结合宿主窗口状态判定，切换绑定清空原状态 |
| `cancelPreview` / `locate` | 预览 ID / 消息引用 | 取消对应预览或按当前未撤回消息重新解析。拒绝传入路径、URL、命令名或替换正文 |

例如普通文本发送只引用宿主已接收的草稿。

```json
{"v":1,"type":"sendText","requestId":"r17","epoch":3,"binding":8,"payload":{"draftVersion":12}}
```

- 事件逐类型校验字段、长度、安全整数和枚举。未知字段、错误版本、超限载荷在调用 SDK 前拒绝。`requestId` 用于对应操作结果，`revision` 用于排列显示快照，均不参与 IM 消息幂等。
- 同一绑定、请求 ID 的并发提交共用处理结果。发送前同步占用草稿版本或消费预览，即使换请求 ID 也无法重复发送同一版本。失败后按第 3.4 节处理。
- `sharePreview` 只含经过检查的最终文本和目标摘要。`error` 只含请求 ID、可展示错误和允许操作。视图不能提交确认发送事件，也不能把预览内容转为普通草稿。
- Webview 销毁时移除监听、释放编辑资格。重建后从宿主恢复，禁止依赖页面常驻或把会话正文写入 Webview 持久状态。

### 4.2 分享确认

**Send Selection to CheeseIM** 仅在 `editorHasSelection` 且工作区受信时开放，命令处理器独立复查。流程如下。

1. 仅接受工作区内单个非空选区。拒绝整文件、工作区外、未命名、敏感配置文件及多选区。仅用 `getText(selection)` 读取选区，不读取编辑器全文或环境变量。检查路径归属和符号链接。按第 6.2 节生成仓库相对路径及坐标，无仓库身份时仅发片段。
2. 在宿主冻结文档版本、选区、语言、相对路径、起止行和原始代码。检测明显凭据、绝对路径及环境变量赋值，命中则阻止分享。不能保证发现所有业务秘密。过长时要求缩小选区，不截断、不分批。
3. Quick Pick 选择目标，预览完整待发送文本、群聊或单聊标识与目标名。首版使用普通文本，首行放文件信息，代码后加结束标记以保留缩进与尾部空白。按最终 UTF-8 载荷校验服务端限制。预览由宿主生成，视图不回传可替换的正文或目标。
4. 宿主原生确认框显示目标名、类型与 ID。用户确认后，宿主锁定本次预览，重新检查登录代次、在线状态、文档版本、仓库身份和目标资格。异步检查返回后再核对预览仍有效，消费一次性快照并仅调用一次 `sendTextMessage`。取消、关闭、切号、文档变化、目标失效或离线均使快照作废。换目标必须重新预览。
5. 接收方按第 6 节在本地高亮。点击定位前仅解析展示字段，不读取本地仓库。未知格式按普通文本或 `pre/code` 展示，不执行命令、不解析活动 HTML。

Webview 资源限制到扩展构建目录，通过 asWebviewUri 加载。CSP 默认拒绝，脚本使用随机 nonce，样式、字体和图片仅允许本地资源，禁止网络连接、内联事件与 eval。远端头像首版用首字母占位。只使用文本节点渲染外部内容。日志限操作类型、耗时和安全错误码。参考 [VS Code Webview 安全指南](https://code.visualstudio.com/api/extension-guides/webview#security)、[侧栏设计](https://code.visualstudio.com/api/ux-guidelines/sidebars) 与 [SecretStorage](https://code.visualstudio.com/api/references/vscode-api#SecretStorage)。

## 5. 执行单与验收

### 5.1 P0 执行单

每张卡完成实现后标记“已改待验”，合并后集中验收。V1 的 SDK 改动需先确认接口与默认行为，其他卡可使用模拟客户端开发。首版放行要求 V1–V8 全部有验证记录，P1–P3 不计入。

| 编号 | 依赖 | 主要写入范围 | 完成条件 | 状态 |
| --- | --- | --- | --- | --- |
| V1 设备送达 | 无 | `sdks/ts/src/engine/syncEngine.ts` 与对应测试 | 内存模式接收单聊推送和补拉均无 `CHAT_DELIVERY`，群和通知仍不发送。验证原有调用方及已读行为 | 已验证（`sdks/ts` typecheck + 60/60 测试 + build 通过） |
| V2 宿主工程 | 无 | `apps/package.json`、`apps/package-lock.json`、`apps/CheeseCode/package.json`、构建配置、`.vscode/`、`extension.ts` | F5 能加载本地宿主和静态页面。禁用 Git 也能激活，受限模式命令不能绕过校验 | 已验证（`apps/package-lock.json` 已同步、`npm run typecheck` 0 错误、构建与激活校验通过；F5 实机启动待桌面复验） |
| V3 登录会话 | V1、V2 | `host/session.ts`、`shared/events.ts` | 真实 Token 登录并取得列表。双视图一次启动、一个连接。拒绝过期 Token，切号无旧数据，退出后无重连 | 已验证（A1 宿主集成通过；默认 dev secret 已移除，离线可继续编辑草稿） |
| V4 聊天 | V3 | `host/views.ts`、`webview/` | 单群聊双向收发，分页与草稿稳定，重复和乱序消息不重复显示。通过 A1–A4 | 已验证（A2–A4 自动化通过；含复制/引用/撤回与设置面板） |
| V5 绑定与分享 | V4 | `host/projects.ts`、`host/share.ts`、`shared/shareFormat.ts` | 关联多个群，任意一次取消或快照过期均零发送，确认仅发一次。通过 A5–A6 | 已验证（A5–A6 单测与宿主集成通过；含 P1 单文件单 Hunk Diff 分享与受信任 PR/Issue 链接卡片） |
| V6 代码与提交 | V5 | `host/git.ts`、代码卡片和只读内容提供器 | 不同目录的两个副本定位同一提交，缺失或不匹配时安全降级，提交摘要可核对。通过 A7–A8 | 已验证（A7–A8 及缺提交托管外链回退自动化通过） |
| V7 日志与交互 | V5 | 日志处理、主题、键盘与无障碍测试 | 未脱敏原文不进入聊天视图、缓存或日志。双端检查最终消息。通过 A9–A10 | 已改待验（A9 自动化通过；A10 实机主题/输入法/缩放手工验收待执行） |
| V8 本地交付 | V6、V7 | `test/`、`.vscodeignore`、VSIX 打包脚本 | 在全新配置安装 VSIX，复测登录、收发、定位、退出。包内只有运行资源、必要元数据、许可证和说明 | 已改待验（本地 VSIX 打包与 11 项白名单/密钥审计通过；全新配置实机安装复测待执行） |

### 5.2 验收场景

联调环境按[客户端手册](CLIENT_RUNBOOK.md)准备。使用两个独立用户目录、账号 A 和 B、共同群 G1、仅 A 加入的 G2。两份本地仓库指向同一已确认 remote，放在不同绝对路径。准备一份含中文、缩进、空行和 emoji 的测试文件，保留提交 C1，另建移动过行号的 C2。源代码与日志均用无真实秘密的测试样本。

| 编号与验证方式 | 操作 | 通过标准 |
| --- | --- | --- |
| A1 宿主集成 | 同时打开两个视图，使 HTTP 先返回、AUTH 后失败。换号后再返回旧分页结果 | 认证前无会话泄漏，仅一次启动。旧回调不能改新视图或密钥 |
| A2 宿主集成 | 同会话双视图编辑，切焦点后提交旧版本。上翻两页，再模拟超过 200 条历史 | 旧草稿不覆盖新内容，首条可见消息偏移稳定。窗口不再前移时请求停止 |
| A3 自动化与双端 | A 在底部、上翻、失焦、隐藏时分别接收 B 的消息。延迟页面渲染 | 仅聚焦且渲染追平时推进已读。分别记录 `CHAT_READ` 和 `CHAT_DELIVERY` 帧数 |
| A4 自动化与双端 | 重放推送、先收到已提交记录再收到 ACK、受理后拒收、超时后重试。B 断线期间 A 只发一条 | 每个身份最多一条，异步拒收不新增气泡，重试 ID 不变。B 重连后无需下一条消息即可看到末条 |
| A5 双端 | G1 默认，临时改选 G2 后取消。模拟群列表超时、退群、解散 | 取消无发送，G1 仍为默认。超时不解绑，确认失效后不得回退到另一群自动发送 |
| A6 单测与宿主集成 | 双击确认，修改选区文档，伪造目标或命令，选择整文件、敏感文件、越界符号链接。构造最终正文 16,384 与 16,385 字节 | 合法确认只调用一次 SDK，其余失效或被拒绝的操作零调用。默认上限内通过字节检查，超限不截断 |
| A7 双端 | A 在 C1 分享，B 工作树为 C2 且有未保存编辑。再用没有 C1 的副本打开 | 首次只读打开 C1 并高亮原文。缺对象时仅展示片段。前后核对 HEAD、暂存区、工作树和编辑器缓冲区 |
| A8 双端 | 分享未提交选区、相同片段出现两处、提交摘要，随后撤回。用其他客户端查看 | 多处匹配不误跳。完整提交 ID 可核对。其他端能阅读正文。撤回同步后失去定位入口 |
| A9 自动化与双端 | 粘贴含模拟令牌、Cookie、个人路径与私钥块的日志，删减后再预览 | 私钥样本拒发，其余只出现脱敏内容。检查事件、草稿、重试参数、输出日志及接收端 |
| A10 手工 | 在 280、360、420、900 px 下移动视图，切换深浅与高对比主题，键盘导航和中文选词 | 无页面横向溢出，焦点可见，组合输入不误发。代码块独立滚动，移动后仍可继续编辑 |

### 5.3 构建与证据

服务端在仓库根目录单独运行 `./start.py standalone --no-ops`。插件工程、脚本和锁文件落地后，计划从仓库根目录执行以下命令。

```bash
set -e
(cd sdks/ts && npm ci && npm run typecheck && npm test && npm run build)
cd apps
npm ci
npm run typecheck -w cheeseim-vscode
npm test -w cheeseim-vscode
npm run build -w cheeseim-vscode
npm run test:host -w cheeseim-vscode
npm run package:vsix -w cheeseim-vscode
```

宿主测试使用隔离的用户目录和工作区。每项记录卡号、Git 提交、VS Code 与宿主 Node 版本、平台、测试方式、预期与实测、脱敏证据路径。单测记录 SDK 调用次数与消息身份，真实双端记录发送状态、历史结果和定位版本。打包后列出 VSIX 文件并检查无凭据、源码映射、测试夹具和多余依赖。未运行、跳过与受阻分别登记。

## 6. 以仓库和代码位置组织协作

### 6.1 项目群

开发者打开一个受信任的仓库，首次执行“关联项目群”。宿主从 [SDK HTTP 客户端](../sdks/ts/src/protocol/httpClient.ts) 的 listGroups 读取当前账号的群，允许绑定多个群并指定一个默认群。此后根据活动文件所属仓库置顶相关会话，分享时预选默认群。切项目不自动发消息、不自动入群、不清除未读。

- 首版绑定为个人偏好，保存在扩展本机状态，按服务端、账号、仓库身份隔离，不写入仓库。优先使用用户确认的 Git 托管主机和命名空间路径。移除 userinfo、查询串和末尾 .git，保留路径大小写，区分 fork。多个 remote 由用户选择。无 remote 仅做本机目录绑定，禁止把目录发出。
- 多根工作区按活动文件最近的仓库根解析。切换 remote 或切号重新匹配。仓库内的配置文件无权替用户指定目标群。群绑定仅影响本机排序与分享预选。
- 绑定键按 `[apiBaseUrl, wsUrl, userId, repoKey]` 组合，值为去重的 `groupIds` 与可空的 `defaultGroupId`。默认群必须在绑定集合内。解除默认群后由用户重新选择，禁止按列表顺序递补。
- 恢复绑定、确认分享时用 `engine.http.listGroups(token)` 核对成员资格。成功返回的完整列表缺少目标群或收到 `onGroupDismissed` 时移除失效项。超时、断网或鉴权失败只暂停使用。成员资格不保证有发言权，禁言和并发退群按实际发送结果处理。
- 群名只用于展示。已加入但无最近会话的群，经用户打开后调用 [buildGroupConversationId](../sdks/ts/src/utils/conversation.ts) 和 `ensureConversationRecord(id, groupName)` 构建本地入口。未打开的绑定不制造消息、未读或服务端置顶。

| 输入示例 | 本机处理 |
| --- | --- |
| `git@code.example:team/order.git` 与 `https://code.example/team/order.git` | 解析为候选 `code.example/team/order`，用户确认后复用。主机名统一小写，非默认端口保留 |
| `code.example/alice/order` 与 `code.example/team/order` | fork 分开绑定。禁止仅按目录末段 `order` 匹配 |
| 同时存在 `origin` 与 `upstream`，或本地有两个同仓副本 | 发送前选择项目身份。定位前从已确认的副本中选择，禁止静默取第一个 |
| 无 remote、仅本机路径或无法识别的 remote | 只在本机按规范目录绑定。不得发送目录、原始 remote 或 URL 参数 |

**团队绑定（P2）** 只在需要跨设备分发或管理员维护时引入。优先由已有项目平台提供仓库与群的映射，结果与当前可见群取交集。若归入 CheeseIM，postdesk 暴露受鉴权查询与维护接口，postbook 管理群侧授权和映射。绑定需要仓库管理员与群管理员双侧授权，解绑、权限回收和审计一起交付。不得只凭知道仓库名列出私有群。

### 6.2 从选区到同一版本

**P0 定位流程**

1. 宿主固定仓库根、文档 URI、版本、选区与目标。发送路径相对仓库根，采用 `/` 分隔。拒绝绝对路径、盘符、空段、`.`、`..`、反斜杠和控制字符。文件实际位置必须同时位于受信工作区和目标仓库内。
2. 发送时记录半开区间 `[start, end)`，行、列均从 1 起，列以 UTF-16 代码单元计。结束坐标为下一行第 1 列时，展示范围不含该行，比较文本时保留选中的换行。换行统一为 LF，禁止裁剪代码空白。
3. 文件已保存、暂存区和工作树中该文件均无改动，且本地提交对象可核对时使用完整提交 ID。其他情况标为工作区快照。只发片段时省略仓库、路径、坐标和版本。
4. 接收方点击后重新取未撤回原消息，核对已绑定仓库和路径。定位提交时仅允许与本地仓库对象格式等长的完整十六进制 ID，拒绝分支名、短 ID 和 Git 表达式。通过本地 Git 接口核对返回提交 ID、文件类型、坐标合法性和该区间全文。缺少本地对象或无法保证只读离线访问时停止。
5. 当前文档与目标版本一致时定位编辑器选区，否则用只读内容提供器展示该提交的文件。预览 URI 仅引用宿主内存中的已验证对象。快照只在目标文件内查找，唯一匹配时标为“本地匹配”，零次或多次匹配均不跳。提交内容校验失败时禁止改用快照模糊匹配。

**场景与阶段**

发送者从“Send Selection to CheeseIM”进入预览，仓库标识可关闭。接收方只在本机已确认的仓库中定位。

| 场景 | 卡片与动作 | 失败时的行为 |
| --- | --- | --- |
| 干净文件 | 用完整提交 ID 和仓库相对路径锚定版本。通过本地 Git 读取该版本，校验范围与片段，点击后高亮对应行 | 工作树不同则开对应提交的只读内容，禁止自动 checkout、pull 或下载 |
| 未保存或未提交 | 标注“工作区快照”，HEAD 只能作基线。发送选区原文与起止坐标 | 本机内容唯一匹配时可预览位置，否则仅查看片段，不能声称精确命中 HEAD |
| Commit | 选择提交，展示短 ID、标题和仓库。实际定位保留完整 ID，关联文件留到 P1 | 无本地对象时显示摘要。P1 可确认打开已验证的托管链接 |
| Diff（P1） | 明确 staged、工作树或两次提交。只发送用户选择的 hunk，含旧新路径、基准和目标版本、左右行范围 | 接收端有两端对象时打开只读对比。未提交、重命名解析失败或缺版本时仅展示 hunk。禁止自动应用补丁 |
| PR、Issue（P1） | 先支持粘贴受信任托管域的 HTTPS 链接。绑定仓库、类型、编号，用户点击打开。后续授权后再读取标题、状态和评论锚点 | Issue 自身没有文件坐标。只有明确关联提交、文件与行的评论才提供代码跳转。无权访问时不借发送者凭据代查 |

Git 数据优先通过 [VS Code 内置 Git 扩展接口](https://github.com/microsoft/vscode/blob/main/extensions/git/src/api/git.d.ts) 的仓库、提交和差异操作获取。先校验 [Workspace Trust](https://code.visualstudio.com/api/extension-guides/workspace-trust)，Git 不可用仍可分享普通片段。禁用任意命令 URI、绝对路径、路径穿越、跨仓符号链接和消息驱动的 shell。外链交由宿主按托管域和路径模板生成。

语法高亮由接收端本地完成。只加载打包的语言语法，以令牌和 CSS 类渲染，不执行正文或拼接 HTML。语言未知、超量或解析超时退回纯文本。发送者有仓库权限不代表群成员有权限。正文一经发送即按 IM 群历史规则可见，敏感仓库默认建议仅发链接，目标平台自行鉴权。

### 6.3 日志与异常

只处理用户主动选择的文本。首版支持编辑器选区和主动粘贴。终端或输出面板无法可靠取得选区时提供粘贴入口，不后台读取终端、整份日志、剪贴板或环境变量。

1. 用户选择“粘贴日志”后，宿主只读取一次剪贴板文本。选区模式沿用第 4.2 节的文件与范围限制。删除 ANSI 转义序列和其他非必要控制字符，保留制表、换行和堆栈缩进。私钥块等高风险内容直接拒发。粘贴入口必须支持多行，禁止将原文广播给聊天 Webview。
2. 屏蔽整行 Authorization、Cookie、令牌值、连接串凭据、个人目录及已配置的业务敏感项。命中详情只展示类别和数量。堆栈只提取可核对的仓库相对路径与行号，同名文件交给用户选择。
3. 展示脱敏内容、接收方和最终字节数。允许删减，每次编辑重新扫描并使旧确认失效。自动脱敏存在漏检风险，发送前人工复核。
4. 原文不写日志、草稿或重试缓存。预览取消后丢弃本次输入。确认后只有最终脱敏文本进入 SDK，失败重试保持相同内容。

例如输入包含一行模拟认证头和一条堆栈，接收方看到的普通文本如下。

```text
[CheeseIM Log v1]
Authorization: [已隐藏]
TimeoutException: waiting for reply
    at team.order.Retry.run(Retry.java:42)
[End CheeseIM Log]
```

示例只有文件名，无法唯一确定仓库相对路径，不生成自动定位动作。

## 7. 消息承载与跨端兼容

| 能力 | 当前依据 | 实施选择 |
| --- | --- | --- |
| 文本与扩展字段 | [ProtoMessage](../server/common/common-api/src/main/proto/message_protocol.proto) 含 content、content_type 和 attributes。[TS 编解码](../sdks/ts/src/protocol/protoCodec.ts) 已读写 attributes | 首版纯文本可读，插件识别固定版本的展示格式。后续使用 TEXT 加受限属性，正文仍独立可读 |
| SDK 发送 | [sendTextMessage](../sdks/ts/src/engine/syncEngine.ts) 只构造回复属性，正文会 trim | 首版用标题与结束行包住原文，避免丢失首尾缩进。结构化版本再扩展类型安全的可选参数，同步乐观消息、协议发送、缓存及重试 |
| 网关限制 | [postoffice.yml](../server/infra/config/src/main/resources/modules/postoffice.yml) 默认文本 16,384 字节，CUSTOM 和信封上限均为 65,536 字节，可配置 | 按 UTF-8 校验正文，信封另受网关限制。超限缩小选区或只发链接。CUSTOM 可被网关接收，其他端完整展示仍待验证 |
| 历史与幂等 | [消息指纹](../server/common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendFingerprint.java) 使用业务身份及内容，属性参与一致性判断 | 同一次重试保持 senderId、规范会话 ID、clientMsgId、正文和属性不变。变更内容须新发。正常走历史、撤回、离线同步和权限链路 |

### 7.1 P0 文本格式

首版使用 `TEXT`。格式版本只约束正文的显示与定位，其他客户端直接展示全文。以下提交 ID 为示例值。

```text
[CheeseIM Code v1] java · code.example/team/order · src/Retry.java · L42–44 · 提交
rev=0123456789abcdef0123456789abcdef01234567
range=42:1-44:6
---
    if (retryable) {
        scheduleRetry();
    }
[End CheeseIM Code]
```

| 变体 | 编码约定 | 可用动作 |
| --- | --- | --- |
| 提交代码 | 标题固定为语言、仓库、路径、显示行范围、`提交` 五段，分隔符为 ` · `。依次附 `rev`、`range`、`---` 与正文 | 按第 6.2 节核对并定位，复制原片段 |
| 工作区快照 | 标题末段为 `工作区快照`，`rev=-`，保留 `range` | 仅在同一仓库的目标文件中查找唯一匹配 |
| 仅片段 | 标题为 `[CheeseIM Code v1] 语言 · 仅片段`，下一行直接为 `---` | 本地高亮与复制，无仓库跳转 |
| 提交摘要 | 标题为 `[CheeseIM Commit v1] 仓库`，依次附 `rev`、`---`、单行提交标题、`[End CheeseIM Commit]` | 核对本地提交并展示摘要，可复制完整 ID。提交标题同样经过敏感内容检查 |
| 日志 | 采用第 6.3 节的起止标记和最终脱敏正文 | 复制，文件名或未经确认的路径只作文本 |

`---` 后的一个 LF 与结束标记前的一个 LF 属于格式，解析时各移除一次。正文自身的前导空行、尾部空格和末尾 LF 全部保留。标题字段含换行或分隔符时退回仅片段预览。正文出现独立结束标记行时提示歧义，改发普通文本需重新预览。接收端遇到未知版本、重复字段、缺少结束行、坐标冲突或多余尾行一律展示完整普通文本。

按照 `new TextEncoder().encode(finalText).byteLength` 的口径计算最终正文，包含所有标记、元数据和换行。默认上限为 16,384 字节，已知部署上限更小时取较小值。信封和帧由网关独立裁决，正文通过本地检查仍可能被拒绝。超限时显示当前字节数和上限，不写入失败重试队列。

格式测试至少覆盖三组往返样本。第一组以空行开头、以空格和换行结尾，经过 SDK 的 `trim()` 后仍能还原选区。第二组在同一行混合中文和 emoji，验证 UTF-16 列与 UTF-8 字节数分别计算。第三组以 CRLF 跨行并在下一行行首结束，验证显示行号和规范化正文一致。

### 7.2 P1 属性与兼容性

版本化卡片拟使用 `dev.v`、`dev.kind`、`dev.repo`、`dev.path`、`dev.rev`、`dev.lines`、`dev.lang` 等白名单属性，具体键名和枚举在 SDK 评审后冻结。禁止任意透传 attributes、把大型载荷放进属性或把 JSON 当作新网关命令。所有属性都可由客户端伪造，只提供展示提示，不能证明机器人身份、项目权限或任务授权。

验收覆盖 SDK 本地回显、在线推送、离线拉取、重试、撤回与其他客户端的可读预览。撤回清除派生代码和跳转操作。即使收到的内容匹配卡片格式，也必须由用户主动点击才可导航。

## 8. Bot 与 Webhook

现有 CI 或集成平台接收事件 → 校验来源并按项目路由 → 以固定机器人账号向项目群发送 → CheeseIM 正常投递与历史同步 → IDE 按项目聚合。IDE 关闭不影响事件接收，插件不监听公网端口。

[ServerAdminController.sendServerMessage](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java) 已提供 `POST /api/server/messages/send`。现有入口可指定 senderId、groupId、clientMsgId、content 和 contentType，没有映射任意 attributes。它使用 [S2S 管理鉴权](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/auth/ServerApiAuthInterceptor.java)。仅受控内网后端可调用，禁止将管理密钥下发至插件、仓库脚本、外部 Webhook 或各个 Agent。

1. 优先复用已有集成平台。只需一个群时也可用独立、可撤销的普通机器人账号经 SDK 发消息，限制群成员范围。没有可信接收端时，第三方直接推送暂不可用。面向多租户再评审受限的集成入口，不能直接代理任意管理请求。
2. 来源与项目建立授权映射，按提供方校验签名或受控凭据、时间和重放。固定发送者和群白名单，禁止从外部请求直接采纳目标群、发件人和任意回调地址。机器人遵守群权限、禁言和移除规则。
3. 统一投影为来源、项目、对象 ID、事件 ID、状态、版本、发生时间、摘要和受信任详情链接。Jenkins / GitHub Actions 按流水线运行聚合，Argo CD 按应用与部署版本聚合，监控按告警实例区分触发与恢复。失败优先提醒，重复进度静默，用户可按项目降噪。
4. 由集成端把来源、项目、稳定事件标识和状态变更序号映射成固定 clientMsgId。同一投递重试保持内容不变，恢复事件独立发送。乱序事件保留历史，聚合视图按来源版本更新，缺少可靠版本时不推断当前状态。
5. [SendMessageResp](../server/common/common-api/src/main/java/com/cheeseocean/im/common/api/dto/message/SendMessageResp.java) 的 accepted 仅指队列受理。集成端处理超时重试、拒绝告警和来源补偿。若承诺必达，需要可核对历史提交的接口或授权账号对账；当前 S2S 发送返回值单独无法证明已提交。构建系统仍是构建结果的权威来源。

### 8.1 首条 CI 链路验收

以 `team/order` 的流水线 `build-81` 为例。集成端把该项目固定映射到 G1。事件版本来自构建系统，以下编号仅用于测试。

| 输入顺序 | 预期群历史 | 项目聚合视图 |
| --- | --- | --- |
| 版本 4 构建失败，同一事件重投两次 | 仅一条失败，三次提交使用相同消息身份和内容 | 失败提醒一次，详情链接指向已授权的项目 |
| 插件离线期间版本 5 恢复 | 新增一条恢复，与失败使用不同消息身份 | 重新登录后能从历史还原为已恢复 |
| 版本 3 运行中迟到 | 保留来源事件，历史可追溯 | 最新状态仍为版本 5，不重复提醒 |
| 来源校验失败、请求指定其他群、机器人已被移除 | 禁止越权产生可见消息 | 受控集成端可核对拒绝原因，群内无新提醒 |

无可靠事件版本时按消息时间展示时间线，隐藏“当前状态”。详情链接由集成端按已授权项目构造，IDE 打开前再次校验域名和项目。普通账号模仿机器人正文时仍显示普通消息，不能获得可信来源标识。

实现状态：`apps/CheeseBot` 提供 `[CheeseIM CI v1]` `send-ci`、`[CheeseIM Card v1]` `send-card` CLI 与 GitHub/GitLab/Gitea Webhook 服务；`CheeseCode`（`0.6.1`）已支持 `cheeseim.trustedBotUserIds` 防伪白名单、CI 状态卡片与顶部聚合状态条、声明式富文本 Bot 卡片（`alert`/`release`/`digest`/`custom`）、群设置内独立 Bot 分区与 CI 集成助手；跨端 `@cheeseim/ui` 同步支持只读代码、Commit、Diff、PR/Issue、CI 与 Bot 卡片渲染。

## 9. Agent 通讯与实施顺序

开发者与 Agent 对话、Agent 间报告进度可沿用独立账号和现有单群聊。任务执行由已授权的 Agent 运行平台管理，聊天消息只能表达意图和结果。普通消息、引用文本、代码注释、日志和 Bot 卡片均不得直接触发执行。

**任务示例**。开发者选中失败的测试栈，点击“请求分析”，确认接收 Agent、仓库、提交、脱敏片段和只读权限。运行平台核验发起人及项目权限，创建 taskId。Agent 返回分析和关联提交链接。写文件、推送或部署须另行授权。Agent 转派必须由平台重新授权，限制调用层数、运行时间和资源预算，防止相互触发。

| 状态归属 | 唯一判定者 |
| --- | --- |
| 消息受理、历史、设备送达和已读 | 现有 CheeseIM 各环节。聊天已读不能代表任务已领取 |
| 任务创建、领取、运行、取消、超时、成功和失败 | Agent 平台，按 taskId 和请求幂等键去重。重放一次聊天历史不能重复运行 |
| 工件、代码版本和执行授权 | 仓库、CI 或 Agent 平台。消息只带摘要、关联 ID 和受鉴权链接 |

没有任务平台时先提供普通对话与结果通知。可靠分发的阻断场景为 Agent 执行成功后、发回结果前崩溃。仅靠 IM 重投无法区分未执行和已执行，必须由执行方持久记录任务、查询结果并补发通知。跨 Agent 协议至少约定任务 ID、父任务 ID、发起主体、目标、操作范围、输入引用、截止时间、结果引用和状态版本。凭据不随消息传输。

### 9.1 只读分析验收

| 动作 | 任务平台的判定 | IDE 行为 |
| --- | --- | --- |
| 用户首次确认分析 | 校验发起人、仓库、提交、只读范围和输入引用，按请求幂等键返回 `taskId` | 展示任务链接与“已创建”，禁止从消息 ACK 推断已领取 |
| 创建请求超时或重复点击 | 按同一请求键查询或重试，返回原任务 | 保留“待确认”，不另建任务。重新选择输入后需新确认 |
| 运行中取消或撤权 | 平台检查当前权限，记录取消结果。已完成与取消竞争时以最终状态版本为准 | 显示“取消中”直到平台确认。拒绝新授权范围外的操作 |
| 执行完成后通知失败 | 查询已存结果，按任务 ID 与状态版本补发相同通知 | 只更新对应任务，重复通知或旧状态不能触发重复分析 |
| 复制任务文本、重放群历史、伪造成功卡片 | 不产生任务或权限变更 | 仅展示普通消息。查看工件时由目标平台重新鉴权 |

### 9.2 分阶段放行

| 优先级 | 可交付范围 | 进入下一步的证据 | 状态 |
| --- | --- | --- | --- |
| P0 项目协作 | 本机项目群绑定、代码高亮与版本定位、Commit、脱敏日志、真实单群聊 | 两台机器不同路径完成分享和定位，错误版本不误跳，取消零发送 | 已交付（实机双端复核中） |
| P1 评审 | 选定 Diff、PR 和 Issue 链接、版本化卡片、跨端回退 | 在线与离线一致，无 Git、无权限和私有仓库均能安全降级 | 已交付 |
| P2 事件聚合 | CI 失败/恢复聚合链路、声明式 Bot 富卡片与群集成配置 | 重复、乱序、离线补拉、密钥撤销及跨项目隔离测试通过 | 已交付 |
| P3 Agent | 先只读分析和结果通知，再做可取消、可审计的任务及受控转派 | 重放不重复执行，撤权立即阻断新任务，崩溃后可对账 | 待接入任务平台 |

以上规划不改变现有六服务边界，不在消息发送热路径调用 Git、CI 或模型服务。引入共享绑定、独立接收服务或任务存储前，先验证已有项目平台是否能承担相应职责。

# CheeseIM for VS Code 首版实施方案

状态为设计稿。基线为 `1.0.0` 分支 `02656e3e` 加本轮 posthub 改名。目标是在 VS Code Desktop 的 Extension Development Host 内，用真实账号完成单聊、群聊和经确认的代码分享。首版只生成本地 VSIX。

## 1. 一次登录，三个工作区视图

| 入口 | 展示与行为 | 生命周期 |
| --- | --- | --- |
| Activity Bar → CheeseIM | `cheeseim.conversations` WebviewView。搜索会话名、最近消息，按全部、未读、群聊筛选。展示头像、时间、未读数和当前选中项 | 列表隐藏后仍由宿主更新未读总数。空列表、同步中、离线、鉴权失败分开显示 |
| 点击会话或运行 `cheeseim.switchConversation` | Quick Pick 和列表使用相同数据。复用一个 `cheeseim.chat` WebviewPanel，在编辑器区域展示日期、消息、状态、输入区 | 重复打开聚焦现有标签。关闭只释放该视图订阅 |
| `cheeseim.openSideChat` | 显示独立的 `cheeseim.sideChat` WebviewView，与编辑器复用聊天组件。用户通过 VS Code 的“移动视图”把它放到辅助侧栏 | 两个聊天视图可显示不同会话。移动的是视图，编辑器标签保留。焦点决定当前会话 |

参考 Chat 图的左侧会话列表和消息区、Collage 图的窄栏与命令面板。编辑器里不重复绘制 Activity Bar 和好友列表。首版省略通话、屏幕共享、成员在线状态、附件、PR 卡片和机器人入口。群聊保留发送人和群名。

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

## 3. 真实接入与消息一致性

1. **端点**。参照 [Web 代理](../apps/CheeseWeb/vite.config.ts) 和 [部署说明](DEPLOYMENT.md)，本地显式选择 `http://127.0.0.1:18079` 与 `ws://127.0.0.1:5147/ws`。远程要求 HTTPS/WSS。禁止工作区覆盖、URL 内凭据和跨端点自动复用 Token。修改地址先停止旧连接，再确认新目标。
2. **登录**。命令 `cheeseim.signIn` 用密码输入框接收由可信业务方签发的 IM Token。沿用 [loginWithToken](../apps/CheeseWeb/src/store/webStore.ts) 去掉 Bearer 前缀，以 `decodeImTokenClaims` 映射 sub、did、pid、jti、exp 到 SessionState，过期时间转毫秒。解析只用于构造会话。以网关认证成功为准，不能把 start 返回当作已认证。凭据仅存 SecretStorage，按端点和账号隔离。
3. **接入缺口**。[loginWithPhone](../sdks/ts/src/protocol/httpClient.ts) 调用服务端同步用户和签发 Token 的管理接口，依赖服务端密钥。插件不携带该密钥，不接手机号快捷登录。没有可信续签接口时，失效后提示重新输入 Token。无凭据时展示登录入口，网络失败显示重试，不自动使用演示数据。
4. **传输**。使用 [CheeseSyncEngine](../sdks/ts/src/engine/syncEngine.ts)，显式传入 MemoryUserCacheStore。按 [Node 兼容测试](../sdks/ts/src/engine/nodeCompat.test.ts) 验证宿主 fetch 和 WebSocket，缺失时通过构造参数注入兼容实现。复用 [protoCodec.ts](../sdks/ts/src/protocol/protoCodec.ts) 的二进制编解码。协议真源为 [message_protocol.proto](../server/common/common-api/src/main/proto/message_protocol.proto)，插件不生成第二套绑定。SDK 的 generate:errors 只生成错误码。
5. **同步与分页**。监听 onConversationsChanged、onMessagesChanged、onConnectionChanged。打开会话先取 getMessages，再调用 pullLatestMessages。顶部按会话串行调用 loadOlderMessages，依据 hasMore 停止。列表和 Quick Pick 只收录 direct、group。视图用 SDK 合并后的快照更新，禁止再把 onIncomingMessage 追加一遍。
6. **发送与恢复**。调用 sendTextMessage，按 SDK 的 deliveryState 展示。sending、sent、broker_accepted、committed、delivered、read、failed 分别表示发送中、已发送、队列受理、历史提交、送达、已读、失败。受理后不推断已落库。重连由 SDK 驱动，复用 reconcilePendingSendStatus。状态未知先对账，只对本人失败消息开放 retryFailedMessage，沿用 clientMsgId。已提交消息按会话和服务端 ID 定位，乐观消息按会话、发送人和 clientMsgId 关联，不能按文本去重。
7. **已读与退出**。结合窗口焦点、面板可见性、聊天焦点和滚动到底部状态实现 isConversationActivelyViewed，更新 setActiveConversation。仅满足条件时调用 markConversationRead。退出命令先使旧回调失效，尝试 http.logout，最终执行 stop(true)、删除密钥、清空草稿与面板。强退同样清理。停用插件执行 stop() 并释放订阅，保留已授权凭据。重启后通过历史恢复，不承诺恢复内存草稿和未确定发送。

## 4. Webview 通信与代码分享

宿主为每个视图绑定会话和登录代次。事件包含版本、类型、请求 ID 和必要载荷，宿主回包带递增版本号。视图重新 ready 后拉取当前快照，丢弃旧代次、过期响应和重复提交。只投影可展示字段。

| 方向 | 允许事件 | 校验 |
| --- | --- | --- |
| 视图 → 宿主 | ready、open、older、draft、sendText、retry、focus、atBottom、cancelPreview | 严格解析字段和长度，校验面板绑定、可访问会话、本人消息和请求 ID。拒绝任意命令、文件读取与 URL 请求 |
| 宿主 → 视图 | sessionStatus、conversations、messages、draftChanged、sharePreview、error | 只含显示数据和安全错误文案。视图同样解析类型。不得带 Token、原始异常、环境变量或绝对路径 |

**Send Selection to CheeseIM** 仅在 `editorHasSelection` 且工作区受信时开放，命令处理器独立复查。流程如下。

1. 仅接受工作区内单个非空选区。拒绝整文件、工作区外、未命名、敏感配置文件及多选区。只调用 getText(selection)，不读取全文或环境变量。检查路径归属和符号链接，路径仅保留工作区相对部分。行号从 1 起，选区末尾位于下一行第 0 列时不计该行。
2. 在宿主冻结文档版本、选区、语言、相对路径、起止行和原始代码。检测明显凭据、绝对路径及环境变量赋值，命中则阻止分享。不能保证发现所有业务秘密。过长时要求缩小选区，不截断、不分批。
3. Quick Pick 选择目标，预览完整待发送文本、群聊或单聊标识与目标名。首版使用普通文本，首行放文件信息，代码后加结束标记以保留缩进与尾部空白。按最终 UTF-8 载荷校验服务端限制。预览由宿主生成，视图不回传可替换的正文或目标。
4. 仅宿主原生确认按钮可消费一次性快照。取消、关闭、切换账号、文档变化、目标失效或离线均作废。确认后仅调用一次 sendTextMessage。接收方按普通文本或 pre/code 展示，不执行命令、不打开本地路径、不解析活动 HTML。

Webview 资源限制到扩展构建目录，通过 asWebviewUri 加载。CSP 默认拒绝，脚本使用随机 nonce，样式、字体和图片仅允许本地资源，禁止网络连接、内联事件与 eval。远端头像首版用首字母占位。只使用文本节点渲染外部内容。日志限操作类型、耗时和安全错误码。参考 [VS Code Webview 安全指南](https://code.visualstudio.com/api/extension-guides/webview#security)、[侧栏设计](https://code.visualstudio.com/api/ux-guidelines/sidebars) 与 [SecretStorage](https://code.visualstudio.com/api/references/vscode-api#SecretStorage)。

## 5. 执行单与验收

| 顺序 | 工作范围 | 可复验的完成条件 | 状态 |
| --- | --- | --- | --- |
| 1 | workspace、构建、宿主会话 | F5 打开开发宿主，真实 Token 登录并取得列表。两个视图同时打开只有一次认证和一个连接。拒绝过期 Token | 待做 |
| 2 | 会话列表、编辑器、辅助侧栏 | 两账号单聊、群聊双向收发。历史翻两页无跳动，切会话保留草稿。隐藏或上翻时不误报已读 | 待做 |
| 3 | 可靠性和隐私 | 重复推送、ACK 乱序、断线后补最后一条、失败重试均只出现一条。切号后旧回调无效。退出后无重连 | 待做 |
| 4 | 分享、主题、无障碍 | 取消零发送，确认只发一次。拒绝整文件、敏感内容和伪造消息。280、360、420、900 px 下无页面横向溢出。深浅和高对比主题键盘可用，中文选词不误发 | 待做 |
| 5 | 本地交付 | 在干净配置中安装 VSIX，复测登录、文本收发与退出。检查包内无源凭据、测试夹具和多余依赖 | 待做 |

开发联调先运行 `./start.py standalone`，准备两个独立测试账号的有效 Token 和共同群聊。首版工程建立后的计划命令如下。

```bash
(cd sdks/ts && npm run typecheck && npm test && npm run build)
cd apps
npm ci
npm run typecheck -w cheeseim-vscode
npm test -w cheeseim-vscode
npm run build -w cheeseim-vscode
npm run test:host -w cheeseim-vscode
npm run package:vsix -w cheeseim-vscode
```

宿主测试使用隔离用户目录和测试工作区。自动化覆盖协议事件、去重、分页、断线、取消和注销。真实输入法、视图移动、主题和双账号联调单独记录版本、步骤与结果。首版交付不含市场发布。

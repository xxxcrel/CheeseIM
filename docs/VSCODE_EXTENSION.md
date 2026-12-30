# CheeseIM for VS Code 研发协作与首版实施方案

设计基线为 `1.0.0` 分支 `9494fa5b`。产品目标是让开发者在项目中找到协作对象，分享可定位的上下文，并在讨论中回到代码。首版用真实账号跑通“打开仓库 → 项目群 → 分享选区 → 同事定位到同一版本”。聊天提供传输与讨论能力，好友管理沿用其他客户端。只生成本地 VSIX。

第 1–5 节定义客户端基础与首版交付，第 6–9 节定义研发协作场景、扩展边界和后续验收。所有新增能力均为设计项。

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
4. 仅宿主原生确认按钮可消费一次性快照。取消、关闭、切换账号、文档变化、目标失效或离线均作废。确认后仅调用一次 sendTextMessage。接收方按第 6 节在本地高亮，未知格式按普通文本或 pre/code 展示，不执行命令、不打开本地路径、不解析活动 HTML。

Webview 资源限制到扩展构建目录，通过 asWebviewUri 加载。CSP 默认拒绝，脚本使用随机 nonce，样式、字体和图片仅允许本地资源，禁止网络连接、内联事件与 eval。远端头像首版用首字母占位。只使用文本节点渲染外部内容。日志限操作类型、耗时和安全错误码。参考 [VS Code Webview 安全指南](https://code.visualstudio.com/api/extension-guides/webview#security)、[侧栏设计](https://code.visualstudio.com/api/ux-guidelines/sidebars) 与 [SecretStorage](https://code.visualstudio.com/api/references/vscode-api#SecretStorage)。

## 5. 执行单与验收

| 顺序 | 工作范围 | 可复验的完成条件 | 状态 |
| --- | --- | --- | --- |
| 1 | workspace、构建、宿主会话 | F5 打开开发宿主，真实 Token 登录并取得列表。两个视图同时打开只有一次认证和一个连接。拒绝过期 Token | 待做 |
| 2 | 会话列表、编辑器、辅助侧栏 | 两账号单聊、群聊双向收发。历史翻两页无跳动，切会话保留草稿。隐藏或上翻时不误报已读 | 待做 |
| 3 | 可靠性和隐私 | 重复推送、ACK 乱序、断线后补最后一条、失败重试均只出现一条。切号后旧回调无效。退出后无重连 | 待做 |
| 4 | 分享、主题、无障碍 | 取消零发送，确认只发一次。拒绝整文件、敏感内容和伪造消息。280、360、420、900 px 下无页面横向溢出。深浅和高对比主题键盘可用，中文选词不误发 | 待做 |
| 5 | 项目群与代码定位 | 两个不同目录的同仓库副本可定位同一提交。未提交、缺少版本和无权限均按第 6 节降级。日志分享和提交分享各通过一次双端验收 | 待做 |
| 6 | 本地交付 | 在干净配置中安装 VSIX，复测登录、文本收发与退出。检查包内无源凭据、测试夹具和多余依赖 | 待做 |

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

## 6. 以仓库和代码位置组织协作

### 6.1 项目群

开发者打开一个受信任的仓库，首次执行“关联项目群”。宿主从 [SDK HTTP 客户端](../sdks/ts/src/protocol/httpClient.ts) 的 listGroups 读取当前账号的群，允许绑定多个群并指定一个默认群。此后根据活动文件所属仓库置顶相关会话，分享时预选默认群。切项目不自动发消息、不自动入群、不清除未读。

- 首版绑定为个人偏好，保存在扩展本机状态，按服务端、账号、仓库身份隔离，不写入仓库。优先使用用户确认的 Git 托管主机和命名空间路径。移除 userinfo、查询串和末尾 .git，保留路径大小写，区分 fork。多个 remote 由用户选择。无 remote 仅做本机目录绑定，禁止把目录发出。
- 多根工作区按活动文件最近的仓库根解析。切换 remote 或切号重新匹配。恢复绑定前核对当前群成员资格，离线时不自动发送，退群或群解散后解绑。仓库内的配置文件无权替用户指定目标群。
- 团队统一配置只在需要跨设备分发或管理员维护时引入。优先由已有项目平台提供仓库与群的映射，结果与当前可见群取交集。若归入 CheeseIM，postdesk 暴露受鉴权查询与维护接口，postbook 管理群侧授权和映射。绑定需要仓库管理员与群管理员双侧授权，解绑、权限回收和审计一起交付。不得只凭知道仓库名列出私有群。

### 6.2 从选区到同一版本

发送者在项目中选择一段代码，右键执行 Send to CheeseIM。预览包含目标群、仓库标识、仓库相对路径、语言、行范围、版本和选中正文。仓库标识可关闭，关闭时仅分享片段。接收端从本机已确认绑定的仓库解析目标，禁止使用发送者本机路径。

| 场景 | 卡片与动作 | 失败时的行为 |
| --- | --- | --- |
| 干净文件 | 用完整提交 ID 和仓库相对路径锚定版本。通过本地 Git 读取该版本，校验范围与片段，点击后高亮对应行 | 工作树不同则开对应提交的只读内容，禁止自动 checkout、pull 或下载 |
| 未保存或未提交 | 标注“工作区快照”，HEAD 只能作基线。发送选区原文，可选起止列 | 本机内容唯一匹配时可预览位置，否则仅查看片段，不能声称精确命中 HEAD |
| Commit | 选择提交，展示短 ID、标题、仓库和可选文件。实际定位保留完整 ID | 无本地对象时显示摘要，用户可确认打开已验证的托管链接 |
| Diff | 明确 staged、工作树或两次提交。只发送用户选择的 hunk，含旧新路径、基准和目标版本、左右行范围 | 接收端有两端对象时打开只读对比。未提交、重命名解析失败或缺版本时仅展示 hunk。禁止自动应用补丁 |
| PR、Issue | 先支持粘贴受信任托管域的 HTTPS 链接。绑定仓库、类型、编号，用户点击打开。后续授权后再读取标题、状态和评论锚点 | Issue 自身没有文件坐标。只有明确关联提交、文件与行的评论才提供代码跳转。无权访问时不借发送者凭据代查 |

Git 数据优先通过 [VS Code 内置 Git 扩展接口](https://github.com/microsoft/vscode/blob/main/extensions/git/src/api/git.d.ts) 的仓库、提交和差异操作获取。先校验 [Workspace Trust](https://code.visualstudio.com/api/extension-guides/workspace-trust)，Git 不可用仍可分享普通片段。禁用任意命令 URI、绝对路径、路径穿越、跨仓符号链接和消息驱动的 shell。外链交由宿主按托管域和路径模板生成。

语法高亮由接收端本地完成。只加载打包的语言语法，以令牌和 CSS 类渲染，不执行正文或拼接 HTML。语言未知、超量或解析超时退回纯文本。发送者有仓库权限不代表群成员有权限。正文一经发送即按 IM 群历史规则可见，敏感仓库默认建议仅发链接，目标平台自行鉴权。

### 6.3 日志与异常

只处理用户主动选择的文本。首版支持编辑器选区和主动粘贴到本地预览框。终端或输出面板无法可靠取得选区时提供粘贴入口，不后台读取终端、整份日志、剪贴板或环境变量。

在宿主去除控制字符，屏蔽 Authorization、Cookie、令牌、连接串凭据、个人目录和已配置的业务敏感项。私钥块等高风险内容直接拒发。解析堆栈时只提取可核对的仓库相对路径和行号，同名文件交给用户选择。预览展示脱敏结果、命中数量、目标群和最终字节数，允许继续删减。只将最终文本交给 Webview 和 SDK，原文不写日志、不进入草稿或失败重试缓存。自动脱敏有漏检风险，发送前必须人工复核。

## 7. 消息承载与跨端兼容

| 能力 | 当前依据 | 实施选择 |
| --- | --- | --- |
| 文本与扩展字段 | [ProtoMessage](../server/common/common-api/src/main/proto/message_protocol.proto) 含 content、content_type 和 attributes。[TS 编解码](../sdks/ts/src/protocol/protoCodec.ts) 已读写 attributes | 首版纯文本可读，插件识别固定版本的展示格式。后续使用 TEXT 加受限属性，正文仍独立可读 |
| SDK 发送 | [sendTextMessage](../sdks/ts/src/engine/syncEngine.ts) 只构造回复属性，正文会 trim | 首版用标题与结束行包住原文，避免丢失首尾缩进。结构化版本再扩展类型安全的可选参数，同步乐观消息、协议发送、缓存及重试 |
| 网关限制 | [postoffice.yml](../server/infra/config/src/main/resources/modules/postoffice.yml) 默认文本 16,384 字节，CUSTOM 和信封上限均为 65,536 字节，可配置 | 按 UTF-8 校验正文，另算信封开销。超限缩小选区或只发链接。CUSTOM 可被网关接收，其他端完整展示仍待验证 |
| 历史与幂等 | [消息指纹](../server/common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendFingerprint.java) 使用业务身份及内容，属性参与一致性判断 | 同一次重试保持 senderId、规范会话 ID、clientMsgId、正文和属性不变。变更内容须新发。正常走历史、撤回、离线同步和权限链路 |

建议的首版消息示例，所有客户端都可阅读：

```text
[CheeseIM Code v1] java · team/order · src/Retry.java · L42–44 · 工作区快照
    if (retryable) {
        scheduleRetry();
    }
[End CheeseIM Code]
```

首版解析只处理受限格式，包含边界歧义时按文本展示。版本化卡片拟使用 `dev.v`、`dev.kind`、`dev.repo`、`dev.path`、`dev.rev`、`dev.lines`、`dev.lang` 等白名单属性，具体键名和枚举在 SDK 评审后冻结。禁止任意透传 attributes、把大型载荷放进属性或把 JSON 当作新网关命令。所有属性都可由客户端伪造，只提供展示提示，不能证明机器人身份、项目权限或任务授权。

验收覆盖 SDK 本地回显、在线推送、离线拉取、重试、撤回与其他客户端的可读预览。撤回清除派生代码和跳转操作。即使收到的内容匹配卡片格式，也必须由用户主动点击才可导航。

## 8. Bot 与 Webhook

**最小链路**：现有 CI 或集成平台接收事件 → 校验来源并按项目路由 → 以固定机器人账号向项目群发送 → CheeseIM 正常投递与历史同步 → IDE 按项目聚合。IDE 关闭不影响事件接收，插件不监听公网端口。

[ServerAdminController.sendServerMessage](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java) 已提供 `POST /api/server/messages/send`。现有入口可指定 senderId、groupId、clientMsgId、content 和 contentType，没有映射任意 attributes。它使用 [S2S 管理鉴权](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/auth/ServerApiAuthInterceptor.java)。仅受控内网后端可调用，禁止将管理密钥下发至插件、仓库脚本、外部 Webhook 或各个 Agent。

1. 优先复用已有集成平台。只需一个群时也可用独立、可撤销的普通机器人账号经 SDK 发消息，限制群成员范围。没有可信接收端时，第三方直接推送暂不可用。面向多租户再评审受限的集成入口，不能直接代理任意管理请求。
2. 来源与项目建立授权映射，按提供方校验签名或受控凭据、时间和重放。固定发送者和群白名单，禁止从外部请求直接采纳目标群、发件人和任意回调地址。机器人遵守群权限、禁言和移除规则。
3. 统一投影为来源、项目、对象 ID、事件 ID、状态、版本、发生时间、摘要和受信任详情链接。Jenkins / GitHub Actions 按流水线运行聚合，Argo CD 按应用与部署版本聚合，监控按告警实例区分触发与恢复。失败优先提醒，重复进度静默，用户可按项目降噪。
4. 由集成端把来源、项目、稳定事件标识和状态变更序号映射成固定 clientMsgId。同一投递重试保持内容不变，恢复事件独立发送。乱序事件保留历史，聚合视图按来源版本更新，缺少可靠版本时不推断当前状态。
5. [SendMessageResp](../server/common/common-api/src/main/java/com/cheeseocean/im/common/api/dto/message/SendMessageResp.java) 的 accepted 仅指队列受理。集成端处理超时重试、拒绝告警和来源补偿。若承诺必达，需要可核对历史提交的接口或授权账号对账；当前 S2S 发送返回值单独无法证明已提交。构建系统仍是构建结果的权威来源。

首个验收场景为同一条构建失败重复投递两次、插件离线后重开仅见一条、随后收到恢复事件。伪造来源、跨项目投递、机器人被移除均不得产生可见消息。

## 9. Agent 通讯与实施顺序

开发者与 Agent 对话、Agent 间报告进度可沿用独立账号和现有单群聊。任务执行由已授权的 Agent 运行平台管理，聊天消息只能表达意图和结果。普通消息、引用文本、代码注释、日志和 Bot 卡片均不得直接触发执行。

**任务示例**。开发者选中失败的测试栈，点击“请求分析”，确认接收 Agent、仓库、提交、脱敏片段和只读权限。运行平台核验发起人及项目权限，创建 taskId。Agent 返回分析和关联提交链接。写文件、推送或部署须另行授权。Agent 转派必须由平台重新授权，限制调用层数、运行时间和资源预算，防止相互触发。

| 状态归属 | 唯一判定者 |
| --- | --- |
| 消息受理、历史、设备送达和已读 | 现有 CheeseIM 各环节。聊天已读不能代表任务已领取 |
| 任务创建、领取、运行、取消、超时、成功和失败 | Agent 平台，按 taskId 和请求幂等键去重。重放一次聊天历史不能重复运行 |
| 工件、代码版本和执行授权 | 仓库、CI 或 Agent 平台。消息只带摘要、关联 ID 和受鉴权链接 |

没有任务平台时先提供普通对话与结果通知。可靠分发的阻断场景为 Agent 执行成功后、发回结果前崩溃。仅靠 IM 重投无法区分未执行和已执行，必须由执行方持久记录任务、查询结果并补发通知。跨 Agent 协议至少约定任务 ID、父任务 ID、发起主体、目标、操作范围、输入引用、截止时间、结果引用和状态版本。凭据不随消息传输。

| 优先级 | 可交付范围 | 进入下一步的证据 |
| --- | --- | --- |
| P0 项目协作 | 本机项目群绑定、代码高亮与版本定位、Commit、脱敏日志、真实单群聊 | 两台机器不同路径完成分享和定位，错误版本不误跳，取消零发送 |
| P1 评审 | 选定 Diff、PR 和 Issue 链接、版本化卡片、跨端回退 | 在线与离线一致，无 Git、无权限和私有仓库均能安全降级 |
| P2 事件聚合 | 先接一条 CI 失败和恢复链路，再按需扩展来源、团队绑定与授权 | 重复、乱序、离线补拉、密钥撤销及跨项目隔离测试通过 |
| P3 Agent | 先只读分析和结果通知，再做可取消、可审计的任务及受控转派 | 重放不重复执行，撤权立即阻断新任务，崩溃后可对账 |

以上规划不改变现有六服务边界，不在消息发送热路径调用 Git、CI 或模型服务。引入共享绑定、独立接收服务或任务存储前，先验证已有项目平台是否能承担相应职责。

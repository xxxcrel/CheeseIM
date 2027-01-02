# CheeseMobile 原生移动端架构设计

**评审稿 v1.1 · 2027-01-02 · 草案**

源码基线为本地 `1.0.0` 分支 `eb1a59da341bb66e1af21753030bb9ebd4642c37`。仓库已有 Go、TypeScript SDK 和桌面、Web 等客户端，尚无原生移动端工程。以下现状取自该提交，移动端接口、目录、存储与指标均为提案。

## 1. 评审结论与范围

**建议进入最小宿主验证。** 保留 iPhone 优先、原生 UI、进程内 Go Engine 与单账号 SQLite 的方向。首个验收场景是断网杀进程后重开，能读取缓存、找到原待发消息，恢复连接后同一条消息只显示一次。绑定能编译只覆盖其中一步。

| 优先级 | 触发场景与风险 | 设计决策与验收 |
|---|---|---|
| 阻断生产接入 | 默认 TCP 明文直连，首帧携带 IM Token | 先打通受信 TLS、HTTPS 与业务代签，验证错误证书时零业务帧。见 §7.1、R14 |
| 阻断可靠发送 | 发包后落库前退出，或受理 ACK 丢失，重连扫描找不到原消息 | 本地先提交，固定 ID 与业务载荷，按待发索引核对。见 §6.1、R01–R04、R12 |
| 阻断离线首屏 | 断网时无法走完登录开库，万会话逐个同步拖慢可用时间 | 本地解锁与在线认证分离，先查本地窗口，分批恢复。见 §3、R13 |
| 阻断通知交付 | 只接入 APNs 客户端仍无登记闭环，换号可能收到前账号正文 | 确认绑定归属、载荷白名单和解绑，完成跨账号真机验证。见 §7.2、R15 |
| 高 | 历史补拉误发 ACK、部分已读清空全部未读、退群后旧覆盖仍生效 | 按来源区分处理，权限变化废止旧窗口，独立合并水位。见 §6.2、R16–R18 |
| 高 | 上传成功后进程被杀，重复上传改变附件身份 | 上传与发消息分步持久化，复用原媒体对象。见 §7.3、R19 |

**首版**覆盖业务登录、会话列表、联系人、单聊、已有群聊、文本、图片、历史分页、草稿、未读与已读、单聊送达、撤回同步、通知跳转和退出。未知业务消息保留类型并显示占位，控制消息单独分流。允许重复传输、短时状态未知和通知缺失，授权端恢复后须能发现并拉到最后一条可见消息。

**后续**再做建群与群管理、语音、视频、文件、全文检索、分享扩展、iPad 分栏和通话。首版不新增服务、Topic 或客户端长连接协议，不承诺后台常驻。iOS 26 为候选最低版本，发布前依据用户覆盖和真机表现决定。Android 先验证绑定，随后开发 Compose 页面。

## 2. 现有实现与复用边界

| 代码依据 | 已有能力与待补工作 |
|---|---|
| [Go SDK 模块](../sdks/go/go.mod) · [Store 契约](../sdks/go/engine/store.go) | Go 1.26.0，基础模块直接依赖 Protobuf。移动端实现 Store 及 CoverageStore、SendRejectionStore、MutationCursorStore 三个可选接口。SQLite 驱动与绑定工具隔离在独立 Go 模块 |
| [Client](../sdks/go/client/client.go) · [媒体](../sdks/go/client/media.go) · [TCP 帧](../sdks/go/transport/tcpim/frame.go) | SendText 和 SendAttachment 都将入参 requestID 同时写入帧头和 ClientMsgId。EncodeFrame 拒绝超过 16 字节的 ID。复用这两个入口，不直接传带连字符的 UUID |
| [Engine](../sdks/go/engine/engine.go) · [Engine 媒体](../sdks/go/engine/media.go) | SendText、SendMedia 先调用 SDK 再 UpsertMessages。reconcilePendingSendStatus 逐会话只查最近 200 条且仅筛选自己的 BrokerAccepted。补充持久化入队及待核对查询，覆盖发包结果未知的记录 |
| [桌面 SQLite](../apps/CheeseDesk/internal/store/sqlite_store.go) · [测试](../apps/CheeseDesk/internal/store/sqlite_store_test.go) | 可复用接收事务、墓碑与乱序合并样本。桌面使用 modernc.org/sqlite、WAL 与 FTS5，当前未实现 GetMutationCursor / SetMutationCursor。移动端不跨模块导入 internal 包，不照搬删除逻辑与全文索引 |
| [服务端职责与恢复](../server/docs/architecture/ASSESSMENT.md) · [客户端协议](PROTOCOL.md) | postoffice 受理，postmaster 历史事务裁决提交，postbook 管会话与用户水位，postdesk 提供 HTTP。postbox 是 postbook 内会话模块，离线推送归 postman，媒体归 postdepot |

## 3. 分层与启动

```mermaid
flowchart TD
    I["iPhone · SwiftUI / UIKit"] --> S["Swift Package"]
    A["Android · Compose"] --> K["Kotlin SDK"]
    S --> B["进程内绑定"]
    K --> B
    B --> E["Go Engine + Client"]
    E --> D["当前账号 SQLite"]
    E --> G["postoffice · 二进制 TCP"]
    E --> H["postdesk · HTTP 控制面"]
    G -->|INGRESS| M["postmaster"]
    M -->|OFFLINE_PUSH| P["postman"]
    P --> N["APNs / Android 厂商渠道"]
    N -.-> I
    N -.-> A
    H --> F["postdepot"]
    E -->|短期授权| O["对象存储"]
```

| 目录提案 | 职责 |
|---|---|
| `sdks/go/engine`、`sdks/go/client` | 共用协议、收发、同步与恢复，提供可测试的本地打开、持久发送和传输注入能力。现有 Go 应用与共享契约一起回归 |
| `sdks/mobile/store`、`sdks/mobile/binding` | 同一独立 Go 模块，持有 SQLite、迁移、查询、绑定和回调生命周期。每个登录会话一个引擎，一个库所有者 |
| `sdks/swift`、`sdks/kotlin` | 封装 XCFramework 与 AAR，分别提供 async API 和 suspend / Flow |
| `apps/CheeseMobile/ios`、`apps/CheeseMobile/android` | 原生界面、系统生命周期、业务登录、凭证、推送令牌、媒体选择与无障碍。页面只保留可见窗口、选择与滚动锚点 |

### 3.1 离线打开与在线恢复

现有 `Engine.LoginWithToken` 先调用 `Client.LoginWithToken`。[LoadInitialData](../sdks/go/social/service.go) 顺序读取好友、群、会话、最大序号与已读快照。随后 `finishSessionSetup` 才打开 Store，并在启动事件循环前遍历会话同步撤回、核对发送、重放送达。只做 Swift 列表分页无法消除这些开销。

1. **锁定**。首次使用、退出、强退或身份不明时仅显示登录页。离线重开要求系统受保护存储可用、上次已验证的业务身份与环境匹配，且本地离线访问授权仍有效。业务方未定义离线授权期限前，过期或无法确认时保持锁定。离线期间无法即时获知远程撤权。
2. **本地可用**。拟增加独立开库入口。用环境、应用、已验证用户和安装身份核对库归属，完成迁移后先查本地首屏。允许离线草稿与持久入队，身份核实前只允许认证相关请求，暂停消息发送和回执。网络失败保持原库可读。
3. **联网恢复**。首帧 AUTH 成功后比对服务端 userId 与预期身份，设备和平台与签发信息一致。若不匹配，立即隔离旧库，停止恢复。复用已打开的句柄。会话增量、可见水位、当前窗口和待发核对优先，重新确认目标有效后放行发送。
4. **补齐**。其余会话撤回分批续拉，打开会话立即提升优先级。未追平时标明同步中，避免展示尚未核实的旧预览。每次让出执行权前落游标，支持中断续跑。分别测量本地首屏、在线可发、全量收敛和 HTTP 请求数。先记录全量路径数据。服务端已提供 [max-seqs/page 与 read-snapshots/page](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ConversationController.java)，Go 侧已有读快照分页方法，需补最大序号分页接入。单页缺失的会话不能按全量删除。

## 4. 原生体验

### 4.1 iPhone 信息架构

底部使用系统 TabView，提供「消息」「联系人」「我的」。每个标签独立维护 NavigationStack。聊天页隐藏底栏，返回时恢复原列表位置与搜索条件。点击通知先解析账号与会话，再复用同一导航路径。

| 页面 | 实现 | 交互要求 |
|---|---|---|
| 消息 | SwiftUI List、searchable、系统工具栏 | 置顶、未读、草稿和发送失败有独立语义。断网时显示缓存与连接状态 |
| 聊天 | SwiftUI 容器嵌入 UICollectionView | 稳定行 ID、差量更新、反向分页和未读定位。禁止每条消息全量刷新 |
| 输入区 | UITextView、系统键盘布局约束 | 多行自增高，中文输入法组合中禁止误发送，交互式收键盘不跳动 |
| 图片 | PhotosPicker、缩略图缓存、原图按需加载 | 先按宽高比占位，取消离屏解码，下载失败单项重试 |
| 联系人与我的 | SwiftUI、Observation | 联系人分组、资料、通知预览设置、账号与本地数据管理 |

**材质策略。** 先使用系统导航栏、TabBar、菜单和工具栏。自定义输入区只在外层采用一层玻璃，相关按钮可通过 GlassEffectContainer 组合。消息气泡使用实色背景，强调色与[共享设计令牌](../apps/shared/cheese-ui/src/styles/tokens.css)对齐，采用 `#f5b800` 搭配 `#181404`。浅色、深色分别配置语义色，避免用单一颜色表达失败或未读。开启减少透明度时提供实色背景，减少动态效果时关闭自定义形变。支持动态字体、VoiceOver 和至少 44 × 44 pt 的主要点击区域。

**时间线算法。** 首次读取最近 50 条，向上分页前保存首个可见 localID 和相对视口的 Y 偏移。新快照布局完成后恢复锚点，锚点已删除则使用最近的存活邻居。用户原本距底部不超过 80 pt 且未拖动时，自动跟随新消息。其余情况显示「新消息」按钮。收到 ACK 后原位更新同一行。窗口初始上限 200 条，优先裁掉远离视口的一侧，支持双向回填。跳到旧消息时独立查询目标附近的数据。

### 4.2 Android 跟进

Kotlin、Compose、Material 3、ViewModel 与 StateFlow 复用相同领域契约和测试样本。LazyColumn 使用 localID 作 key，分页前后保持相同锚点。适配系统返回、边到边布局、键盘 Insets 与通知渠道。仅当真机指标不达标时评估 RecyclerView。两端共享消息语义和品牌色，导航、材质与动效遵循各自平台。

## 5. SDK 与跨语言契约

Swift 草案区分本地打开、在线认证、刷新与销毁。actor 隔离会话，阻塞工作移出主线程，MainActor 只消费不可变快照。Kotlin 使用相同字段与取消语义。

```swift
protocol IMClient: Sendable {
    func openLocal(_ identity: VerifiedIdentity) async throws
    func connect(token: String) async throws
    func resume() async throws
    func conversations(after: String?, limit: Int) async throws -> ConversationPage
    func messages(in id: String, window: MessageWindow) async throws -> MessagePage
    func enqueueText(_ text: String, in id: String, intentID: String) async throws -> String
    func enqueueImage(_ file: AccountFile, in id: String, intentID: String) async throws -> String
    func markRead(in id: String, through seq: Int64) async throws
    func events() async -> AsyncStream<IMEvent>
    func logout() async throws
    func close() async
}
```

- **绑定**。仅导出 Start、Submit、Cancel、Close 与一个事件接收器。进程内只传基础类型与字节数组，消息体按版本生成类型，复用已有类型。长连接以 [message_protocol.proto](../server/common/common-api/src/main/proto/message_protocol.proto) 为准。禁止把桌面 IPC、Go channel、context 或数据库句柄暴露给原生层。
- **请求**。带 version、sessionEpoch、requestID、operation 和 payload。序号为 Int64。Submit 只确认入队，队列满同步返回忙。已接收请求按代际和请求号完成一次。取消查询丢弃迟到结果。取消等待时保留已提交的发送意图，重查或重试同一 intentID 返回原 localID。Close 幂等，先停止接单，取消任务，完成等待者，等写入与回调退出后再释放句柄。
- **事件**。单一消费者读 Engine.Events，再向多个页面分发。消息变化按会话在 16–50 ms 内合并，携带代际、版本和受影响行。强退、认证错误与请求结果不得合并丢弃。先订阅再读取带版本快照，丢弃旧版本，版本跳跃或 EventResyncRequired 触发重查。仅桥接丢事件时重查本地，传输中断或服务端进度未知时还要执行 §6.2。
- **分页**。会话按置顶降序、更新时间降序、会话 ID 升序做复合游标分页。排序变化重取首屏，按 ID 去重。消息窗口支持最近、向前、向后和围绕 seq 定位。无 seq 的本地消息独立排序，不能作为历史翻页边界。
- **错误**。跨桥保留 [IMError](../sdks/go/types/error.go) 的 code、action、requestID、retryAfter 和 HTTP 状态。依据[公共错误目录](../contracts/errors/error-codes.json)处理拒绝、退避、重新认证、重连和重同步。未知码保留原值，停止自动重发。本地离线、磁盘失败、协议不兼容与发送结果未知独立表达。

## 6. 本地数据与一致性

Go Store 独占账号库，Swift 和 Kotlin 不直接写 SQLite。采用串行短写事务，网络 I/O 移到事务外。WAL、同步级别及驱动通过真机强杀、磁盘满和升级测试后确定。以下为逻辑约束，表名待实现冻结。

| 数据 | 约束 |
|---|---|
| conversations、drafts | conversation_id 唯一，保留 pinned、updated_at、preview、unread、read_seq、peer_read_seq、peer_delivered_seq 与 server_max_seq。草稿按会话隔离 |
| messages | local_id 稳定主键。会话内对正 seq 和非空 server_msg_id 分别建部分唯一索引。非空 client_msg_id 按会话、发送者去重。自发 ID 在账号内唯一，避免 ApplySendAck 仅凭 ID 误配 |
| message_outbox | local_id 唯一关联消息，保存不可变目标、正文或附件描述、client_msg_id、状态、尝试次数、下次时间、错误码。按状态与下次时间索引。intent_id 的去重关系保留在消息上，终态清队列后仍能查询 |
| pending_delivery_acks | 记录 operation_id、会话、设备和待确认水位。仅在服务器确认后完成，禁止换设备重放 |
| sync_state、coverage_ranges | 会话增量游标与各会话已覆盖区间分开保存。远端最大 seq、实际消息最大 seq、连续覆盖上界和已读水位各自独立 |
| mutation_cursors、tombstones | 每会话保存撤回游标。墓碑按会话和 server_msg_id 唯一，mutationVersion 单调合并 |
| attachments | 账号相对路径、尺寸、校验值、上传会话、分片进度、mediaId 和引用关系。未终结任务持有文件引用 |

`Engine.toMessageRecord` 优先用 serverMsgId 再用 clientMsgId 构造 ID。原生行标识取库内 localID，接收回显、ACK、历史页或状态结果时在同一事务内匹配并合并，保留最初的本地行。重复传输不重复加未读。正式消息按 seq 排序，待发项按本地入队序排列，回填 seq 时允许原行移动。

### 6.1 可靠发送

**身份与边界**。桥接 requestID 关联一次调用，intentID 标识一次用户操作，localID 标识一行。首次入队生成独立的 clientMsgId，现有 Go 入口可使用 16 个 ASCII 字符的安全随机串，落库冲突时在首次发送前重取。帧头限制适用于当前共用 ID 的发送方式。[协议限制](../server/services/postoffice/docs/TCP_PROTOCOL.md)默认文本 16 KiB、富媒体元数据 32 KiB、长连接帧与发送包体 64 KiB。按 UTF-8 和编码后帧长校验，以部署限制为准，不能采用 Go 解码器的 1 MiB 上限作为发送预算。

[历史映射主键](../distro/postgres/schema-history.sql)为 `(conversation_id, sender_id, client_msg_id)`。[MessageSendFingerprint](../server/common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendFingerprint.java) 用规范身份派生稳定 serverMsgId，忽略时间、seq 和动态离线推送位等字段。同一身份更换正文或附件会造成载荷冲突。目标会话变化会改变幂等身份，必须按新意图发送。只有历史事务分配正式 seq，客户端绝不预分配。

| 输入 | 本地事务与下一步 | 展示 |
|---|---|---|
| 用户确认发送 | 同事务写消息、发送意图、预览并清对应草稿，提交后返回 localID。失败保留输入，禁止发包 | 排队中 |
| 首次尝试 | 在线且身份有效时按会话顺序取到期项，先提交尝试标记，再调用 Client。图片先完成 §7.3 | 发送中 |
| CHAT_SEND_BROKER_ACCEPTED | 合并 serverMsgId，保留 Outbox。网关仅确认 INGRESS 受理 | 已受理 |
| 超时、断线、尝试后重启 | 查询原 ID，补拉授权历史。无法确定是否发出时进入同一核对流程 | 待确认 |
| COMMITTED 或匹配的正式历史 | 合并 serverMsgId、seq 与消息，移除待发项。确认信息不完整时保留补拉任务 | 已发送 |
| 确定未受理、REJECTED 或 7004 | 按原请求或消息身份匹配。只终结尚未提交的记录，保留失败原因。迟到拒收不覆盖已提交结果，后续权威提交优先 | 发送失败 |
| 对端 delivered / read 水位覆盖正式 seq | 对自己的规范单聊消息按水位派生，已读优先。禁止用通用 Status 字段推断设备送达 | 已送达或已读 |

**恢复**。按待发索引扫描，包含未尝试、尝试中、已受理和待确认项，不依赖会话列表或最近 200 条。对同一会话每批 1–100 个 ID 调用 `POST /api/im/conversations/{conversationId}/send-status`。[服务端核对](../server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/history/MessageHistoryQueryServiceImpl.java)先查历史映射，再查拒收缓存，均未命中为 PENDING。按 ID 匹配响应，缺项保留待确认。

```mermaid
sequenceDiagram
    participant U as 原生界面
    participant E as Go Engine
    participant D as 账号 SQLite
    participant G as postoffice
    participant H as postdesk
    U->>E: enqueueText(intentID)
    E->>D: 同事务写本地行和 Outbox
    D-->>E: 已提交
    E-->>U: localID
    E->>D: 登记尝试
    E->>G: CHAT_SEND(固定 clientMsgId)
    opt 收到受理 ACK
        G-->>E: serverMsgId
        E->>D: 标记已受理并保留 Outbox
    end
    E->>H: 按原 clientMsgId 核对
    alt 已提交或已明确拒收
        H-->>E: COMMITTED / REJECTED
        E->>D: 合并终态并清理待发项
    else 状态未知或查询失败
        E->>D: 保留原行和核对进度
    end
    E-->>U: 按同一 localID 刷新
```

**重试边界**。尝试标记提交后、socket 写入前强杀也会留下待确认记录，重启时无法仅凭标记确定是否发出。群拒收记录按发送者写 Redis HASH，每次写续期 7 天。过期后可能无法判定拒收，永久幂等期限也不能从这个 TTL 推导。未尝试项恢复后自动发送。尝试过的消息只在已验证的重试窗口内、错误动作允许且载荷不变时按原 ID 有界退避。已受理项优先查状态。窗口未确认、查询预算用尽或拒收记录可能失效时停止自动重发，保留人工核对入口。编辑内容或明确另发使用新意图与新 ID，提示原消息仍可能提交。

### 6.2 接收、补洞与权限

1. **实时接收**。只有当前用户参与的规范单聊 `s:<min>:<max>`、对方发送且 seq 为正的实时消息才登记送达。SaveIncomingWithDeliveryAck 原子写消息和待回执，提交后用原 operationID 和当前连接 deviceId 发送。收到匹配响应或本账号同会话确认水位覆盖后完成。写 socket 成功仍保留 pending。群聊、通知、自发回显、历史页、补洞页和系统推送均不产生设备 ACK。7004 只更新拒收状态，禁止写入聊天或增加未读。
2. **发现会话**。登录、回前台和传输溢出后，经 `/api/im/conversations` 下的 `sync/incremental`、`max-seqs`、`read-snapshots` 恢复。合并会话视图和水位，覆盖无持久会话视图的超级群。会话游标为 versionId、version、idHash。全量重建保留独立控制水位、墓碑和待核对意图。所有写入成功再提交游标，失败后从持久游标恢复 SDK 内存位置。
3. **按范围恢复**。使用 `POST /api/im/conversations/sync/pull`。已有 101–103，实时 106 先到，即使 104–105 首次补拉失败也保留该缺口，下次计算整个目标窗口的差集。页落盘后才记覆盖，未完成且无进展时停止本轮，缩小批次再试。禁止把送达水位或孤立高 seq 当作连续覆盖。
4. **可见性**。[postbook](../server/services/postbook/src/main/java/com/cheeseocean/im/postbook/postbox/ConversationSyncServiceImpl.java) 裁剪到可见下界和已提交上界。无权或无有效区间也可返回空页且 completed=true。[Go CatchUpRange](../sdks/go/sync/coverage.go) 会把完成页推进到请求右端，缺失会话项也按区间完成处理。移动端仅请求已知已提交范围，缺项视为待核实，不能用空页证明有权或永久覆盖未来消息。已知退群、删除或可见范围改变时隐藏旧窗口、清理媒体授权缓存，重新授权后重建受影响覆盖。
5. **撤回**。即使 maxSeq 未变，也按 `{conversationId}/mutations` 的 afterCreatedAt、afterMutationId 继续翻页。先落墓碑、隐藏正文并修正预览和附件引用，再提交游标。Engine 当前每次最多循环 20 页、每页请求 100 条，仍有更多时跨轮续拉。重复页幂等，无进展时退出并记录。当前 setMutationCursor 忽略持久化错误，移动端须传递写入失败并从最后成功的游标续拉。
6. **已读**。前台且确实看到消息后才提交 `PUT /api/im/conversations/{conversationId}/read-seq`。当前 Engine.MarkRead 成功时直接清本地未读，ConversationRecord 也没有独立的本端 readSeq。移动端需接入快照并保留阅读边界之后的未读，遇到并发新消息重新取数。禁止用最大 seq 减已读 seq 估算可见条数。群聊不显示全员送达或已读。
7. **删除**。主动删除前处理未完成发送，等服务端成功再收起本地会话。服务端按 deleted_seq 隐藏，后续更大 seq 可重现。其他端删除或权限变化时冻结未发项，已尝试项仅核对，禁止因同步删除或重建会话而静默清除待发记录。

## 7. 生命周期、通知与媒体

### 7.1 身份与传输

业务后端完成登录，经 [ServerAdminController](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/controller/ServerAdminController.java) 的 S2S 接口 `POST /api/server/tokens` 代签，客户端仅接收当前会话凭证和已验证身份。签发指定稳定安装 deviceId 和 platformId（iOS 1、Android 2），禁止依赖默认设备值。Go Config.DeviceID 与签发值一致，[网关](../server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatDeliveryMessageHandler.java)校验送达设备。仅设置客户端 Platform 字符串不能改变令牌身份。业务签发密钥与 APNs 私钥留在服务端。

[默认拨号](../sdks/go/transport/tcpim/client.go)使用 net.Dialer，Client.New 当前传 nil 拨号器。生产拟通过 Client 配置注入经过验证的 TLS 拨号器，连接获准的 TLS 入口，确认终止位置和内网转发边界。先完成证书链和主机名验证再发 AUTH。控制面和媒体使用 HTTPS，限制签名 URL 目标与重定向，禁止把 IM 凭据带给对象存储。错误证书、降级和未批准的网关地址均拒绝。明文仅供隔离环境测试。

| 触发 | 处理与恢复 |
|---|---|
| 前台断网、网络切换、SERVER_GOAWAY | Engine 已有 GOAWAY 延迟迁移和 [ReconnectWithBackoff](../sdks/go/engine/reconnect.go)。同一代际只允许一个恢复任务，原生网络事件合并唤醒。成功后重放送达、查待发、同步快照和撤回 |
| 后台与回前台 | 后台保存草稿和锚点，停止非必要工作，允许系统挂起。回前台检查身份与连接，即使连接表面仍健康、没有推送也执行增量刷新。不得用 Logout 模拟暂停 |
| 凭证过期 | 通过业务会话串行取新令牌，复用 TokenProvider 与重连入口。Client.RefreshToken 写帧返回后就更新本地令牌，写成功不能证明网关续期成功。认证失败停止发送，凭证失效进入登录页 |
| FORCE_LOGOUT | 立即废止旧 sessionEpoch，持久撤销本地自动登录资格，停止重连和出站任务。清凭证、角标、通知和内存快照。隔离历史库直至同一账号重新认证 |
| 主动退出或切换 | 先冻结旧任务，趁旧身份有效按原绑定解绑，再退出并释放库。Client.Logout 忽略远端 HTTP 注销错误，本地退出不能证明远端撤销。离线退出须清本地访问资格，保留服务端解绑待核验状态，不保存旧令牌用于重试 |
| 用户选择清除历史 | 明示未发送内容和不可恢复的本地文件，确认后关库并清理数据库、WAL、附件、缩略图和凭据。保留历史时仍需重新校验归属才能解锁 |

### 7.2 通知的交付边界

**现状**。[OnlineDeliveryDispatcher](../server/services/postmaster/src/main/java/com/cheeseocean/im/postmaster/delivery/OnlineDeliveryDispatcher.java) 按离线或在线投递失败及 needOfflinePush 决定是否投递 OFFLINE_PUSH。其他端在线接收成功时，不能保证挂起的 iPhone 也收到通知。[ApnsPushProvider](../server/services/postman/src/main/java/com/cheeseocean/im/postman/provider/ApnsPushProvider.java) 已支持厂商发送，启用、环境、Bundle ID 与密钥仍需按部署核验。

[DeviceTokenService](../server/services/postman/src/main/java/com/cheeseocean/im/postman/service/DeviceTokenService.java) 按用户和平台保存令牌，同一平台再登记会覆盖旧值。当前 postdesk 未发现客户端注册、轮换和解绑入口，生产代码未找到对 saveDeviceToken 的外部写入调用。现有过期清理不能证明注销即时解绑。[离线事件](../server/common/common-core/src/main/java/com/cheeseocean/im/common/core/push/OfflinePushEventFactory.java)可能含正文，[通知生成](../server/services/postman/src/main/java/com/cheeseocean/im/postman/service/impl/OfflinePushServiceImpl.java)可取正文摘要，[透传字段](../server/services/postman/src/main/java/com/cheeseocean/im/postman/provider/PushPayloadFields.java)还包含发送者和扩展属性。现状无法承诺默认隐藏内容和安全识别目标账号。

**发布前需要闭合的契约**。

- 原生按 [APNs 注册流程](https://developer.apple.com/documentation/usernotifications/registering-your-app-with-apns)获取令牌。业务后端验证当前身份后登记、轮换和撤销，postman 作为厂商令牌绑定的唯一维护方。明确应用、环境、用户、设备、平台、厂商及绑定版本。首版可评估每账号每平台仅保留最后一台，限制需产品确认。同平台多设备同时接收需要另行调整存储与路由。
- 解绑和厂商失效回执只作用于匹配的旧绑定。换号、撤权、超时和轮换后验证旧通知与旧回执不会覆盖新绑定。离线退出期间由服务端核验绑定有效性与过期，缺少这项能力时关闭通知功能，限制在无推送的内部验证。
- 服务端默认发送通用提示，白名单仅传不可直接识别账号的绑定标识及必要定位信息，禁止任意透传正文和属性。点击后核对当前绑定与会话权限，按 conversationId 和 seq 定位。目标已撤回则展示撤回状态，缺少绑定信息、无权或用户不匹配时不展示缓存正文，不自动换号。重复通知复用导航路径。
- 推送不写消息库、不触发送达或已读。用户拒绝权限、桌面在线或[后台更新被延迟或丢弃](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app)时，依靠 §6.2 恢复。只在已核实当前账号后刷新角标。

### 7.3 图片与文件恢复

1. **暂存**。相册选择结果复制进当前账号的持久目录，限制实际字节、像素和解码并发，校验类型、路径与文件完整性。先完成临时文件写入和改名，再事务登记本地消息、引用和待上传状态。崩溃后清理无引用文件，丢失源文件时显示可恢复错误。跨桥只传相对路径和元数据。[SendMediaFile](../sdks/go/engine/media.go) 仍会整文件读入内存，必须实测峰值并限制图片大小。
2. **上传**。复用 [HTTP 媒体接口](../sdks/go/transport/httpapi/media.go)。创建 `/api/im/media/uploads` 后持久化 uploadId、计划和分片结果。按计划 PUT 或经 parts 获取分片授权，完成后提交 complete。现有 UploadMedia 是一次调用，移动端需按步骤保存恢复点。创建响应丢失时不能假定相同 Idempotency-Key 会回放原响应，见[防重拦截器](../server/services/postdesk/src/main/java/com/cheeseocean/im/postdesk/interceptor/ApiIdempotencyInterceptor.java)。
3. **发送**。持久化 mediaId、固定附件描述和上传会话，转入可发送状态。使用 SendAttachment 携带短期 attachmentToken。[postdepot](../server/services/postdepot/src/main/java/com/cheeseocean/im/postdepot/service/MediaServiceImpl.java) 在原会话 COMPLETED、对象 AVAILABLE 且签名已配置时可重放 complete 获取新令牌。[postoffice](../server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatSendMessageHandler.java) 校验后剥离该属性。生产验证签名开关与拒绝失效令牌。若消息已尝试发送，先核对原 ID，禁止换 mediaId 沿用原发送身份。
4. **下载**。按 mediaId 和变体获取短期下载授权，授权失效重新申请。持久引用不保存签名 URL。按账号隔离缩略图与原图，撤回时清理预览和无引用副本，禁止淘汰仍在发送的文件。

**存储与诊断**。iOS 凭据使用 Keychain，Android 通过 Keystore 保护密钥。账号库、WAL 和附件启用系统文件保护并排除备份。迁移按版本执行，失败保留原库停止写入。只记录匿名关联号、构建版本、队列长度、最老待确认时长、恢复耗时、错误码和溢出次数，排除正文、真实账号、令牌和签名 URL。

## 8. 工程验证与发布

### 8.1 首个技术验证

先在 macOS 固定 Go、x/mobile、Xcode 和 SQLite 驱动版本，构建真机及模拟器 XCFramework，并在 Android 构建 AAR。验证 Swift Package 和 Gradle 最小宿主可加载同一版绑定。保留一份可复现的构建清单与产物校验值。

最小宿主仅实现登录、收发一条文本、查看最近 50 条、离线重启、强退和重新登录。使用真实网关与测试账号，分别测量空壳和接入 Core 后的包体积、冷启动、峰值内存、空闲 CPU、后台能耗。连续打开与关闭 100 次，观察引擎实例、回调和文件描述符是否回到基线。

出现可复现崩溃、会话泄漏或交互超预算时，分别测试空绑定、带 SQLite 的本地宿主和联网宿主。只有在定位到具体模块且修复后仍无法达标时，才评估保留 Swift 接口与契约测试、替换受阻实现。

### 8.2 必须通过的故障用例

| 编号 | 注入条件 | 预期结果 |
|---|---|---|
| R01 | 发送事务提交前失败 | 不发包，输入内容保留 |
| R02 | 本地事务完成后、发包前杀进程 | 重启可发现待发消息，恢复后列表只有一行 |
| R03 | 服务端提交后丢 ACK，随后又有 300 条消息 | 旧记录仍能按 ID 核对，服务端只存在一条有效提交 |
| R04 | 收到受理 ACK 后异步拒收 | UI 结束等待并显示失败，已提交消息不被迟到拒收覆盖 |
| R05 | 接收事务失败，或提交后未发 ACK 即退出 | 前者不回执，后者按原 operationID 重放 |
| R06 | 先撤回，后收到原消息及重复历史页 | 不复活正文，预览正确，游标可继续推进 |
| R07 | 从 A 切到 B 后收到 A 的回调和推送 | B 页面、角标、数据库和媒体目录无 A 的数据 |
| R08 | 队列溢出、后台挂起且推送未到 | 回前台重查快照，补拉后与服务端可见历史一致 |
| R09 | 上翻历史时图片加载、键盘收起和新消息同时发生 | 保持首个可见消息位置，用户可主动返回最新 |
| R10 | 强退后切换 Wi-Fi 与蜂窝网络 | 旧凭证不重连，重新认证后才恢复 |
| R11 | 数据库迁移中断或设备空间不足 | 原库可恢复，游标不越过未提交数据，待发记录可追溯 |
| R12 | 16 与 17 字节请求号、重复点击、同 ID 改正文、101 个待核对 ID、拒收缓存丢失 | 超长请求不发包，同一意图只入队一次，不同正文拒绝复用，查询分 100+1，未知结果不自动改 ID |
| R13 | 飞行模式冷启，分别注入有效、过期、已退出身份，随后用错误账号认证 | 仅有效身份可打开对应缓存并排队，其他情形保持锁定，错误账号零发送 |
| R14 | 错误主机名、不受信证书、明文降级、签名 URL 跳转到未批准域名 | 网关认证帧与媒体凭据都不泄露，错误可诊断 |
| R15 | 同平台双机、A 换 B、离线解绑、令牌轮换后旧失效回执、桌面在线、拒绝通知 | 符合已确认的设备策略，不误删新绑定，通知无正文或任意属性，缺少通知也能发现末条 |
| R16 | 单聊历史补拉、群聊、通知、自回显、错误 deviceId、发送 ACK 后断网 | 前四种零送达 ACK，设备不匹配不推进，未确认项按原操作号重放 |
| R17 | 104–105 补拉失败后收到 106，退群返回已完成空页，重新入群，超级群无会话视图 | 不漏可见缺口，不重复追拉无权区间，不显示越权缓存，能从水位发现会话 |
| R18 | 读到 50 时 51 到达，另端上报旧水位，撤回超过 20 页，随后删会话并来新消息 | 51 保持未读，水位不回退，撤回可跨轮续拉，会话重现且旧正文不复活 |
| R19 | 分片中断、complete 响应丢失、附件令牌过期、图片发送后丢 ACK | 恢复进度或受控重传，优先取回原对象授权，最终只有一条可见图片，无跨账号访问 |
| R20 | GOAWAY、网络切换、回前台并发，桥接队列满时取消并关闭 | 只有一个重连任务，每个等待者只完成一次，旧代际无写入和回调 |

### 8.3 建议性能预算

以下为初始工程目标，没有实测结果。使用最低支持档与主流档 iPhone 各一台、Release 构建，记录机型、系统、温度和网络条件。比较同一数据集的冷启动与热启动，报告 P50、P95 和异常样本。

| 负载 | 指标与初始目标 |
|---|---|
| 1 万会话、100 万条本地消息、热点会话 10 万条 | 50 条消息本地分页 P95 ≤ 50 ms，至少 200 次随机取页，另报桥接与首帧耗时 |
| 已登录、本地有缓存、飞行模式 | 启动到可操作会话首屏 P95 ≤ 1.5 s，至少 30 次冷启动 |
| 图文混排连续滚动 60 秒 | 60 Hz 机型超过 33 ms 的帧占比低于 1%，上翻锚点静态误差 ≤ 2 pt |
| 每秒 100 条持续 60 秒，另测离线补拉 1 万条 | 排空后无重复展示、无可见消息遗漏，记录队列峰值及恢复耗时 |
| 连续进出会话 100 次和账号切换 20 次 | 无遗留旧会话订阅、连接与数据库句柄，内存无持续线性增长 |

### 8.4 交付顺序

| 阶段 | 交付物 | 放行条件 |
|---|---|---|
| P0 技术验证 | 最小宿主、双端绑定、SQLite、凭据和网络样本 | 真机完成本地打开、文本收发、杀进程重开与关闭。验证 R13、R14。确定离线访问期限、推送设备策略与签发负责人 |
| P1 消息可靠性 | Outbox、事件桥、同步与 Swift SDK | R01–R08、R10–R12、R16–R18、R20 通过。R07 的厂商推送部分在 P2 真机复验。共享 SDK 变更覆盖 CheeseBox 和 CheeseDesk |
| P2 iOS 产品 | 导航、聊天、联系人、图片、通知、无障碍 | R07、R09、R15、R19 真机通过。记录性能报告。通知登记与解绑未闭合时仅限无推送内部验证 |
| P3 内部发布 | TestFlight、脱敏诊断、迁移与回退演练 | 全部首版用例有证据，升级保留历史和待发项，旧版本无法读新库时阻止降级写入 |
| P4 Android | Kotlin SDK、Compose、渠道推送 | 复用消息样本与故障用例，按机型单独验证内存、后台恢复和厂商渠道 |

**首个 PR** 只提交最小宿主、绑定构建清单和故障样本。分别记录源码 SHA、工具链与机型、执行步骤、失败样本和日志位置。单测、真机、真实网关与厂商回执分开记账。首版性能目标与 R01–R20 均待移动端实测。

## 9. 复核入口

基线离线回归使用 Go 1.26.0（darwin/arm64）。在 `sdks/go` 执行 `CHEESEIM_E2E=0 go test -count=1 -json ./...`，167 项通过，依赖真实服务的 TestDirectMessageLifecycle 跳过。在 `apps/CheeseDesk` 执行 `go test -count=1 -json ./internal/store`，6 项通过。服务端链路仅做源码核对。

- [Go 接收与送达策略](../sdks/go/engine/engine_test.go)、[溢出及超级群恢复](../sdks/go/engine/remediation_test.go)、[待发核对与控制游标](../sdks/go/engine/sync_remediation_test.go)、[覆盖区间测试](../sdks/go/sync/coverage_test.go)
- [客户端联调手册](CLIENT_RUNBOOK.md)、[CheeseDesk 存储与集成](../apps/CheeseDesk/arch.md)、[服务端媒体授权](../server/docs/architecture/MEDIA_STORAGE.md)
- [Apple · SwiftUI 与新设计](https://developer.apple.com/videos/play/wwdc2025/323/)、[Go · gomobile bind](https://pkg.go.dev/golang.org/x/mobile/cmd/gomobile)

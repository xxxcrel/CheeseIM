# 服务端错误码、客户端国际化与日志实施单

基线 `1.0.0 @ 7b94633b`。状态为方案已编写、实现待做。文中的新增编号、文件和验收断言均为实施目标。现行消息受理与恢复边界见[架构评估](ASSESSMENT.md)。

## 1. 交付边界

第一条端到端用例选用单聊发送。相同客户端在维护只读时保留可重试消息，在接收方拒收时停止自动重试。把响应文案替换为空串、英文或含“禁言”的无关中文，结果应始终一致。第二条用例覆盖同一撤回请求经 HTTP、TCP、WS 返回相同业务码。

- 业务事实由识别原因的服务裁决。公共数字码由 common-api 定义，客户端动作由 SDK 结合请求类型、认证阶段和幂等性决定。输出文案只供展示。
- 保留 INGRESS 受理 ACK、历史提交、设备接收和已读四个边界。ACK 后消费端拒绝不回写为同步发送失败，不新增通知、查询 RPC、队列、状态表或重试任务。
- 当前版本一次切换服务、SDK 与应用。保留现有公共枚举的数字和名称，删除重复的旧出口、文案判断和魔法值。没有双写、双解析或混部阶段。外部对接方必须在切换前获得新旧码表。
- 允许首版使用静态提示、无动态参数。保留 HTTP 成功体、分页、下载流、现有鉴权与关连接语义。协议沿用 [ProtoErrorResponse](../../common/common-api/src/main/proto/message_protocol.proto#L181) 的 code、message 和外层 request_id。字段增删另行评估。
- 不改变历史事务、消费位点、DLT 分类、媒体上传签名、设备路由或既有重试预算。第三方原始 HTTP 响应、用户输入、撤回原因、强退通知及 GOAWAY 各自保留协议语义。

## 2. 基线与需要删除的路径

| 位置 | 当前行为 | 替换点 |
| --- | --- | --- |
| [ErrorCode](../../common/common-api/src/main/java/com/cheeseocean/im/common/api/enums/ErrorCode.java) 与 BusinessException | 0 及 24 个非零值，desc 为中文，异常可带自定义消息 | 保留 ErrorCode 类名与严格 fromCode，增加默认动作和边界安全查找 |
| [MessageSendPipeline](../../common/common-core/src/main/java/com/cheeseocean/im/common/core/send/MessageSendPipeline.java#L477) | 维护、群发关闭、权限服务缺失、权限结果为空、拉黑与拒收共用 1004 | 拆分空值和拒收，删除无参错误选择的 rejectedResp(msg)，同步 sendResult、failureResult 与指标分类 |
| [MessageMutationServiceImpl](../../services/postmaster/src/main/java/com/cheeseocean/im/postmaster/mutation/MessageMutationServiceImpl.java#L132) | 撤回及同步返回字符串码，ConversationFacade 抛 IllegalStateException，ChatRevokeMessageHandler 压成 400 | 两个结果类型、两个入口同时保留数字码 |
| MediaServiceImpl.deniedGrant → MediaFacade | 批量授权单项可携带存储异常原文 | 按项映射安全码和提示，保留成功项 |
| [ApiExceptionHandler](../../services/postdesk/src/main/java/com/cheeseocean/im/postdesk/exception/ApiExceptionHandler.java#L33) | 按 URL 推断异常，校验、认证、运行时错误结构不同 | 在业务发生点分类，删除路径猜测及 getMessage 透传 |
| RedisFixedWindowRateLimiter、ApiIdempotencyInterceptor | 直接写 42900、40901 JSON，绕过 ControllerAdvice | 共用错误序列化函数，保留 Retry-After 和占用释放条件 |
| postoffice 的 Auth、Heartbeat、ChatSend、ChatRead、ChatDelivery、ChatTyping、ChatRevoke 与 AbstractGatewayChannelHandler | ServerEnvelope.error 混用 HTTP 数字及业务码 | 唯一网关映射入口，覆盖同步拒绝、异步异常和兜底 |
| [Go TCP](../../../sdks/go/transport/tcpim/client.go#L425)、[Go HTTP](../../../sdks/go/transport/httpapi/client.go#L457) | 普通回包与认证把二进制当字符串，HTTP 仅保留状态 | 解析错误载荷并保留 requestId，贯通到 engine 与应用 |
| [TS WS](../../../sdks/ts/src/protocol/wsClient.ts#L389)、[TS 发送](../../../sdks/ts/src/engine/syncEngine.ts#L1776)、[TS HTTP](../../../sdks/ts/src/protocol/httpClient.ts#L1094) | 认证依赖 401 和文案，发送依赖集合和正则，HTTP 忽略业务码 | 删除两处文案分支和手写集合，保留错误类型和业务码 |
| ops-center → CheeseOps | /ops-api/v1 由独立 Controller 提供，CheeseOps 直接 fetch | 单独适配管理端，复用公共码表，不扩大 postdesk Advice 扫描范围 |

## 3. 契约冻结表

### 3.1 唯一来源与恢复策略

`ErrorCode(code, desc, action)` 的枚举名同时是稳定英文标识和语言包键。desc 只用于中文开发说明。ErrorAction 按 code、desc、fromCode 实现，生成 SDK 的动作名。禁止按 ordinal 序列化。HTTP 状态、语言、日志级别留在各自边界。

| 动作及建议编号 | 允许操作 | 禁止操作 |
| --- | --- | --- |
| NONE 0 | 已确认成功 | 失败响应携带 0 |
| REJECT 1 | 结束本次自动重试，保留手动操作 | 将所有同会话消息标为失败 |
| BACKOFF 2 | 幂等读或有稳定幂等身份的写按原有退避和上限恢复，HTTP 尊重 Retry-After | 新建 clientMsgId、无限重试、重放未确认幂等的写 |
| REAUTHENTICATE 3 | 当前凭证失效时合并一次凭证恢复，失败转登录 | 登录密码错误循环刷新、普通命令触发强退 |
| RECONNECT 4 | 按连接状态机与 GOAWAY 提示重连 | 无条件清空本地凭证或绕过退避 |
| RESYNC 5 | 已明确同步游标无效时走既有同步入口，首版无对应码可不启用 | 清空历史或擅自回退水位 |
| UNKNOWN 6 | 保留未知数字与 requestId，提示用户核对结果 | 推断成功、强退或盲目重放 |

同一个业务码只给一个默认建议。SDK 缺少安全的恢复路径时停止自动操作并暴露错误。网络断开及确认超时属于结果未知，复用既有核对和幂等重放路径。既有 Dubbo 写调用 retries 配置不变。

### 3.2 现有码与 HTTP 映射

以下状态指对应业务失败作为整个 HTTP 请求结果时的状态。单项失败保留在批量结果。TCP、WS 只携带业务码。

| 业务码 | HTTP | 动作 | 使用条件 |
| --- | --- | --- | --- |
| 0 SUCCESS | 现有成功状态 | NONE | 保留既有成功体 |
| 1001 INVALID_PARAM | 400 | REJECT | 参数、绑定、类型、结构错误 |
| 1002 USER_NOT_FOUND、1101 GROUP_NOT_FOUND、1301 MEDIA_NOT_FOUND、1304 MEDIA_UPLOAD_SESSION_NOT_FOUND | 404 | REJECT | 仅用于允许披露存在性的资源 |
| 1003 TOKEN_INVALID | 401 | REAUTHENTICATE | 已持有的凭证失效 |
| 1004 MSG_SEND_FAILED | 403 | REJECT | 合并拉黑、全局拒收与会话拒收，对外不披露具体关系 |
| 1005 INTERNAL_ERROR | 500 | UNKNOWN | 未分类错误、矛盾结果、内部未知码 |
| 1006 RATE_LIMITED | 429 | BACKOFF | 限流、发送并发超限 |
| 1007 IDEMPOTENCY_CONFLICT | 409 | REJECT | 同一身份不同指纹 |
| 1008 MESSAGE_IN_PROGRESS | 409 | BACKOFF | 消息处理中，使用原身份 |
| 1009 AUTHENTICATION_FAILED | 401 | REJECT | 本次身份校验失败，认证入口等待用户处理 |
| 1010 USER_BANNED、1011 MSG_CONTENT_BLOCKED | 403 | REJECT | 封禁或内容策略拒绝 |
| 1102 GROUP_UNAVAILABLE | 409 | REJECT | 已解散或被封禁，区别于临时维护 |
| 1103 GROUP_NOT_MEMBER、1104 GROUP_MEMBER_MUTED、1105 GROUP_PERMISSION_DENIED、1201 CONVERSATION_ACCESS_DENIED、1302 MEDIA_ACCESS_DENIED | 403 | REJECT | 保留权限判定 |
| 1303 MEDIA_UNAVAILABLE | 409 | UNKNOWN | 媒体当前不可用，缺乏可重试依据 |
| 1305 MEDIA_UPLOAD_INVALID | 400 | REJECT | 媒体校验失败 |
| 1306 MEDIA_STORAGE_ERROR | 503 | BACKOFF | 保留公共媒体码，隐藏供应商和存储异常 |
| 1307 MEDIA_FILE_TOO_LARGE | 413 | REJECT | 文件大小超限 |

### 3.3 新增候选号与旧出口替换

实施前由契约维护人核对占用和所有调用方，冻结下表后生成清单。编号按业务领域划分，禁止把 HTTP 状态、SQLState、推送厂商码直接并入公共表。

| 新码 | HTTP / 动作 | 来源 |
| --- | --- | --- |
| 1012 ACCESS_DENIED | 403 / REJECT | 40300 等无更具体领域码的权限拒绝 |
| 1013 REQUEST_ALREADY_SUBMITTED | 409 / UNKNOWN | 40901 仅能确认幂等键存在，不能判定处理中、成功或内容冲突 |
| 1501 MESSAGE_REVOKE_WINDOW_EXPIRED | 409 / REJECT | REVOKE_WINDOW_EXPIRED |
| 1502 MESSAGE_NOT_FOUND | 404 / REJECT | MESSAGE_NOT_FOUND，需满足会话访问约束 |
| 1503 MESSAGE_REVOKE_FORBIDDEN | 403 / REJECT | REVOKE_FORBIDDEN |
| 1504 MESSAGE_MUTATION_CONFLICT | 409 / BACKOFF | MUTATION_RETRY，仅允许沿用已确认幂等的 opId |
| 1701 CONNECTION_NOT_AUTHENTICATED | 401 / RECONNECT | 未认证连接执行命令，重连后先完成认证 |
| 1702 FRAME_TOO_LARGE | 413 / REJECT | CHAT_SEND 帧超限 |
| 1703 NODE_DRAINING | 503 / RECONNECT | 认证期间节点排空 |
| 1901 SERVICE_MAINTENANCE | 503 / BACKOFF | 维护只读、群聊发送开关关闭 |
| 1902 SERVICE_UNAVAILABLE | 503 / BACKOFF | 权限服务缺失或返回空、已识别的暂时依赖故障 |

- INVALID_ARGUMENT、40001 的输入错误 → 1001。CONVERSATION_FORBIDDEN → 1201。CONVERSATION_MISMATCH 在已授权会话内对外与目标不存在一致，内部日志保留原因。无会话访问权先拒绝，禁止借错误码探测其他会话消息。
- 40100、40101、旧网关 401/403 按触发点分别归入凭证失效、认证失败、用户封禁、连接未认证或权限拒绝。40002 和 IllegalStateException 逐调用点分类，未知异常统一 1005。
- 42900 → 1006。NPE、RUNTIME_ERROR、UNKNOWN_ERROR 对外统一 1005。校验、绑定、类型错误统一 1001，字段原因使用 REQUIRED、TYPE_MISMATCH、OUT_OF_RANGE、INVALID 等稳定标识。
- 发送返回 null 或拒绝时 code=0 属于无效结果，禁止兜底到 1004。内部数字无法识别时使用 1005 并记录原码。客户端收到未知数字时保留原值，动作 UNKNOWN。

## 4. 分层实现与接口样例

### 内部调用

1. common-api 保留 BusinessException 和 getErrorCode。业务拒绝使用枚举构造，去掉依赖异常字符串的判断。提供方边界记录经过脱敏的内部原因，跨进程异常只传允许公开的业务分类，禁止携带底层 Throwable 链、SQL 或请求正文。消费端区分已识别的业务拒绝、RPC 超时和未识别包装。
2. postbook 的 GroupMembershipCommandServiceImpl 等继续以领域权限为准。AccessTokenSessionResolver 保留 USER_BANNED 等明确拒绝，不把所有异常改为凭证失效。验证 injvm 和远程 Dubbo。若远程包装丢码，先定位序列化配置与接口声明，仍不能保留时仅将受影响方法改为类型化领域结果，连同所有消费者交付。
3. SendMessageResp、MessageMutationResult、MessageMutationSyncResult、MediaDownloadGrantResult 使用类型化成功和拒绝工厂，失败只接受非零 ErrorCode，跨进程使用数字。逐项检查原 success、accepted、可空字段和调用方，清除内部展示字符串。批量媒体项由 HTTP 边界填充安全 message，权限检查失败不签发 URL。
4. 保留 BatchMessageProcessingException.originalIndex、历史冲突与完整性异常、PushOutcomeType、消费重试与位点控制。postman、postbox 不从客户端 ErrorAction 推断队列动作。OfflinePushServiceImpl.isInvalidTokenRejection 仍读取供应商文本，调整推送错误前用供应商结构化结果覆盖 token 失效与临时故障，避免翻译触发误删设备令牌。

### 协议出口

postdesk 在 Controller 边界维护 ApiErrorResponse、HttpErrorMapper。Advice、限流器与幂等拦截器共用序列化入口。保留原有状态、响应头与清理动作中有业务含义的部分。优先沿用请求上下文中的关联 ID，无 ID 时使用当前入口生成的关联值，限制长度和字符集。ops-center 使用自身 HTTP 适配器，禁止引用 postdesk DTO。管理端同步检查 FilterRuleService 的 ResponseStatusException、KafkaQueueLagService 的分组 error 和审计失败摘要，保留管理端状态及部分成功结果，清除异常原文。

```json
{"code":1001,"message":"Invalid request parameters.","requestId":"r-42","fieldErrors":[{"field":"groupId","code":"REQUIRED"}]}
```

fieldErrors 只用于校验错误，不包含 rejectedValue、异常信息或用户输入。字段名按公开 API 路径输出。批量媒体授权维持现有单项 errorCode/errorMessage 字段，成功项不受其他项失败影响。

postoffice 以 GatewayErrorMapper 接收 requestId 和 ErrorCode，在输出前填充安全默认提示。HandleResult 独立决定是否关闭连接。TCP 命令 90 的 payload 是 [ProtoErrorResponse 字节](../../services/postoffice/src/main/java/com/cheeseocean/im/postoffice/codec/TcpEnvelopeCodecSupport.java#L129)，requestId 位于帧头。WS 使用 ProtoServerEnvelope.error 和外层 request_id。协议解码前无法提取 ID 的错误不伪造客户端请求。更新 TCP_PROTOCOL.md 中的示例与错误表。

| 同一撤回超时限场景 | 预期 |
| --- | --- |
| postmaster | rejected(MESSAGE_REVOKE_WINDOW_EXPIRED)，保留原消息 |
| HTTP | 409，code=1501，message 使用安全默认值 |
| TCP / WS | code=1501，沿用请求 ID，正常业务拒绝不关闭连接 |
| SDK / App | REJECT，停止本次自动重试，显示本地化提示 |

### SDK、生成与语言包

- common-core 的 ErrorMessageResolver 从 `src/main/resources/i18n/errors.properties` 按枚举名取英文提示，固定基础资源，禁止取 JVM 默认语言。缺键构建失败，运行时回退到安全通用英文。服务端不接受客户端文案作为业务判定依据。
- 计划新增 `:common-api:exportErrorCatalog`，按数字排序导出 UTF-8 的 `contracts/errors/error-codes.json`，字段为 code、name、action。使用开发期生成器输出 Go、TS 常量和查询表，提交生成物。校验任务在临时目录重生成并逐文件比较，不能自动覆盖工作区。Go、TS 构建不启动 Java。公共码被重命名、移除、重用或修改动作时要求契约差异复核。
- Go 在 tcpim 的认证及普通命令共用解码函数，httpapi/client.go 与 media.go 的平台请求共用有界解析。IMError 保留 Code、Name、Action、Message、RequestID、HTTPStatus，通过 errors.As 提取，既有 sentinel 保持 errors.Is 语义。沿 client → engine → 事件与发送回调保留关联 ID。损坏帧、空错误体、非 JSON 代理错误进入协议或网络异常路径，禁止把原始字节作为文案。
- TS 扩展 HttpApiError 与 WsCommandError，保留 status 和请求关联。认证阶段仅根据码与当前状态判断重新认证、重连或明确拒绝。限流、节点排空或未知错误不得触发 onForceLogout。普通错误只结束相应 pending，清理计时器和索引。同步引擎按动作更新发送状态，保留原 clientMsgId。签名直传的存储响应独立处理。
- 共享语言源建议放在 `apps/shared/i18n/errors/{zh-CN,en-US}.json`。英文默认提示作为 en-US 初始来源，应用可优化措辞。Web、Desk 前端和 Ops 在打包时引入语言表，Box 将同源资源生成到自身 Go 包，沿用 internal/ui/locale.go。Desk 的 Go 到前端桥接必须保留数字码。Ops 的 src/api.ts 保留 HTTP 状态、关联 ID 和业务码。
- 展示顺序为当前语言 → en-US → 可信平台安全提示 → 本地通用错误。缺失键、未知码、断网、代理 HTML 均可展示。应用状态保留错误码，切换语言重新渲染。先检查已有失败消息模型能否保存错误码，历史只有纯文本时使用通用提示，不解析旧文案还原码值。新增持久字段另行评估。

### 日志与诊断

保持 CommonLoggers 模块分流。自有日志模板、事件名和技术诊断统一英文，JavaDoc、开发说明和设计文档保留中文。第三方异常原文不承诺语言一致。日志模板示例：

```java
log.warn("event=dependency_timeout service={} requestId={} errorCode={} durationMs={}",
        service, requestId, errorCode.getCode(), durationMs);
```

| 场景 | 记录点与级别 | 必要信息 |
| --- | --- | --- |
| 业务拒绝、校验失败、幂等重放 | 决策点 DEBUG，高频成功沿用指标 | event、errorCode、requestId、必要的字段名 |
| 认证、维护开关、生命周期 | 状态变化 INFO，异常突增限频 WARN | event、nodeId、结果、可用的关联标识 |
| 下游超时、重试中 | 调用边界 WARN，按既有能力采样 | event、依赖名、durationMs、实际重试决定 |
| 重试耗尽、历史不一致、未知异常 | 根因所属服务 ERROR，一处安全堆栈 | event、errorCode、异常类型、可用的 traceId 和业务标识 |

上下文字段统一小驼峰。请求标识只用于日志和追踪，禁止作为指标标签。异步回调显式携带必要标识，使用 MDC 时在退出路径恢复上下文。网关解析失败移除 data，校验日志移除 getValue 和完整 BindException，存储及供应商异常检查 URL、凭证和正文。禁止直接记录不可信 Throwable 文本。日志改名同步查找告警规则与观测文档，保留既有指标语义。

## 5. 执行单与交付顺序

负责人维护本表，开发按行独占写入，复核只检查本次差异与直接消费者。各卡完成时填写提交、证据路径和剩余阻塞。A–C 在同一发布单元集成，未完成 C 前不单独切换对外行为。每卡仅检查差异、生成物和剩余引用，集成后集中执行验证。

| 卡 / 状态 | 依赖 | 写入范围与交付 | 退出条件 |
| --- | --- | --- | --- |
| A 契约 / 已验证 | 无 | common-api 枚举、BusinessException、契约导出与公共测试；common-core 英文资源和解析器 | 现有码全覆盖，候选号无碰撞，未知值、空码、缺失翻译均有断言（`:common-api:exportErrorCatalog`、`:common-api:verifyErrorCatalog`、`:common-api:test`、`:common-core:test` 通过） |
| B 内部传递 / 已验证 | A | common-api 领域结果、MessageSendPipeline、postbook、postmaster、postdepot 及直接 Java 调用方；核查 postbox/postman | 维护、拒收、依赖缺失分开，撤回和批量授权不丢码，删除字符串结果工厂（9 模块单测及 compileJava 通过） |
| C1 协议出口 / 已验证 | B | postdesk、postoffice、ops-center、协议文档和跨语言测试样本 | 无手写失败 JSON、无原始异常透传，HTTP/TCP/WS 样本同码（postdesk 74、postoffice 120、ops-center 5 全通过，跨语言样本已落地 `contracts/errors/fixtures/`） |
| C2 SDK / 已验证 | A、C1 样本 | Go、TS 生成表、解码、重试和认证状态机、公开导出与测试 | 删除中文匹配和手工永久失败集合，两端消费同一批样本（Go 10 包全过，TS verify:errors/typecheck/27 tests/build 全过） |
| D 应用 / 已验证 | C2 | 共享语言资源、Web、Desk、Box、Ops 的响应适配和展示 | 四端中英文切换、未知码、离线失败显示通过，和 C 同版本交付（CheeseBox/Web/Ops/Desk frontend 与纯 Go 核心包全过；Desk Wails GUI 包受限当前无 `pkg-config` 环境待桌面环境补测） |
| E 日志 / 已验证 | C1 后交接相同文件 | 服务端按模块清理模板、日志参数与重复堆栈，更新规范与观测规则 | 敏感内容回归通过，无新增中文日志模板，告警可关联（142 处中文日志清零、`.getMessage()` 清零，752 个服务端单测及 T10 脱敏/MDC 测试全过） |
| F 集成验收 / 已验证（离线） | A–E | 测试、文档、生成物校验及本表证据 | 静态检查、生成物比对、服务端 10 模块、Go/TS SDK、四端离线测试与构建全通过；真实集群联调（T2–T6/T8–T11 真实 DB/Redis/Kafka/Dubbo）及 Desk Wails cgo 包受限于当前无外部中间件/`pkg-config` 环境未执行 |

## 6. 验收与回退

| 用例 | 注入或操作 | 必须观察到 |
| --- | --- | --- |
| T1 契约 | 重复编号、缺翻译、未知数字、失败携带 0、生成物被修改 | 重复和漂移阻断构建，未知码保留诊断且不自动重放 |
| T2 发送 | 维护只读、权限服务为空、对方拒收、群禁言 | 分别为 1901、1902、1004、1104。前两项只在幂等预算内恢复，后两项结束本次发送 |
| T3 重放 | 受理 ACK 丢失、同身份同指纹、不同指纹 | 原身份重试，历史唯一，冲突 1007，已受理不能当作已送达 |
| T4 撤回 | 超出时间窗口、无权限、并发写冲突、跨会话目标 | HTTP/TCP/WS 同因同码，拒绝不泄露其他会话信息，冲突不新建 opId |
| T5 HTTP | 校验失败、429、幂等键占用、媒体部分失败、Ops 权限拒绝 | 结构统一，Retry-After 保留，409 不盲重放，单项失败不影响其他授权 |
| T6 认证 | 有效凭证遇到排空、限流、过期、封禁及普通命令报错 | 区分重连、退避、重新认证与拒绝，无错误强退、刷新循环或计时器残留 |
| T7 跨语言 | Java 输出命令 90 字节、WS 二进制帧和 HTTP 样本，另测截断、未知码、无关中英文文案 | Go 和 TS 按各自支持的传输解码，关联 ID 一致，文字变化不影响动作 |
| T8 RPC | injvm 和独立 Dubbo 分别制造业务拒绝、超时、空结果及未知异常 | 正确区分拒绝与服务故障，未泄露内部信息，未新增同步 RPC、写重试或位点变化 |
| T9 国际化 | 四端切换中英文、缺键、无网络、未识别码 | 重新渲染无需重连，默认提示安全，状态机结果不变 |
| T10 日志 | 请求中放入测试标记，覆盖认证、校验、消息正文、签名 URL、嵌套异常和并发会话 | 响应与日志无测试敏感标记，关联 ID 不串请求，根因只记录一次 |
| T11 异步消费 | 历史冲突、瞬态失败、供应商 token 失效和临时错误 | 保留失败下标、位点与重放边界，只有明确失效的设备令牌按原策略处理 |

### 验证命令与证据

从仓库根目录分工程运行。以下为实现合并后的基线命令，新增生成校验任务在 A 卡落地时登记。单测使用 mock、嵌入式存储及固定字节样本。

```bash
git diff --check
(cd server && ./gradlew compileJava :common-api:test :common-core:test :postbook:test :postmaster:test :postdepot:test :postdesk:test :postoffice:test :postman:test :postbox:test :ops-center:test)
(cd sdks/go && go test ./...)
(cd sdks/ts && npm run typecheck && npm test && npm run build)
(cd apps/CheeseBox && go test ./...)
(cd apps/CheeseDesk && go test ./...)
(cd apps/CheeseDesk/frontend && npm run build)
(cd apps/CheeseWeb && npm test && npm run build)
(cd apps/CheeseOps && npm run build)
```

- 静态检查限于自有生产代码，扫描 ServerEnvelope.error 数字实参、字符串 rejected 工厂、异常原文写入响应、日志模板中文和 SDK 文案分支。排除生成代码、第三方协议码及 SQLState，命中项回到调用点核对。
- 分别记录静态检查、离线测试、真实 injvm、独立 Dubbo、Broker 与客户端联调。真实环境覆盖 T2–T6、T8–T11，使用隔离账号与会话，记录版本、命令、请求 ID、预期码、实际动作、脱敏日志位置及清理结果。
- 放行前更新受影响模块 ARCH.md、SDK 和应用说明、TCP_PROTOCOL.md、文档索引与架构评估。发布材料列出旧码到新码的行为差异。检查生成物、SDK 包、前端构建和服务端来自同一契约版本。
- 出现永久拒绝误重试、已受理消息重复可见、越权、误强退、敏感信息泄露、远程错误丢码或未验证的必要消费方时停止发布。回退同一交付单元的服务、SDK 与应用产物，保留既有消息身份、持久数据和消费位点。无数据库迁移。外部消费方无法同步切换时先解决发布范围，不开启临时双轨。

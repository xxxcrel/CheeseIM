# api-server/ARCH.md — HTTP 出入口事实快照

> Controller + Facade + Auth Principal，不下沉 Response 模型。

生产入口为 `ApiServerApplication`，加载 `application-api-server.yml`，HTTP 18079、management 19079。
它只扫描 `com.cheeseocean.im.apiserver`，编译期仅通过 non-transitive `common-core` 依赖幂等 port，`infra-state` 作为 `runtimeOnly` 经 `IdempotencyStoreAutoConfiguration` 自动装配最小 Redis 幂等 adapter，并设置 `cheeseim.state.auto-config-enabled=false`；禁止改回扫描
`com.cheeseocean.im.common` 或启用完整 state runtime，否则会把 session/conversation/seq 装入无状态 API。

`ApiServerConsumerConfiguration` 集中提供 12 种 common-api 契约的唯一 `ReferenceBean`，
Controller、Facade 和鉴权 resolver 全部构造器注入；引用显式 `check=false`，
含写操作的契约整体设置 `retries=0`，纯查询沿用全局 consumer timeout/retries。
引用标记 Primary，使 all-in-one 中 HTTP 入口也消费同一配置代理；injvm/远程选择由部署配置决定。
`ApiServerConsumerContextTest` 启动真实 consumer-only Spring/Dubbo MVC context，
检查依赖代理、引用唯一性、无 provider 和写重试配置；注册中心/预连接关闭，Redis IO 使用 mock。

## 1. Controller 总览

| Controller | 基路径 | 端点 |
| --- | --- | --- |
| `AuthController` | `/api/auth` | login / refresh / logout / kickoff device / kickoff-all |
| `WsTicketController` | `/api/im/ws-ticket` | 申请长连接 ticket |
| `UserController` | `/api/im/user` | settings GET/PUT |
| `FriendController` | `/api/im/friends` | list / requests(in/out) / send / accept / reject / cancel |
| `BlacklistController` | `/api/im/blacklist` | list / POST / DELETE |
| `ConversationController` | `/api/im/conversations` | list / all / batch / ids / ids/hash / sync/incremental / max-seqs / read-snapshots / not-notify / pinned / PUT / DELETE / sync/pull / read-seq / messages |
| `GroupController` | `/api/im/groups` | list（一次会话查询 + 一次 `queryMemberGroups` 批量 RPC，下游异常交由 `ApiExceptionHandler` 返回非 2xx 错误） |

## 2. Facade 编排

| Facade | 文件 | 说明 |
| --- | --- | --- |
| `FriendFacade` | | 友链编排 |
| `ConversationFacade` | `ConversationFacade.java` | 编排 ConversationService + ConversationSyncService + HistoryQueryService + UserInfoService（单聊对端昵称批量 `getUsersInfo` 查询，权限由 `business` 层统一过滤） |
| `UserFacade` | | 用户设置 |

## 3. 鉴权与 Principal

- `AccessTokenSessionResolver`（`auth/AccessTokenSessionResolver.java`）：解析 `Authorization: Bearer <token>`；启用 `cheeseim.api-server.local-auth.enabled=true` 时经 `LocalAccessTokenVerifier` 本地校验 HS256 签名并分单 key 直查 Redis `user_security`、`user_session` 与同设备撤销代际 `device_gen`（封禁/版本不一致/设备代际过期/会话注销直接拒绝，安全缓存冷缺失或 Redis 异常回退 Dubbo `sessionQueryService.getByAccessToken`）；未启用时走 Dubbo 校验
- `ApiAuthenticationInterceptor`（order `-100`）：覆盖 `/api/**`，除显式 `@PublicApi` 外要求有效 session，并把 principal 缓存在 request attribute
- `RedisFixedWindowRateLimiter`：共享固定窗口 Lua 计数、独立 fail-open 熔断器、429 响应输出与 `sha256Hex` 工具；由 `ApiRateLimitFilter`（IP 维度）与 `ApiUserRateLimitInterceptor`（用户维度）各自持独立实例复用
- `ApiUserRateLimitInterceptor`（order `-90`）：位于鉴权之后，复用 `SessionPrincipal` 按 `rate:api:user:{userId}:{bucket}` 执行固定窗口限流（默认 120 请求/60 秒）
- `CurrentPrincipalArgumentResolver`：解析 `SessionPrincipal` 参数
- `ApiExceptionHandler`：统一异常处理
- `ApiRateLimitFilter`：`/api/**` 边缘固定窗口限流，未认证请求默认每来源 120 请求/60 秒，携带 `Bearer` 请求默认放宽至 1200 请求/60 秒（`CHEESEIM_API_RATE_LIMIT_AUTH_IP_REQUESTS_PER_WINDOW`，避免 CGNAT 出口同 IP 互相误伤）；Redis 不可用时短熔断 fail-open。
- 限流来源默认只取 socket peer；只有受控代理会覆盖转发头时才设置
  `CHEESEIM_API_RATE_LIMIT_TRUSTED_PROXY_HOPS`。
- `ApiIdempotencyInterceptor`：携带 `Idempotency-Key` 的、声明 `SessionPrincipal` 的 POST/PUT/DELETE 以 `userId + method + path + key 指纹` 做跨副本 SETNX 占位，重复请求返回 409；若下游抛出未捕获异常或响应状态 `>= 500`，在 `afterCompletion` 主动释放占位 key 以允许客户端立即重试；默认 TTL 300 秒，可通过 `CHEESEIM_API_IDEMPOTENCY_ENABLED`、`CHEESEIM_API_IDEMPOTENCY_TTL_SECONDS` 覆盖。当前不缓存首次响应。
- 当前只有 `/api/auth/login`、`/api/auth/refresh` 标记为 `@PublicApi`；新增公开端点必须显式标注并单独安全评审
- logout、kickoff device、kickoff-all 的目标 user/session 从当前 principal 推导；兼容请求中的 ID 只用于所有权比对，不能作为授权主体

## 4. 不变量

- **HTTP Request/Response 只在本模块**，下层 Service 返回领域对象或基础结果（根 AGENTS 第 5 条）
- Controller 不调 Mongo Repository（违反分层）
- Controller 不做业务逻辑，业务逻辑在 Facade → Dubbo Service
- `/api/**` 采用默认拒绝；禁止以“Controller 恰好声明了 `SessionPrincipal`”作为接口是否鉴权的开关
- 应用限流是边缘防护后的第二道保护；不能替代 LB/Ingress 的连接、带宽、body 大小和 DDoS 限制

## 5. 已知缺陷

| 缺陷 | 位置 | 说明 |
| --- | --- | --- |
| 幂等不缓存首次响应 | 全模块 | 当前重复 `Idempotency-Key` 返回 409；如客户端需要断线重试时重放原响应，需扩展为状态/响应缓存协议 |
| 账户签发端待接入 | `AuthController.login` | 服务端已强制可信 identity assertion；生产账户域仍需实现签发/交换流程 |

## 6. 改动评估 checklist

- [ ] 加新端点：Controller 不下沉 Response，Facade 不下沉 Document
- [ ] 改鉴权逻辑需同步 postoffice WS/TCP ticket 校验
- [ ] 新业务接口应声明 `SessionPrincipal` 以直接使用当前主体；即使遗漏参数，统一拦截器也必须默认鉴权
- [ ] 新增 `@PublicApi` 必须确认该端点确实不依赖 access token，禁止为绕过接入问题临时标注

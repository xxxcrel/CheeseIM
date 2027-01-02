# postdesk/ARCH.md — 前台柜台（HTTP 出入口）事实快照

> Controller + Facade + Auth Principal，不下沉 Response 模型。核心机制设计见 [docs/DESIGN.md](docs/DESIGN.md)。

生产入口为 `PostDesk`，加载 `application-postdesk.yml`，HTTP 18079、management 19079。
它只扫描 `com.cheeseocean.im.postdesk`，编译期仅通过 non-transitive `common-core` 依赖认证与幂等 port，`infra-state` 作为 `runtimeOnly` 经 `IdempotencyStoreAutoConfiguration` 与 `ImTokenAuthAutoConfiguration` 自动装配最小 Redis 幂等与撤销态 adapter，并设置 `cheeseim.state.auto-config-enabled=false`；禁止改回扫描
`com.cheeseocean.im.common` 或启用完整 state runtime，否则会把 conversation/seq 等完整状态运行时装入无状态 API。

`ConsumerConfiguration` 集中提供 common-api 契约的唯一 `ReferenceBean`（含 `UserSecurityService`、`GroupMembershipCommandService`、`MessageSender`、`KickoffCommandService` 等），
Controller、Facade 和鉴权 resolver 全部构造器注入；引用显式 `check=false`，
全部契约统一设置 `retries=0`（防止重连风暴下超时 3x 放大打满 Tomcat 线程），高扇出只读契约额外配置 `actives=100` 并发上限。
引用标记 Primary，使 standalone 中 HTTP 入口也消费同一配置代理；injvm/远程选择由部署配置决定。
`PostDeskConsumerContextTest` 启动真实 consumer-only Spring/Dubbo MVC context，
检查依赖代理、引用唯一性、无 provider 和写重试配置；注册中心/预连接关闭，Redis IO 使用 mock。

## 1. Controller 总览

| Controller | 基路径 | 端点 |
| --- | --- | --- |
| `AuthController` | `/api/auth` | 用户自助 logout / kickoff device / kickoff-all |
| `ServerAdminController` | `/api/server` | S2S 代签 Token、同步用户、封禁/解封/踢线、建群/成员变更/解散群、服务端代发消息 |
| `UserController` | `/api/im/user` | settings GET/PUT |
| `FriendController` | `/api/im/friends` | list / requests(in/out) / send / accept / reject / cancel |
| `BlacklistController` | `/api/im/blacklist` | list / POST / DELETE |
| `ConversationController` | `/api/im/conversations` | list / all / batch / ids / ids/hash / sync/incremental / max-seqs / read-snapshots / not-notify / pinned / PUT / DELETE / sync/pull / read-seq / messages |
| `GroupController` | `/api/im/groups` | list（一次会话查询 + 一次 `queryMemberGroups` 批量 RPC，下游异常交由 `ApiExceptionHandler` 返回非 2xx 错误） |
| `BotController` | `/api/im/bots` | 用户自助托管个人 Agent Bot（list / create / update / rotate-token / delete，基于 `UserInfoService` + `ImTokenService` + 在线路由，无新增存储表） |

## 2. Facade 编排

| Facade | 文件 | 说明 |
| --- | --- | --- |
| `FriendFacade` | | 友链编排 |
| `GroupFacade` | `GroupFacade.java` | 群生命周期编排；建群、邀请、审批加入统一委托 `GroupMembershipCommandService` 单次 RPC，由 `postbook` 在群成员本地事务内维护普通群会话视图，不再执行跨 RPC 二段建会话 |
| `ConversationFacade` / `ConversationDisplayEnricher` | `ConversationFacade.java`<br>`ConversationDisplayEnricher.java` | `ConversationFacade` 编排 `ConversationService` + `ConversationSyncService` + `MessageHistoryQueryService`（`postmaster` 提供）；`ConversationDisplayEnricher` 负责群/单聊/通知展示元信息、预览文案与时间戳批量丰富（单聊对端昵称经 `UserInfoService.getUsersInfo` 批量查询） |
| `UserFacade` | | 用户设置 |
| `BotFacade` | `BotFacade.java` | 用户自助个人 Agent Bot 归属隔离（`bot_<ownerHash>_<rand>` + `User.ex`）、单账号上限 10 个、在线态查询、凭证轮换与吊销封禁 |

`ServerAdminController` 建群接口同样只调用 `GroupMembershipCommandService.createGroup`（不再注入或调用 `ConversationService`），防止 `SUPER_GROUP` 建群误触发全员会话视图写入。

## 3. 鉴权与 Principal

- `AccessTokenSessionResolver`（`auth/AccessTokenSessionResolver.java`）：解析 `Authorization: Bearer <token>`，经 `ImTokenAuthenticator` 本地执行 HS256 验签（支持 `secret` / `previousSecret` 双密钥平滑轮换）并单次查询 Redis `TokenRevocationStore`（`cheese_im:auth:rev:{<userId>}`）检查封禁、全端/设备水位与单 `jti` 吊销，零认证 RPC
- `ServerApiAuthInterceptor`（`auth/ServerApiAuthInterceptor.java`）：覆盖 `/api/server/**`，基于 `X-IM-Server-Secret`（支持双密钥轮换、常量时间比对、未配置密钥默认 fail-closed）与可选 `CHEESEIM_SERVER_API_ALLOWED_IPS` IP/CIDR 白名单隔离业务后端 S2S 管理面；与 C 端鉴权和 C 端限流链完全分离
- `ApiAuthenticationInterceptor`（order `-100`）：覆盖 `/api/**`（排除 `/api/server/**`），除显式 `@PublicApi` 外要求有效 IM Token，并把 principal 缓存在 request attribute
- `RedisFixedWindowRateLimiter`：共享固定窗口 Lua 计数、独立 fail-open 熔断器、429 响应输出与 `sha256Hex` 工具；由 `ApiRateLimitFilter`（IP 维度）与 `ApiUserRateLimitInterceptor`（用户维度）各自持独立实例复用
- `ApiUserRateLimitInterceptor`（order `-90`）：位于鉴权之后，复用 `SessionPrincipal` 按 `rate:api:user:{userId}:{bucket}` 执行固定窗口限流（默认 120 请求/60 秒）
- `CurrentPrincipalArgumentResolver`：解析 `SessionPrincipal` 参数
- `ApiExceptionHandler` + `HttpErrorMapper`：统一 HTTP 错误出口，返回 `{code, message, requestId, fieldErrors?}`；参数校验、认证/授权、限流（`1006`）与幂等冲突（`1013`）共用同一序列化入口，不透传底层异常原文
- `ApiRateLimitFilter`：`/api/**`（排除 `/api/server/**` S2S 管理面）边缘固定窗口限流，未认证及伪造 `Bearer` 请求按匿名 IP 限额（120 请求/60 秒）拦截，仅通过本地 HS256 验签的 `Bearer` 请求享受共享出口 IP 配额（单机默认 1,200、集群默认 60,000 请求/60 秒，避免 CGNAT 出口互相误伤）；Redis 不可用时短熔断 fail-open。
- 展示聚合与入参防护：`ConversationDisplayEnricher`、`FriendFacade`、`GroupController` 批量回填用户/群资料按 200 条/片分片调用 RPC；`listConversations` 强制 `limit <= 500`，`/batch` 强制 `<= 200`，`ServerAdminController` 批量接口均设硬上限。
- 限流来源默认只取 socket peer；只有受控代理会覆盖转发头时才设置
  `CHEESEIM_API_RATE_LIMIT_TRUSTED_PROXY_HOPS`。
- `ApiIdempotencyInterceptor`：携带 `Idempotency-Key` 的、声明 `SessionPrincipal` 的 POST/PUT/DELETE 以 `userId + method + path + key 指纹` 做跨副本 SETNX 占位，重复请求返回 409；若下游抛出未捕获异常或响应状态 `>= 500`，在 `afterCompletion` 主动释放占位 key 以允许客户端立即重试；默认 TTL 300 秒，可通过 `CHEESEIM_API_IDEMPOTENCY_ENABLED`、`CHEESEIM_API_IDEMPOTENCY_TTL_SECONDS` 覆盖。当前不缓存首次响应。
- `/api/server/**` 仅由 `ServerApiAuthInterceptor` 保护；C 端端点无公开登录入口，IM Token 由业务后端本地直签或调用 `/api/server/tokens` 代签
- logout、kickoff device、kickoff-all 的目标 user/session 从当前 principal 推导；兼容请求中的 ID 只用于所有权比对，不能作为授权主体

## 4. 不变量

- **HTTP Request/Response 只在本模块**，下层 Service 返回领域对象或基础结果（根 AGENTS 第 5 条）
- Controller 不直接调用存储 Repository（违反分层）
- Controller 不做业务逻辑，业务逻辑在 Facade → Dubbo Service
- `/api/**` 采用默认拒绝；禁止以“Controller 恰好声明了 `SessionPrincipal`”作为接口是否鉴权的开关
- 应用限流是边缘防护后的第二道保护；不能替代 LB/Ingress 的连接、带宽、body 大小和 DDoS 限制

## 5. 已知缺陷

| 缺陷 | 位置 | 说明 |
| --- | --- | --- |
| 幂等不缓存首次响应 | 全模块 | 当前重复 `Idempotency-Key` 返回 409；如客户端需要断线重试时重放原响应，需扩展为状态/响应缓存协议 |

## 6. 改动评估 checklist

- [ ] 加新端点：Controller 不下沉 Response，Facade 不下沉 Document
- [ ] 改 IM Token claims 或撤销语义需同步 `common-core` `ImTokenService` / `ImTokenAuthenticator` 与 `postoffice`
- [ ] 新业务接口应声明 `SessionPrincipal` 以直接使用当前主体；即使遗漏参数，统一拦截器也必须默认鉴权
- [ ] 新增 `/api/server/**` 管理接口必须保持 fail-closed 鉴权与幂等语义

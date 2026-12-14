# api-server 核心逻辑设计

> 模块概览与契约边界见 [../ARCH.md](../ARCH.md)。

---

## 一、双通道鉴权与安全边界

`api-server` 是唯一面向公网与业务后端的 HTTP 入口，严格隔离两条流量通道：

1. **C 端无状态鉴权（`/api/im/**`、`/api/conversations/**` 等）**：
   - `AccessTokenSessionResolver` 委托 `ImTokenAuthenticator` 本地执行 HS256 验签（支持 `CHEESEIM_TOKEN_SECRET` + `CHEESEIM_TOKEN_PREVIOUS_SECRET` 双密钥平滑轮换），零认证 Dubbo RPC；
   - 验签通过后单次 Redis `HMGET cheese_im:auth:rev:{userId}` 读取 2–4 个固定字段（`banned`、`all_before`、`dev:<deviceId>`、`jti:<jti>`）校验撤销态；`ImTokenProperties.getEffectiveRevocationTtlSeconds()` 保证撤销键 TTL 始终 `>= maxTtlSeconds + clockSkew`（默认 7 天），杜绝已注销/被踢 Token 提前复活。
2. **S2S 管理面隔离（`/api/server/**`）**：
   - 由 `ServerApiAuthInterceptor` 使用独立 `CHEESEIM_SERVER_API_SECRET` 与可选 IP 白名单鉴权，独立承接业务后端发消息、用户同步、封禁踢线与建群操作；
   - 在 `ApiRateLimitFilter.shouldNotFilter` 中与 C 端匿名 IP 限流桶完全隔离。

---

## 二、两级限流防绕过设计

```mermaid
flowchart LR
    Req["HTTP Request"] --> F1["ApiRateLimitFilter (IP 维度)"]
    F1 -->|"本地 HS256 验签通过"| High["已认证共享出口 IP 额度\n(cluster 60,000 / 60s)"]
    F1 -->|"无头 / 伪造 Bearer"| Low["匿名 IP 额度\n(120 / 60s)"]
    High --> Auth["ApiAuthenticationInterceptor\n验签 + Redis 撤销态校验"]
    Auth --> F2["ApiUserRateLimitInterceptor\n单用户维度限流 (120 / 60s)"]
    F2 --> Ctrl["Controller / Facade"]
```

- **阻止伪造 `Bearer` 绕过**：`ApiRateLimitFilter.hasVerifiedBearerToken` 在决定是否套用高额度共享出口（CGNAT/企业 NAT）配额前，先通过纯本地 `ImTokenService.parseAndVerify` 校验签名与有效期；任何伪造的 `Authorization: Bearer xxx` 均按匿名 IP 限额拦截，防止攻击者 500 倍绕过边缘限流。
- **可信代理跳数**：集群模式默认 `trusted-proxy-hops=1`，按从右往左第 N 跳解析 `X-Forwarded-For`，忽略客户端伪造的前置转发头。
- **故障可用性**：`RedisFixedWindowRateLimiter` 在 Redis 不可用时执行短窗口 fail-open 熔断并记录指标，避免限流中间件故障直接导致全站 HTTP 不可用。

---

## 三、展示聚合防放大与 Dubbo 隔离

- **展示拼装剥离与分片批查**：`ConversationDisplayEnricher`、`FriendFacade`、`GroupController` 统一将对端昵称、群名称等展示字段按 **200 条/片** 分片调用 `getUsersInfo` / `queryMemberGroups`，避免数千好友或大会话列表单次塞爆 DB 与 Dubbo 8MB 帧上限；资料查询异常降级返回原 ID，不阻断主列表渲染。
- **入参硬上限防护**：
  - `ConversationFacade.listConversations` 强制 `limit <= 500`；`/batch` 强制 `conversationIds.size() <= 200`；
  - `ServerAdminController` 强制 `syncUsers <= 500`、`createGroup` 初始成员 `<= 2,000`、`add/removeGroupMembers <= 500`。
- **全量禁重试与并发隔离**：`ApiServerConsumerConfiguration` 对全部 13 个 Dubbo 引用显式配置 `retries = 0`，并对高扇出只读契约（`MessageHistoryQueryService`、`GroupMembershipQueryService`、`ConversationControlEventQueryService`）配置 `actives = 100`，防止重连风暴下超时 3x 自动重试打满 Tomcat 200 线程池。

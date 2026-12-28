# server/AGENTS.md — Java 服务端开发约束

> 改 CheeseIM Java 服务端必读。
> 改动前先读：根 `AGENTS.md` → 本文件 → 对应模块 `ARCH.md`（事实快照）→ 必要时跳源码。

## 0. 入门 3 步

1. 读根 `AGENTS.md` 的「架构心智模型」。
2. 读 `server/docs/architecture/ASSESSMENT.md` 的「阻断性问题」与「演进路线」。
3. 改某模块前先读该模块的 `ARCH.md`（如 `postmaster/ARCH.md`），不要凭手册凭旧记忆改源码。

## 1. 模块矩阵

```
server/
├── common/
│   ├── common-api        跨模块契约：领域模型 + Protobuf + 事件 + 枚举
│   ├── common-core       共享 port/model + CacheStore + 无状态会话序号计算器 + 节点身份 + 无状态发送管线 + 网关直连推流客户端（不依赖 Mongo/Kafka/Redis adapter）
│   └── ops-api           ops-agent 与 ops-center 之间的内网管理 wire DTO
├── infra/
│   ├── infra-queue       队列运行时：Kafka/Chronicle adapter + listener 装配 + DLT 实现
│   ├── infra-state       状态运行时：Redis adapter + Cache/State 装配
│   ├── storage-jdbc      关系型存储共享内核：jOOQ DDL 代码生成与 DSL + `SqlDialect` SPI + 通用 JDBC 实现 + 共享 TCK
│   ├── storage-postgres  PostgreSQL 主存储适配器：PostgresSqlDialect + pgjdbc + 自动装配
│   ├── storage-mysql     MySQL 8.0+ 扩展方言适配器：MysqlSqlDialect + mysql-connector-j + 自动装配
│   ├── storage-mongo     MongoDB 扩展双域适配器：业务仓储 + 分块消息历史 + 事务装配
│   ├── object-storage-local 本地对象存储适配器（开发/契约测试）
│   ├── object-storage-s3 S3 兼容对象存储适配器（MinIO / OSS / S3 / R2）
│   ├── ops-agent         业务节点内嵌运维代理（管理端口 /ops/**、临时日志调级与 Consul liveness 目录静态注册）
│   └── config            application-*.yml 配置集合
├── services/
│   ├── postdesk          前台柜台：HTTP 出入口（C 端 REST + `/api/server/**` S2S 管理面 + Facade 编排）
│   ├── postbook          名录账簿：用户/安全状态/好友/黑名单/群/会话/同步点业务域（CacheStore）
│   ├── postdepot         包裹仓：媒体对象生命周期、预签名直传直下、会话访问鉴权、缩略图异步加工与孤儿清理
│   ├── postoffice        邮局大厅：TCP/WS 网关 + 本地 IM Token 验签 + 本地发送接入 + 在线路由 + 心跳 + 踢下线
│   ├── postbox           信箱：独立离线推送服务（OFFLINE_PUSH 消费 + 推送租约状态机 + 日配额 + 五厂商 SDK）
│   ├── postmaster        邮局局长：seq 分配 + 历史块读写归口 + S2S/通知发送导出 + delivery/group-fanout
│   └── postman           邮递员：纯内网在线投递服务（DELIVERY 消费 + 直连推流 + 在线控制通知补偿 + OFFLINE_PUSH 生产）
└── runtime/
    ├── bootstrap-all     all-in-one 单 JVM 联调入口（推荐）
    ├── ops-cli           DLT 等独立运维命令，不开放业务端口
    └── ops-center        内网运维管理中心单实例控制面（127.0.0.1:18090 / management 19090）
```

Gradle 逻辑项目名仍保持扁平（如 `:postoffice`、`:bootstrap-all`），在 `server/settings.gradle` 中通过 `projectDir` 映射到上述 4 层目录。

### 1.1 模块职责事实（与早期 rules 偏差点已修正）

| 模块 | 职责 | 不要做的事 |
| --- | --- | --- |
| `postdesk` | 前台柜台：独立 HTTP 入口（C 端 `/api/im/**` + S2S `/api/server/**`）+ Controller + Facade + 本地 IM Token 认证 | Controller 不调存储 Repository；Response 模型不下沉；不扫描 common-core 全量实现 |
| `postbook` | 名录账簿：业务域（用户/安全状态/好友/黑名单/群/会话/同步点）；历史在 postmaster，连接在 postoffice | 不持有消息历史、不操作连接 |
| `postdepot` | 包裹仓：媒体对象生命周期、上传会话、预签名直传直下、会话鉴权、缩略图异步加工与孤儿清理 | 不代理生产大文件字节流、不直接 import 具体对象存储 SDK |
| `postoffice` | 网关接入 + 本地发送接入（`MessageSendPipeline`）+ 在线路由 + 连接管理 + 踢下线 | 不做消息存储、不做 seq 分配、不引入 DB 依赖 |
| `postbox` | 独立离线推送（信箱）服务：`OFFLINE_PUSH` 消费 + 推送租约状态机 + 日配额 + 5 厂商 SDK | 不处理在线直推、不持有消息历史、不引入 DB 依赖 |
| `postmaster` | 邮局局长：历史事务内 seq 分配（`MessageHistoryRepository.commitBatch`）+ 历史读写归口 + `MessageSender` 导出 + delivery/fanout 编排 | 不接客户端、不做最终在线投递 |
| `postman` | 纯内网在线投递执行（`GatewayPushServer` 直连推流）+ 在线控制通知补偿 + `OFFLINE_PUSH` 发布 | 不分配 seq、不写历史、不直连外部厂商 SDK |
| `common-api` | 领域模型（`domain/`）+ Protobuf（`proto/` + 生成 `protocol/`）+ 事件（`event/`）+ 枚举 + DTO | **不写业务逻辑**、**不依赖存储框架类型** |
| `common-core` | Repository/store port + 队列 port/model + `CacheStore` + 无状态 `ConversationSeqAllocator` + 无状态发送管线 + `OfflinePushEventFactory` + 网关直连推流客户端 | 不依赖任何具体存储/队列/状态驱动实现 |
| `infra-queue` | Kafka/Chronicle adapter、listener runtime、topic 校验（4 主 + 4 DLT）与 Kafka DLT 实现 | 不放业务 listener；不被 feature 源码直接 import |
| `infra-state` | Redis 状态、typed cache、幂等 inbox 与自动装配 | 不放业务编排；不引入本地嵌入式状态回退 |
| `storage-jdbc` | 关系型共享内核（基于 `distro/postgres/` DDL 生成的 jOOQ 类型安全表模型、`SqlDialect` SPI、历史事务定序与全量业务仓储实现、保留期清理调度、事务执行器、数据源复用与 TCK） | 不引入具体驱动；不引入 `spring-boot-starter-jdbc` / `spring-boot-starter-jooq`；不向业务层泄漏 `org.jooq.*` |
| `storage-postgres` | **PostgreSQL 主实现**：方言、历史/业务 DDL（`distro/postgres/`）、驱动与 `@ConditionalOnStorageEngine(POSTGRES)` 自动装配 | 不复制公共 JDBC 业务逻辑 |
| `storage-mysql` | MySQL 8.0+ 扩展方言、DDL（`distro/mysql/`）、驱动与 `@ConditionalOnStorageEngine(MYSQL)` 自动装配 | 不复制公共 JDBC 业务逻辑 |
| `storage-mongo` | MongoDB 扩展双域适配器（`BusinessMongoAutoConfiguration` / `HistoryMongoAutoConfiguration`，受 `enabled-domains` 门控） | 不放领域服务或历史业务规则；不向 feature 暴露 Document/BSON/MongoTemplate |
| `config` | `application-*.yml` + `base/*.yml` + `shared/*.yml` + `modules/*.yml` + `profiles/cluster.yml` | 不写 Java 代码 |
| `bootstrap-all` | 单 JVM 拉起全部模块，Dubbo injvm + Chronicle | 不与 kafka/远程 Dubbo 混用 |
| `ops-cli` | Kafka DLT 摘要查询、受控单条 redrive 与持久化审计 | 不开放业务 HTTP/Dubbo；不输出 payload；不做无界批量重放 |

### 1.2 依赖矩阵

以下为生产 Gradle 模块依赖（省略各服务的 config 配置依赖和测试依赖），不表示 RPC 调用关系；
全部 7 个服务模块与 `ops-cli` 对 `:infra-*` / `:storage-*` / `:object-storage-*` 均为 `runtimeOnly` 装配，编译期仅依赖 `common-api` / `common-core` port（由 `verifyModuleDependencyGraphBoundary` 硬校验）。

```
bootstrap-all → common-api, common-core, postdesk, postbook, postdepot, postoffice, postbox, postmaster, postman（基础设施经传递 runtimeOnly 装配）
ops-cli       → compile: common-api, common-core | runtimeOnly: infra-queue, storage-mongo, storage-postgres, storage-mysql
ops-center    → compile: common-api, common-core, ops-api | runtimeOnly: infra-queue, storage-postgres
ops-agent     → common-api, common-core, ops-api（被 7 个服务与 bootstrap-all 以 runtimeOnly 装配）
ops-api       → common-api
postdesk      → compile: common-api, common-core | runtimeOnly: infra-state（IdempotencyStore + ImTokenAuthAutoConfiguration）
postbook      → compile: common-api, common-core | runtimeOnly: infra-queue, infra-state, storage-mongo, storage-postgres, storage-mysql
postdepot     → compile: common-api, common-core | runtimeOnly: infra-state, object-storage-s3, object-storage-local, storage-mongo, storage-postgres, storage-mysql
postoffice    → compile: common-api, common-core | runtimeOnly: infra-queue, infra-state
postbox       → compile: common-api, common-core | runtimeOnly: infra-queue, infra-state, storage-mongo, storage-postgres, storage-mysql
postmaster    → compile: common-api, common-core | runtimeOnly: infra-queue, infra-state, storage-mongo, storage-postgres, storage-mysql
postman       → compile: common-api, common-core | runtimeOnly: infra-queue, infra-state, storage-mongo, storage-postgres, storage-mysql
infra-queue   → common-api, common-core
infra-state   → common-api, common-core
common-core   → common-api
storage-mongo    → common-api, common-core
storage-jdbc     → common-api, common-core
storage-postgres → common-api, common-core, storage-jdbc
storage-mysql    → common-api, common-core, storage-jdbc
object-storage-local → common-api, common-core
object-storage-s3    → common-api, common-core
common-api    → 无其它 Java 业务模块
```

RPC 调用与上述依赖分开：postdesk 经 common-api 契约调用 postbook/postdepot/postmaster/postoffice 等服务；
postmaster 经契约调用 postbook，postoffice 本地完成 IM Token 验签并经本地发送管线直写 INGRESS，仅按需经契约调用权限与控制服务。
all-in-one 将 provider 装配在同一 JVM，不能据此推导独立服务依赖了 provider 实现模块。

禁止反向依赖（业务模块 → common-api 之外的契约循环）。Gradle 实现层校验见根 `build.gradle`。

## 2. 命名规范

| 类型 | 后缀 / 模式 | 禁止 |
| --- | --- | --- |
| Service 接口 | `UserService` | `UserDubboService` / `UserRpcService` |
| Service 实现 | `UserServiceImpl`（`@DubboService` 或 `@Service`） | `UserDubboServiceImpl` |
| Repository | `UserRepository`（接口）+ `JdbcUserRepository` / 扩展实现 | `UserDao` |
| DTO | `UserDTO` | `UserVO` 直接当 Service 返回 |
| Request/Response | `CreateUserRequest` / `UserResponse` | `CreateUserReq` |
| 枚举 | `UserStatusEnum`（含 `code`/`desc`/`fromCode`） | `UserStatus` 直接散值 |
| Mongo Document | `UserDoc` 或 `UserDocument` | `UserEntity` |
| 转换器 | `UserConverter`（`toDomain` / `toDocument`） | 在 Service 内联转换 |
| 异常 | `BusinessException` | raw `RuntimeException` 上抛 |
| 方法名 | 动词开头，语义清晰 | `doIt` / `process` / `handle` / `test` |

## 3. 枚举规范

- 业务状态/类型/来源/开关**必须枚举**，禁止散落 `public static final String/Integer`。
- 持久化、wire、跨进程及业务状态枚举的每个值含稳定 `code` + `desc`，并提供 `fromCode` 反查。
- 仅用于 HTTP 展示或节点本地生命周期、且没有按 code 序列化消费方的枚举可只含 `desc`；必须在类注释明确“展示/本地枚举，不作为持久化或 wire code”，禁止后续调用 ordinal 充当编码。
- ≥1B 使用频次的内/外部码统一用 `int code`（如 `ChatType.PRIVATE(1)`），便于 Protobuf `int32` 编码。
- 枚举持久化优先存 `code`，便于跨语言可读。
- 枚举定义集中在 `common-api/enums/`，禁止业务模块新增枚举到自己的包。

## 4. 分层与依赖方向

```
postdesk Controller  ──HTTP──> Facade ──Dubbo──> postbook / postdepot / postmaster / postoffice Service
                                                          │
                                                          └──> common-core Repository 接口
                                                                   │
                                                                   ├──> storage-postgres ──> storage-jdbc（PostgreSQL 主实现）
                                                                   ├──> storage-mysql    ──> storage-jdbc（MySQL 扩展）
                                                                   ├──> storage-mongo                    （MongoDB 扩展）
                                                                   ├──> infra-state Redis adapter
                                                                   └──> common-core Cache / Queue / StateStore port
```

- **领域对象**（`common-api/business/domain/`）不得依赖 `org.jooq.*` / `org.springframework.jdbc.*` / `org.springframework.data.*`。
- **存储适配器隔离**：具体表/记录/文档类型与驱动 API 严禁跨出 `storage-*` 模块（由构建门禁强制校验）。
- 转换集中在 `Converter`，禁止 Service 层内联 `toDomain`/`toDocument`。
- HTTP Request/Response 只许在 `postdesk/.../controller/` 出现；下层返回领域对象或基础结果。

## 5. Dubbo 规范

- 接口在 `api` 模块（`postdesk` 自身接口或 `common-api`）；实现在 `impl` 包，标 `@DubboService`。
- **命名禁带** `Dubbo` / `Rpc`（接口、实现、注入对象三类都禁）。
- `<dubbo:reference>` 必须显式 `@DubboReference(check=false)`；timeout 默认 5000ms 由全局 consumer 配置统一提供。幂等查询可沿用全局 `retries=2`，写调用必须显式 `retries=0` 或提供幂等 key。Dubbo 3.2 的引用代理是框架注入例外，统一使用 private `@DubboReference` 字段；不要伪装成不生效的构造器参数。
- **幂等接口可重试，写接口必须 `retries=0`** 或显式幂等 key。
- common-api 是 Dubbo 契约唯一锚点；新增 Dubbo 接口需先评估对调用方的兼容影响。
- all-in-one 走 injvm，不开放固定 Dubbo 端口；分模块部署端口见 `server/infra/config/src/main/resources/application-*.yml`。

## 6. 持久层扩展规范

- 业务服务只面向 `common-core` Repository Port 与 `PersistenceTransactionExecutor` 编程，不依赖任何存储引擎实现；完整存储扩展架构见 `server/docs/architecture/STORAGE.md`。
- **PostgreSQL 主实现（`storage-jdbc` + `storage-postgres`）**：以 `distro/postgres/schema-{business,history}.sql` 为单一 DDL 真相源经 jOOQ `DDLDatabase` 生成表模型；普通实体表走 `JooqCrudSupport`，高频并发/水位/序列/控制事件走显式 jOOQ DSL（`GREATEST`、`FOR UPDATE SKIP LOCKED`、主键升序分块批写与 `40001/40P01` 有界重试）。
- **新增存储扩展**：关系型方言实现 `SqlDialect` SPI 并通过 `storage-jdbc` 共享 TCK；非关系型引擎实现 `common-core` 全量仓储与事务/探针 port。

## 7. 序列与状态机（重点）

- 会话 seq **必须**经无状态 `ConversationSeqAllocator`（`common-core/.../store/sequence/conversation/`）在历史存储本地事务内分配：
  - 由 `MessageHistoryRepository.commitBatch` 在同一历史事务内按会话升序锁定序列表行（关系库 `im_conversation_sequence` / Mongo `conversation_sequence`），核对身份并由 `ConversationSeqAllocator.assignBatchSeqs` 依据已提交上界批量分配，与消息历史、附件和带 `payloadFingerprint` 的幂等映射原子提交。
  - 允许事务回滚或确定性冲突导致未使用空号，严禁 seq 重复、回退或提前对外暴露未提交号。
- **禁止**用通用自增器 / `INCRBY`、独立 Redis 号段或业务库另开写入通道替代历史事务内定序。
- 会话 seq 只有这一条分配路径；禁止新增通用或本地序列分配器。

## 8. 队列与缓存

### 8.1 队列（`QueueAdapter`）

- 后端切换：`cheeseim.queue.type=chronicle`（默认，单机文件）→ `=kafka`（集群）。
- **Chronicle 仅 dev/单机**，禁止生产使用。
- 集群部署用 `profiles/cluster.yml` 通过环境变量启用 `cheeseim.queue.type=kafka` 与 `spring.kafka.bootstrap-servers`，默认 all-in-one 仍保持 Chronicle。
- Kafka 主 topic（`ingress` / `delivery` / `group-fanout` / `offlinepush`）及各自 `.DLT`（共 8 个 topic）
  由统一 topic 契约声明；cluster 强制校验，生产默认不授予应用 DDL 权限，由 migration 预创建。
  全局默认 12 分区，`profiles/cluster.yml` 默认按主题覆盖为 `ingress`/`group-fanout`/`offlinepush` 64 分区、`delivery` 128 分区（3 副本、minISR 2、retention 7 天），可通过 `KAFKA_*` 环境变量覆盖。
- 集群默认关闭 2PC 事务（`transactional-send=false`）走幂等 producer + `acks=all`，支持非阻塞 `sendAsync`；需强事务语义时可显式开启，`transaction-id-prefix` 必须包含节点唯一部分，多副本不得共用固定 prefix。
- Topic 命名集中在 `TopicNames`；INGRESS 按 `ConversationIdUtil.buildIngressPartitionKey` 路由，普通群 DELIVERY 按成员拆键。
- 消费者用 `@QueueListener`，批量消费 `batch=true` 优先。

### 8.2 缓存（`CacheStore` / `CacheRegion`）

- 业务缓存只可经 `CacheStore` 创建类型固定的 `CacheRegion`；底层统一 `StringRedisTemplate` + 显式 JSON 类型。
- **写操作**：先 DB 后缓存，缓存删除放在 `@Transactional` 的 `afterCommit`，保证不脏读。
- 默认只使用 Redis 远端缓存；具备明确一致性与有界容量边界的短 TTL 热点本地缓存统一复用 `common-core` `BoundedLocalCache`（禁止手写无界 `ConcurrentHashMap` 缓存）。
- `TokenRevocationStore`、`OnlineRouteService`、`LoginLeaseStore`、`ConversationStateStore`、`IdempotencyStore` 等原子状态仍使用专用 Store，不得套入通用缓存。

## 9. 配置矩阵（端口/中间件事实）

| 模块 | profile | 配置文件 | 暴露端口 | Dubbo 端口 |
| --- | --- | --- | --- | --- |
| all-in-one | `application-all.yml` | + `modules/*` | HTTP 18079 / WS 5147 / TCP 5148 / DirectPush 5149 | injvm |
| postdesk | `application-postdesk.yml` | `modules/postdesk.yml` | HTTP 18079 / management 19079 | consumer only |
| postbook | `application-postbook.yml` | `modules/postbook.yml` | HTTP 18085 / management 19085 | 20885 |
| postdepot | `application-postdepot.yml` | `modules/postdepot.yml` | HTTP 18086 / management 19086 | 20886 |
| postoffice | `application-postoffice.yml` | `modules/postoffice.yml` | WS 5147 / TCP 5148 / DirectPush 5149 / management 19080 | 20880 |
| postbox | `application-postbox.yml` | `modules/postbox.yml` | management 19082 | 20882 |
| postmaster | `application-postmaster.yml` | `modules/postmaster.yml` | management 19081 | 20881 |
| postman | `application-postman.yml` | `modules/postman.yml` | management 19083 | 20883 |
| ops-cli | `application-ops.yml` | 独立命令进程 | – | – |
| cluster overlay | `profiles/cluster.yml` | 与分模块 profile 叠加 | 沿用模块端口 | 沿用模块端口 |

中间件事实：
- `all-in-one`：Chronicle + injvm Dubbo；Redis 是状态存储、在线路由表、直连推流节点发现与投递去重的硬依赖。持久化以 PostgreSQL 为主实现（`CHEESEIM_STORAGE_TYPE=postgres`），可通过 `CHEESEIM_STORAGE_TYPE=mysql|mongo` 切换扩展存储适配器。
- 分模块 standalone 和 cluster 均关闭 Dubbo 配置中心，禁止将注册中心复用为配置中心。
- 分模块 standalone：Consul 注册与元数据上报 + Dubbo 远程；保留既有 `localhost:8500` 便捷默认，仅用于本地单机拆模块联调。
- 无状态 HS256 IM Token 密钥由 `CHEESEIM_TOKEN_SECRET`（至少 32 字节，支持 `CHEESEIM_TOKEN_PREVIOUS_SECRET` 平滑轮换）注入 `postdesk` 与 `postoffice`；S2S 管理面密钥 `CHEESEIM_SERVER_API_SECRET` 仅注入 `postdesk`；附件发送令牌密钥 `CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET` 注入 `postdepot` 与 `postoffice`。撤销态统一经 Redis `TokenRevocationStore`（`cheese_im:auth:rev:{<userId>}`）单次校验。
- 分模块 cluster：在模块 profile 外叠加 `cluster`，并按 Redis 形态追加 `redis-sentinel` 或 `redis-cluster`。`profiles/cluster.yml` 不提供 `localhost` 默认值，必须通过对应存储凭据（PostgreSQL 为 `CHEESEIM_STORAGE_TYPE=postgres` + `CHEESEIM_POSTGRES_URL`，扩展存储使用 `CHEESEIM_MYSQL_URL` 或 `MONGODB_URI`）以及 `KAFKA_BOOTSTRAP_SERVERS`、`CONSUL_SERVER_ADDR`、`REDIS_SENTINEL_*` 或 `REDIS_CLUSTER_*` 配置（可选 `CONSUL_GROUP`）；该 profile 默认 `CHEESEIM_QUEUE_TYPE=kafka`。非 Mongo 模式下 `StorageMongoAutoConfigurationFilter` 自动过滤全部 Spring Boot Mongo 自动配置。
- Redis Cluster profile 强制使用 database 0；Cluster 不支持 SELECT，命名空间隔离必须依赖 key 前缀/ACL。
- 全局多端策略通过 `CHEESEIM_POSTOFFICE_LOGIN_LEASE_ENFORCE` 启用。发布时必须先升级所有 postoffice
  并 drain 旧连接，再集中设为 true；混部期间禁止开启。
- GROUP_FANOUT 默认 Kafka retention 7 天，完成 job 默认保留 8 天；
  `CHEESEIM_DELIVERY_GROUP_FANOUT_COMPLETED_RETENTION_SECONDS` 必须始终大于实际 topic retention，
  Kafka 模式启动守卫会拒绝不满足该关系的配置。
- DLT 查询/redrive 只允许通过 `ops-cli`；查询不提交 offset，redrive 必须提供 operationId、checksum、
  operatorId 和 reason，并长期写入 `dlt_redrive_audit`。详见 `docs/DLT_RUNBOOK.md`。
- 七个独立生产进程显式拥有 Actuator/Prometheus，管理端口固定为 19079–19083、19085 与 19086，可由
  `CHEESEIM_*_MANAGEMENT_PORT` 覆盖。只暴露 health/info/prometheus；liveness 不包含中间件，
  readiness 包含 `redis` 及有状态模块的 `storage`（`postbook`/`postdepot`/`postmaster`/`postman` 按生效引擎探活存储层；`postdesk`/`postoffice`/`postbox` 无 DB 依赖不含 `storage` 探针）。管理端口必须只对 kubelet/Prometheus/运维网开放。
- 所有 `application-{module}.yml` 必须显式 import 带 `on-profile: cluster` 的
  `profiles/cluster.yml`；仅设置 `spring.profiles.active=cluster` 不会绕过自定义
  `spring.config.name` 自动找到该文件。
- 任何新的生产/集群配置不得写死 `localhost:27017` / `localhost:6379`，应走环境变量。

## 10. Protobuf 协议

- 协议源在 `server/common/common-api/src/main/proto/message_protocol.proto`。
- 改完必须 `./gradlew :common-api:generateProto` 重生成；不要手改 `protocol/` 目录下生成代码。
- 新字段用类型化 nested message，不要用 `int32` 套复杂结构。
- `CHAT_READ/CHAT_REVOKE/FORCE_LOGOUT` 均已有 typed payload；`CHAT_READ` 与 `CHAT_REVOKE` 均已收敛到核心服务，撤回历史必须 merge mutation overlay，禁止物理删除原消息块。已读/撤回通知已接通 control-event outbox、postman 补偿与客户端游标补齐；强制下线使用定向节点命令，不能混同为同一 outbox 链路。
- TCP/WS 当前均使用 typed Protobuf envelope，WS 为 Binary Frame；新代码禁止重新引入 JSON 客户端命令路径。

## 11. 测试

大重构遵循[根规范第 11 节](../AGENTS.md#11-ai-开发团队与架构管理)。各卡同步改实现与回归用例，整轮接线后由 Tester 合并执行本节命令和受影响门禁。小卡仅检查差异、符号引用和遗漏文件，不能标为行为已验证。

- `./gradlew compileJava`：编译校验。
- `./gradlew :{模块}:test`：单模块测试，禁止硬连真实数据库或 Redis。
- 存储契约测试使用 H2（PostgreSQL/MySQL 模式）或 Mockito mock（Mongo 扩展模块使用嵌入式 `mongo-java-server`）。
- 队列测试用 `ChronicleQueueAdapter` 的内存实现或 mock `QueueAdapter`。
- 单测覆盖：会话序号批量分配、ConversationIdUtil、策略引擎、Converter；这些是纯逻辑无 IO 的重点。

## 12. 代码风格补丁

- 缩进与对齐以 `server/.editorconfig` 为准：UTF-8、LF、4 空格缩进、8 空格续行缩进；禁止按 `(` 做非 4 倍数列对齐，禁止字段声明多空格水平对齐，禁止尾随空白与通配符 import（`import ...*`）。
- Spring Bean 一律构造器注入，禁止 `@Autowired` / `@Resource` / `@Inject` 字段注入；普通 Bean（无配置读取、可选依赖、`ObjectProvider` 或特殊初始化逻辑）统一使用 Lombok `@RequiredArgsConstructor` 配合 `private final` 字段，单构造器 Bean 省略 `@Autowired`；存在配置读取、可选依赖或特殊初始化的复杂 Bean 保留一个显式主构造器（禁止在生产代码中叠加仅供测试使用的便捷重载），多构造器 Bean 统一导入并在主注入构造器上标注 `@Autowired`（禁止全限定名 `@org.springframework.beans.factory.annotation.Autowired`）。`@DubboReference` 是 Dubbo 代理注入例外，按第 5 节统一处理。
- 可变数据载体（`*Doc`、`common-api` DTO/Event/Auth/Group、`postdesk` Request/Response、`*Properties` 及内部可变 POJO）统一使用 Lombok `@Data`（保留定制构造器、校验/归一化 setter 与脱敏 `toString`）；纯内部不可变值对象统一使用 `record`，多行组件列表按 `base + 8` 续行，空体使用换行 `{\n}`。
- `Optional<T>` 不作字段、不作入参，只作返回值。
- 公共方法参数校验优先 `jakarta.validation`，业务层补防御式。
- 业务与服务模块日志统一使用 `CommonLoggers.<MODULE>`（由 `infra/config/src/main/resources/logback-spring.xml` 按模块文件分流），禁止在 `src/main/java` 使用 `@Slf4j`；参数化日志，禁字符串拼接，不打印 token/password/手机号等敏感信息。
- `server/build.gradle` 的 `verifyCodeConventions` 在 `compileJava` 与 `check` 阶段自动校验上述硬约束。

## 13. 验证命令速查

```bash
cd server
./gradlew compileJava                                # 编译
./gradlew :common-api:generateProto                  # 协议改动后必跑
./gradlew :postdesk:test
./gradlew :postbook:test
./gradlew :postdepot:test
./gradlew :postoffice:test
./gradlew :postmaster:test
./gradlew :postbox:test
./gradlew :postman:test
./gradlew :bootstrap-all:bootRun                    # 联调拉起
```

## 14. 勘误记录

- 2026-09-06：依源码区分 Gradle 依赖与 Dubbo 调用；更正跨节点控制通知仍待接通的过时描述。

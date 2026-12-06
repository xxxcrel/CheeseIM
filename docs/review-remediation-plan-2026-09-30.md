# Review 修复任务与验收标准（2026-09-30）

> 本文件是本次源码审查修复工作的任务/验收账本；架构事实维护在 `server/docs/architecture/ASSESSMENT.md` 与各模块 `ARCH.md`。
> 任务稳定关联 R01–R25；虚实现和模块治理另列 V/M 编号，避免遗漏 review 表外的问题。

## 1. 完成定义

- **待处理**：尚未开始；**进行中**：正在实现或验证；**代码验收通过**：实现、相关回归、编译/边界检查通过，已记录证据。
- 环境验收独立登记：mock/内存测试不替代真实 broker、Redis Cluster、Mongo replica/sharding、厂商或长压结果。
- 每项代码验收必须有失败场景与成功场景；状态/并发问题必须控制故障位置或交错顺序，不能只断言 mock 调用或配置文件存在。
- 修改持久化身份、Redis key、cursor、TTL、公共模型时，须记录兼容/migration/回滚；公共协议字段变化另按 AGENTS 评估与生成。
- 不能用一项局部成功关闭另一条旁路；不能因接口返回成功就认为 DB、事件与恢复状态均成功。
- 本轮不自动提交或创建远程 issue，任务在此账本持续推进。

### 必须保持的设计不变量

- seq只走ConversationSeqAllocator；允许空洞、不允许重复/回退，重构不能另建INCRBY路径。
- 发送/ingress稳定身份、payload冲突检测、seq binding和owner/generation fencing不能被普通SETNX替代。
- broker受理、ChannelFuture写成功、设备送达和已读仍是不同状态；去重仅在正确终态提交。
- TCP/WS仍为唯一proto源的typed二进制协议；HTTP DTO不下沉，domain/port不依赖Mongo/BSON，构造器注入与四类架构门禁持续通过。
- 普通群worker写扩散、超级群读扩散以及成员epoch分页保留；路由仍按真实gatewayNode投递，旧connectionId/generation不能清理新连接。
- 可信assertion、refresh family重放检测及ticket原子消费保留；不打印token/密钥；cluster不回退本地状态。
- executor、节点队列、writer和重试保持有界；业务IO不新增到Netty EventLoop；指标不引入用户/会话高基数。

## 2. 修复队列与可执行验收条件

### A. 授权、装配与生命周期（当前批次）

| 任务 | 优先级/状态 | 代码验收：给定 → 操作 → 必须结果 | 环境验收 |
| --- | --- | --- | --- |
| R01 真实会话访问权限 | P0 / 代码验收通过 | 单聊参与者/第三者、个人通知本人/他人、群/群通知当前成员/非成员、空/非法 ID → 权限检查 → 仅合法归属允许；群仓储失败拒绝。仓内只有一个真实 provider，位于 business；历史、撤回增量、typing 等 consumer 使用同一契约，RPC失败不能复用旧 allow | 待验收：独立 postbox/postmaster 调用 business 的越权与成员退出场景 |
| R02 视图铸造与 sync 旁路 | P0 / 代码验收通过 | 用户提交他人会话、伪群、混合授权批次 → settings → 任何写入前拒绝，不能创建视图/偏好/日志；合法已有会话仅更新可选设置。预置历史伪视图或陈旧退出群视图 → IDs/detail/batch/maxSeq/readSnapshot/sync pull → 不返回内容、不调用历史/全局水位；合法参与者仍正常同步 | 待验收：HTTP 设置→sync/pull完整攻击链；代码测试已证明旧伪视图无需先清空 |
| R03 独立 API consumer 装配 | P1 / 代码验收通过 | 仅生产 ApiServerApplication + 无 provider 的 context → 启动 → 所有构造器契约存在唯一 Dubbo代理，不加载 provider；含写契约 retries=0，查询继承全局策略；Controller/Facade正常依赖同一代理 | 待验收：Nacos发现、远程RPC以及all-in-one injvm实际调用 |
| R04 所有命令 session 复核 | P1 / 代码验收通过 | 认证连接只发chat/read/revoke/typing/delivery、不发heartbeat → 租约到期 → 复核 invalid/RPC失败时不续租、不执行业务；租约内复用，跨命令并发到期单飞；heartbeat回归 | 待验收：kickoff丢失/Redis短断；租约内保留最长一个复核间隔窗口 |
| R19 认证晚返回不得复活 | P1 / 代码验收通过 | 阻塞AUTH RPC→断线移除→RPC成功返回 → 不写身份/索引/路由、不claim lease、不踢有效连接、不二次释放计数；旧对象与同ID新对象交错同样拒绝。合法认证和同身份重复AUTH仍幂等 | 待验收：多节点重连风暴与global lease fencing；本地锁不是分布式事务 |

### B. 消息身份、批次与历史

| 任务 | 优先级/状态 | 代码验收 | 环境验收/兼容约束 |
| --- | --- | --- | --- |
| R05 Kafka事务与可见性 | P0 / 代码验收通过（首批） | 无调用方事务的单条发送成功提交；ACK前不返回；commit失败不返回成功；批次任一失败中止。业务与DLT consumer强制read_committed | 真实broker检查abort不可见、提交故障与DLT；保留既有topic/key |
| R06 canonical批次分组 | P1 / 代码验收通过 | PRIVATE A→B + NOTIFICATION A→B、NOTIFICATION A→B + B→A、GROUP + 群通知混批 → 各条seq/历史/投递归属正确；调换首条顺序结果不变；重放复用seq；部分失败释放未完成组的租约 | 待验收：Kafka/Chronicle实际批次；保留queue key，旧错误归属数据另行审计 |
| R07 mapping身份一致 | P1 / 代码验收通过 | 同会话不同sender同clientMsgId→两条历史及mapping都可查询；同sender重放不重复且不覆盖不可变seq/sendTime；块先于mapping写入，partial bulk failure重试后block/mapping收敛 | Mongo副本/分片检验唯一性；存量无senderId文档按 `(conversationId, senderId, clientMsgId)` 复合索引兼容回查，含 `:` 的 senderId/clientMsgId 使用长度前缀 `v2:` 隔离 |
| R08 未读语义 | P1 / 代码验收通过 | seq空洞、双向混批、群多sender、重复/部分批重放、乱序read ACK、撤回与冷恢复→只按真实未读收件消息计数、不计自身/不计未读/已撤回消息、不重复、不负数；read水位单调且不用 `maxSeq - readSeq` 冒充精确值 | 待验收：真实 Redis/Mongo 故障与长压下冷恢复吞吐；`ConversationStateStore` 保留无 `exactUnread` 重载兼容，缺失未读键由 `countUnreadMessages` 精确回算并 CAS 回填 |
| R11 持久化/重放门槛 | P1 / 代码验收通过 | history发布先于用户状态与投递暴露；`HistoryEventListener` 区分解析失败与持久化失败；send-inbox过期后从Mongo恢复稳定 `serverMsgId` 并检测载荷冲突；ingress-inbox过期后从Mongo恢复稳定 `seq` 不重复分配 | 待验收：Kafka+Redis+Mongo故障窗口和DLT redrive；broker受理与历史最终落盘仍为异步边界，最长重放窗口与保留期需匹配 |
| R12 有界gap repair查询 | P1/P2 / 代码验收通过 | 极大seq区间、小limit、稀疏空洞、空页→`limit` 上限 200、单次最多扫描 16 块并多探测 1 块；`SeqRangePage` 返回真实 `coveredEndSeq`/`nextBeginSeq`/`completed`/`scannedBlocks`，空页仍单调推进且不提前置 `completed=true` | 待验收：真实Mongo `explain` 与读取量验证；HTTP/DTO 保持兼容，旧 `pullMessagesBySeqRange` 仍委托分页实现 |

### C. 推送、状态、事务和缓存

| 任务 | 优先级/状态 | 代码验收 | 环境验收/兼容约束 |
| --- | --- | --- | --- |
| R09 vendor attempt可恢复 | P1 / 代码验收通过 | 厂商retryable失败、executor拒绝/超时、claim后崩溃→租约恢复后可重试；成功不重复；最终失败明确进入终态/DLT；重新上线不误推 | 厂商sandbox与Redis故障；模糊发送结果不以无条件删去重处理 |
| R10 推送canonical身份 | P1 / 代码验收通过 | s:/g:/n:/ng:离线事件→event/request/编排/provider payload→身份与seq原样保留，群ID正确，无single_/group_null | 厂商payload与客户端点击补拉；旧payload兼容 |
| R13 安全缓存单调 | P1 / 代码验收通过 | 旧回源阻塞→ban/tokenVersion写入→旧回源完成，或写者逆序回填→不能覆盖新安全版本；故障不能延长旧授权 | Redis重启/主从切换与Mongo恢复；版本化专用Store，不能仅删缓存 |
| R14 设备所有凭证撤销 | P1 / 代码验收通过 | 同设备两次登录→kickoff device→所有旧access/session/refresh family拒绝；并发login/revoke有明确先后边界；其他设备不受影响 | Redis原子边界、generation/key migration及滚动升级 |
| R15 同步版本与窗口 | P1 / 代码验收通过 | 同owner并发append、晚提交、部分日志TTL过期、客户端版本超前/idHash不符→不漏变化；超可用窗口强制全量；版本不重复/回退 | replica transaction/并发验收；owner锚点迁移与保留epoch |
| R16 统一事务开关 | P1/P2 / 代码验收通过 | 单机关闭事务→所有业务路径不建立Mongo事务；cluster开启→多集合写任一失败全部回滚；不存在绕过开关的注解路径 | standalone与replica分别启动/写入；配置语义一致 |
| R17 提交后缓存补偿 | P1/P2 / 代码验收通过 | DB提交→第一个cache失效失败→其他区域仍失效，失败任务可重试且有指标；不假装回滚已提交业务，不重做非幂等写 | Redis短断后恢复、补偿backlog上界与重启恢复 |
| R18 已读事件补齐 | P1 / 代码验收通过 | hot read推进→version-log/outbox失败→相同ACK重试→水位不变仍补齐缺失事件，稳定eventId不重复；在线通知失败可通过outbox/cursor恢复 | Mongo/Redis故障、客户端多端增量补齐 |

### D. SDK、应用和网关压力边界

| 任务 | 优先级/状态 | 代码验收 | 环境验收/兼容约束 |
| --- | --- | --- | --- |
| R20 可靠事件不静默丢失 | P1 / 代码验收通过 | 两级事件队列灌满→message/ACK/revoke/disconnect/forceLogout→可靠交付或显式溢出并触发可证明收敛；末尾消息无后续seq也恢复；Close不死锁 | 慢消费与突发；typing可合并；SDK API兼容 |
| R21 连接代际隔离 | P1 / 代码验收通过 | 新连接安装→旧readLoop/heartbeat延迟退出→新done/conn不被关闭、旧disconnect不污染新会话；并发Connect/Close race通过 | 重连风暴、慢旧连接与TCP断连 |
| R22 同步覆盖区间 | P1 / 代码验收通过 | 空store+bootstrap max100→实时101→打开会话→历史仍catch-up；多页/部分repair/合法空洞→覆盖游标正确，未完成不提前推进 | catch-up下沉SDK，存储adapter注入；UI不阻塞Update做HTTP |
| R23 控制快照恢复 | P1 / 代码验收通过 | 控制事件先到→cursor保存→重启→消息后到→delivery/read/revoke效果恢复；快照写失败cursor不提前提交；本地历史真实导入 | 磁盘故障及旧格式migration、回滚/降级 |
| R24 TCP头部限界 | P1 / 代码验收通过（首批） | 仅非法magic/version/超大uint32头→即时拒绝、不读body；正常、截断、分片及认证/readLoop入口回归 | TCP服务端兼容联调；无wire变更 |
| R25 生命周期与响应背压 | P1/P2 / 代码验收通过 | Redis阻塞→channelInactive→EventLoop仍可处理其他连接；旧远端清理不删新路由；unwritable→命令响应不无限堆积；拒绝/关闭策略一致 | 慢读、断线风暴、Redis故障长压；记录线程阻塞/heap/backlog |

### E. 虚实现、旧代码与模块治理

| 任务 | 状态 | 验收条件 |
| --- | --- | --- |
| V01 群列表明确失败 | 代码验收通过（首批） | 首步失败及已累计一项后失败均非2xx；正常/真实空列表仍200，成功response shape不变 |
| V02 用户设置PUT | 代码验收通过 | 有效选项写领域/DB后GET可读，多副本缓存一致，非法选项拒绝；实现前明确未支持，不再返回204假成功 |
| V03 在线通知空钩子 | 代码验收通过 | 真发送并有接收方，或删空钩子/准确日志；不能仅凭日志宣称通知已发 |
| V04 推送统计双轨 | 代码验收通过 | 真实发送成功/失败落既有Micrometer；断开的累计“实时”统计和定时读取退役；标签低基数 |
| V05 options支持矩阵 | 代码验收通过 | 逐字段列实际执行方/语义/兼容；客户端不可误认为保留字段生效；公共字段不无评估删除 |
| V06 无引用清理 | 代码验收通过 | ChannelPolicy和私有转换已清理；其余FriendRealtimeNotifier/ConnectionManager/Puller/EventKind候选逐一证实调用边界再处理，公共API保留兼容或给迁移 |
| M01 业务内部职责收敛 | 代码验收通过 | conversation settings/access/sync/control明确所有权，不新增跨服务调用；service不暴露持久化模型 |
| M02 adapter与图级门禁 | 代码验收通过 | feature通过port访问驱动；迁移例外逐项归属；Gradle依赖图/源码门禁捕获反向依赖，all-in-one/standalone均可装配 |
| M03 包名机械迁移 | 代码验收通过 | package所有权与模块一致；集合/ID/key/协议/事务不变，独立机械diff和全编译 |
| M04 SDK与UI唯一状态源 | 代码验收通过 | SDK拥有通用同步、应用拥有UI；消息只由明确存储入口写入和恢复，重启/多页/实时交错通过 |
| M05 长压/chaos | 单机集群验收通过（多机 1M 容量待测） | 真实 8 服务 + Mongo 8.0.20 分片 + Redis 7.4.12 Cluster + Kafka 4.2.0 + Consul 2.1.1 完成跨节点投递/互踢、分片 explain、k6 压测与 4 项 Chaos 演练；单机 8 核稳态基线 60 VU/30 msg/s 全通过，多机 1M 容量待独立硬件验证 |

## 3. 执行顺序与依赖

1. 当前批次：R01→R02；R03、R04/R19可按独立模块并行。
2. 消息正确性：R06→R07/R11；R08需与R18及客户端水位语义一起验收。
3. 安全状态与同步：R13/R14、R15/R16/R17、R18。
4. 推送与客户端恢复：R09/R10，R21→R20，R12→R22→R23/M04。
5. 模块/遗留收敛与真实环境：V/M任务及R25；已通过代码任务继续保留环境验收状态。

## 4. 验收证据与文件登记

首批代码证据承接review第7节：R05真实KafkaTemplate+MockProducer/commit失败/consumer配置回归，R24 reader+net.Pipe，V01真实HTTP异常advice。
本次通过代码验收的证据：

| 任务 | 回归证据 | 范围 |
| --- | --- | --- |
| R01 | `ConversationPermissionServiceImplTest`（16项）、`HistoryQueryAuthorizationTest`（2项） | 真实领域规则 + mock成员事实；provider曾allow后故障不再读历史 |
| R02 | `ConversationAuthorizationTest`（11项）、`ConversationControllerTest.deniedSettingsShouldReturnForbiddenWithStableCodeInsteadOfSuccess` | 真实ConversationService与Sync组合，预置伪视图/缓存、全量/增量读取、矛盾type/target归一化、混合owner批次预检；HTTP403稳定码 |
| R03 | `ApiServerConsumerContextTest` | 生产Application、真实Spring/Dubbo MVC consumer-only context，13个唯一代理，8个含写契约retries=0，5个查询继承retries=2/timeout5000 |
| R04/R19 | `CommandSessionValidationTest`（17项）、`ConnectionBindServiceTest`（11项） | 真实guard/manager，确定性单飞及AUTH/断线交错；远端route/lease为mock |
| R06 | `IngressCanonicalBatchTest`（20项） | 真实Protobuf/JSON及内存inbox状态机；三类混批、语义交错、绑定/发布/完成失败与重放 |
| R07 | `MongoMessageHistoryRepositoryTest`（5项） | 同会话不同sender与含 `:` ID隔离、block先于mapping写入与block失败不落幽灵mapping、`$setOnInsert` 不可变语义、E11000并发收敛与冲突抛错、旧无senderId文档按发送者作用域回查 |
| R08 | `RocksDbConversationStateStoreTest`（5项）、`RedisConversationStateStoreTest`（7项）、`MongoMessageHistoryRepositoryTest`、`IngressDurabilityAndUnreadTest`、`ReadStateServiceImplTest`（9项）、`ReadSeqPersistenceWriterTest`（5项）、`ConversationSyncServiceImplTest`（9项） | seq感知去重与部分批重放、冷缓存不伪造与CAS回填、并发部分已读失效与精确历史重算、排除自身/不计未读/撤回与seq空洞、撤回失效接收方热未读缓存、部分已读不清零Mongo未读快照 |
| R11 | `MessageSenderImplTest`（4项）、`IngressDurabilityAndUnreadTest`（6项） | send-inbox过期后从Mongo恢复稳定 `serverMsgId` 及检测载荷冲突；HISTORY发布先于用户状态与投递；ingress-inbox过期后按 `serverMsgId` 恢复持久化 `seq` 不二次分配；`HistoryEventListener` 区分解析错误与持久化失败 |
| R12 | `HistoryQueryGapRepairTest`（3项）、`MongoMessageHistoryRepositoryTest`（2项）、`ConversationSyncServiceImplTest` | 极大seq区间稀疏空块按16块预算多页收敛且不漏消息、`limit` 上限200截断、多探测1块判断 `hasMoreBlocks`、`findRecentBlocks` 统计非空槽位、空页保持 `completed=false` 与真实 `coveredEndSeq` |
| R13 | `UserSecurityRepositoryMonotonicTest`（4项）、`RocksDbUserSecurityStateStoreTest`、`RedisUserSecurityStateStoreTest` | 真实 RocksDB 单调 Store + Redis 单 key Lua；慢回源阻塞、写者逆序、写失败兜底删缓存并抛错、读故障回源 Mongo 与双重故障 fail-closed |
| R14 | `DeviceSessionRevocationConcurrencyTest`（4项）、`RocksDbSessionStateStoreTest`、`LocalAccessTokenVerifierTest`、`AuthRedisKeysTest` | 真实 RocksDB 会话/refresh family + JWT 链路；同设备双登录全凭证撤销、他设备隔离、并发 login/revoke 代际边界、存量无代际会话兼容、api-server 本地代际拦截与同槽 hash tag |
| R09 | `OfflinePushRecoveryTest`（9项）、`RedisPushStateStoreTest`（4项） | 真实 listener/编排/executor + 确定性时钟与租约状态机 + Redis 单 key Lua；厂商 retryable 失败重试、executor 拒绝/排队超时中止与恢复、厂商调用中超时模糊结果保留去重与晚成功收敛、claim 后崩溃租约恢复与 ownerToken 围栏、重试耗尽/永久拒绝进终态与 DLT、用户重上线与 ONLINE_CONFIRMED 抑制 |
| R10 | `CanonicalPushPayloadTest`（3项） | `s:/g:/n:/ng:` 及 PRIVATE+notification 事件经 Factory → Protobuf → `MessagePushServiceImpl` → `OfflinePushServiceImpl` → 全部 5 家 provider（APNs/FCM/Huawei/Xiaomi/JPush）payload 构造，验证规范 `conversationId`/`seq`/`groupId` 原样保留、无 `single_`/`group_null` 与内部属性泄漏 |
| R15 | `ConversationSyncAndTransactionTest`（5项）、`ConversationVersionLogRepositoryImplTest`（3项） | 独立 cursor 锚点（含全量 TTL 过期）、部分 TTL 过期强制全量、同 owner 并发 append 唯一确定 `_id` 与 `DuplicateKeyException` 安全初始化、晚提交空洞（宽限期内截断安全水位与超宽限期全量回退）、客户端超前/负版本与最新态 `idHash` 不符强制全量 |
| R16 | `CommonMongoPersistenceConfigurationTest`（4项）、`ConversationSyncAndTransactionTest`（1项）、Gradle `verifyBusinessStorageArchitectureBoundary` | 单机/all-in-one 关闭事务时不创建 `MongoTransactionManager` 与 Mongo session；cluster 开启事务时创建 `TransactionTemplate` 并经 `PersistenceTransactionExecutor` 执行多集合原子写与回滚；业务模块移除 `spring-tx` 与 `@Transactional` 并由源码门禁拦截 |
| R17 | `PostCommitCacheInvalidatorTest`（4项）、`ConversationSyncAndTransactionTest`（2项） | DB 提交后首区域 cache 失效失败不阻断其余区域失效且不向上抛错；失败 `(region, key)` 合并入有界指数退避重试队列、恢复后清空并上报 Micrometer 指标；达重试上限进入耗尽终态 |
| R18 | `ReadStateServiceImplTest`（7项）、`ConversationControlEventRepositoryImplTest`（1项） | hot read 推进后 version-log/outbox 失败时同水位 ACK 重试补齐缺失记录且不递增版本/不重复 outbox；并发 `DuplicateKeyException` 读取胜出记录；已 `DELIVERED` 跳过在线投递；在线投递失败保持 `PENDING` 供调度器与 `/control-events` 游标恢复 |
| R20 | `sdks/go/transport/tcpim/lifecycle_reliability_test.go`、`sdks/go/client/client_test.go`、`sdks/go/engine/remediation_test.go`、`apps/CheeseBox/internal/ui/root_model_test.go` | 三级有界可靠事件泵（`tcpim`/`client`/`engine`）：队列灌满不静默丢失，`typing` 合并，粘滞 `forceLogout`/`disconnect`/`overflow` 必达，显式溢出触发 `GetConversationMaxSeqs` + `CatchUpRange` 恢复含无后续 seq 的末尾消息，`Close()`/`Logout()` 不死锁 |
| R21 | `sdks/go/transport/tcpim/lifecycle_reliability_test.go` | `connSession` 连接代际隔离：新连接安装后旧 `readLoop`/`heartbeatLoop` 延迟退出不关闭新 `done`/`conn`、不发射陈旧 `disconnect`，并发 `Connect`/`Close` 通过 `-race` |
| R22 | `sdks/go/sync/coverage_test.go`、`sdks/go/engine/remediation_test.go`、`apps/CheeseBox/internal/sync/syncer_test.go`、`apps/CheeseBox/internal/ui/root_model_test.go` | 覆盖区间算法与 `imsync.CatchUpRange` 下沉 SDK：空库 + bootstrap `maxSeq=100` + live `101` 打开会话补齐 `1..100`，多页/合法 seq 空洞/部分失败不提前推进覆盖区间；CheeseBox `Update()` 零同步 HTTP，缺口补拉异步走 `tea.Cmd` |
| R23 | `sdks/go/engine/remediation_test.go`、`apps/CheeseDesk/internal/store/sqlite_store_test.go`、`apps/CheeseBox/internal/store/persisted_store_test.go`、`apps/CheeseBox/internal/ui/root_model_test.go` | 控制快照（delivery/read/revoke）与 `controlCursor` 原子提交、跨重启与删除会话后对晚到消息生效；写入/触发器失败不推进游标不污染内存；启动真实导入本地历史与覆盖区间；SQLite v0→v2 与 JSON v0/v1→v2 迁移及损坏文件显式报错 |
| R25 | `GatewayLifecycleAndBackpressureTest`（4项）、`RedisOnlineRouteServiceTest`、`TcpServerHandlerTest`、`WsServerHandlerTest`、`HeartbeatFastPathTest` | Redis 阻塞下 `channelInactive` 在 EventLoop 仅执行无阻塞本地摘除且清理池满载仍释放连接槽；旧连接延迟清理经 `connectionId` + `session` 反向索引 Lua 围栏不误删新路由；TCP/WS 命令响应与在线投递统一采用 `OutboundBackpressureHandler` + 不可写关闭/失败策略 |
| V02 | `UserServiceImplTest`（3项）、`UserControllerTest`（2项新增） | `PUT /api/users/me/settings` 校验 `ReceiveOption` 枚举并经 `UserInfoService.updateReceiveOptions` 持久化至 `UserRepository.updateFields`，同步失效 `userInfo` 与 `userReceiveOpt` 缓存，非法值/缺参返回 400 |
| V03 | `NotificationSenderTest`、`FriendRealtimeNotifierTest` | 认证空在线钩子已移除；修复 `NotificationSender.buildMessage` 透传 `attributes` 及 `FriendRealtimeNotifier` 写入 `attributes["notificationType"]`，对齐网关 TCP 通知路由与 Go SDK `EventRoster` |
| V04 | `ImMetricsTest`、`OfflinePushServiceImplTest`（含 `SimpleMeterRegistry` 验证） | 断开的内存推送统计与定时统计已退役，清理测试配置残留 `statistics:` 块；厂商发送（`success`/`retryable`/`terminal`/`ambiguous`/`error`）与前哨路径（`suppressed`/`no_provider`/`rejected`/`timeout`）统一写入低基数 Micrometer 指标 |
| V05 | `MessageOptions` Javadoc、`docs/PROTOCOL.md`、`TCP_PROTOCOL.md`、`postmaster/ARCH.md` | 对齐 8 字段支持矩阵：5 项已执行（`needHistory`/`needUnreadCount`/`needOnlinePush`/`needOfflinePush`/`notification`）、3 项保留兼容（`needConversation`/`senderSync`/`needLastMessage`），明确网关剥离客户端 `CHAT_SEND` `options`；不改 proto 字段与 wire 编码 |
| V06 | 全量 Java 16 模块 + Go SDK / CheeseBox / CheeseDesk 构建与 `-race` 测试 | 清理零引用内部方法与冗余声明（`ConnectionManager` 2参 `kickConnectionById`/`getMultiLoginStrategy`、`MessagePushServiceImpl` 死重载、`FriendRelationEvent` 冗余导入），CheeseBox `Puller` 统一别名为 `imsync.RangePuller`，CheeseDesk `runtime.go` 接入 `engine.EventResyncRequired` 刷新会话与花名册快照；保留全部公开 SDK/API 类型兼容 |
| M01 | `ConversationServiceImplTest`、`ConversationAuthorizationTest`、`ConversationSyncAndTransactionTest`、`ConversationControlEventPublisherTest`、`ReadStateServiceImplTest`、`DeliveryStateServiceImplTest` | `ConversationServiceImpl` 拆分为 `ConversationViewCache`、`ConversationVersionSyncCoordinator`、`ConversationSettingsMutationService` 三个包级协作者并保持零 `@Transactional`；`ReadStateServiceImpl` 与 `DeliveryStateServiceImpl` 共用 `ConversationControlEventPublisher` |
| M02 | `StateAutoConfigurationTest`、`ApiServerConsumerContextTest`、`RedisOnlineRouteServiceTest`、Gradle `verifyModuleDependencyGraphBoundary` / `verifyStateArchitectureBoundary` | 路由与登录 lease 端口迁入 `common-core`、Redis 实现收归 `infra-state`；新增 `IdempotencyStoreAutoConfiguration` 清零 `api-server` 白名单例外；7 个服务模块与 `ops-cli` 对 `:infra-*`/`:storage-*` 全量收敛为 `runtimeOnly` 并由 Gradle 依赖图门禁锁死 |
| M03 | 全量 16 模块 `./gradlew check --no-daemon`、`CommonMongoPersistenceConfigurationTest`、Gradle `verifyPackageOwnershipBoundary` | `infra-state`（`com.cheeseocean.im.infra.state.*`）与 `storage-business`（`com.cheeseocean.im.storage.business.*`）76 个源文件机械归位，同步更新 `AutoConfiguration.imports` 与 `@ComponentScan`，新增全模块包名所有权门禁消除 split-package |
| M04 | `sdks/go`（10 包 `-race`）、`apps/CheeseBox`（`-race`）、`apps/CheeseDesk`（`./internal/...` `-race`）；新增 `TestEngineRestartMultiPageAndRealtimeGapInterleaving`、`TestJSONEngineStore*`、`TestRootModelRestartMultiPageAndRealtimeGapRepairInterleaving` | `sdks/go/engine` 补齐只读查询与实时补洞消息发射及取消传播；CheeseBox 新增 `JSONEngineStore` 实现 `engine.Store`/`CoverageStore`、移除自建 `internal/sync` 并瘦身 `AppStore`/`RootModel` 至纯 UI 投影，与 CheeseDesk 共用唯一 SDK 状态源 |
| M05 | `server/perf/M05_CLUSTER_VERIFICATION_REPORT.md`、`server/perf/k6/ws-im.js`、`server/perf/k6/verify-summary.mjs`、`server/perf/chaos/run-chaos.sh`、全量 `./gradlew check --no-daemon` | 单机全栈分布式集群（8 服务、Mongo 8.0.20 分片集、Redis 7.4.12 3M3R Cluster、Kafka 4.2.0 KRaft、Consul 2.1.1）通过跨节点直连投递/互踢、5 张分片集合 `explain` 零 `COLLSCAN`、k6 20/60/100 VU 压测（60 VU 双网关 868/868 全通过，实测定位 Kafka 2PC 与网关单分片队列拐点）及 4 项 Chaos（`postoffice-restart`/`redis-short-outage`/`kafka-broker-unavailable`/`mongo-primary-stepdown`）零丢失零重复，同步修复 8 项真实集群启动与分片缺陷 |

统一验证已通过：

```bash
# Java 服务端（16 模块 + 四项架构门禁 + 代码规范门禁）
cd server && ./gradlew check --no-daemon

# Go SDK（10 包）
cd sdks/go && go test -race -count=1 ./... && go build ./...

# CheeseBox
cd apps/CheeseBox && go test -race -count=1 ./... && go build ./...

# CheeseDesk
cd apps/CheeseDesk && go test -race -count=1 ./internal/... && go build ./internal/...
```

## 5. 本批兼容与发布边界

- R01/R02 不改proto、RPC方法签名、Mongo集合/ID或Redis key；设置接口有意收紧为仅更新已有视图。
- 新增稳定 `ErrorCode.CONVERSATION_ACCESS_DENIED(1201)`，HTTP映射403；各Java进程需使用一致common-api版本。
- 旧postbox权限provider必须退出注册；确认ConversationPermissionService仅由business提供，再验收远程调用。混部残留恒allow实例不能视为授权修复已上线。
- 存量伪视图和缓存不必先清空：每次读取实时过滤；矛盾type/target按canonical ID还原到返回副本，不修改旧持久化数据。当前群规则是当前成员访问，不新增入群历史窗口产品语义。
- R03的Primary consumer在all-in-one中选择统一引用；真实injvm调用仍须联调，不以consumer-only context替代。
- R04保留默认60秒租约和主动kickoff；R19本地fencing不能回滚已经完成的全局lease替换决策。
- R06保留topic/key/wire及唯一seq allocator。新消息/同版本重放已验收；升级前已错误归属的history、fanout job及旧assignedSeq须另行审计，不可盲目改会话后复用旧seq。这类数据修复/迁移属于R07/R11环境验收。
- R07/R08/R11/R12 兼容边界：
  - `message_id_mapping` 新增非唯一复合索引 `idx_message_mapping_conv_sender_client`（`{conversationId:1, senderId:1, clientMsgId:1}`），同步登记在 `MessageIdMappingDoc`、`distro/mongo/ensure-im-indexes.js` 与 `enable-im-sharding.js`；常规 ID 保持 `{conv}:{sender}:{client}`，仅 `senderId`/`clientMsgId` 含 `:` 时切至长度前缀 `v2:`，查询先按 `_id` 点查再回查复合索引兼容存量文档。
  - `ConversationStateStore` 与 `MessageHistoryQueryService` 新增方法全部提供 `default` 兼容实现；Redis 维持既有 `userMaxSeq`/`userReadSeq`/`userUnread` key 命名与 TTL 语义；冷缓存或并发部分已读失效时由 Mongo `countUnreadMessages` 精确回算并 CAS 回填，不再以 `maxSeq - readSeq` 估算。
  - `SeqRangePage` 为 `common-api` 新增内部查询分页模型，HTTP `PullMessagesResponse` 字段（`messages`/`endSeq`/`completed`）与 Go SDK wire 保持完全兼容；单次 `limitPerConversation` 上限 200、区间数上限 100、单次 Mongo 块扫描上限 16。
- R09/R10 不修改 `message_protocol.proto` 与既有 Redis key 前缀（`cheese_im:push_state:{serverMsgId}`）；`RedisPushStateStore` v2 字段格式兼容旧 `createdAt|0`/`createdAt|1` 记录；5 家厂商 payload 同时保留旧键名（`conversationID`/`messageID`/`senderID`）与新规范键名（`conversationId`/`seq`/`groupId`/`messageId`/`senderId`/`conversationType`）。
- R15–R18 兼容边界：
  - `ConversationVersionCursorDoc.updatedAt` 为可选字段，存量无该字段文档读取时兼容回退；`ConversationVersionLogDoc` 新写入使用确定性 `_id = {owner}:{versionId}:{version}` 与唯一索引 `(ownerUserId, versionId, version)`，并新增可选 `idempotencyKey` 部分唯一索引 `(ownerUserId, idempotencyKey)`（仅在 `idempotencyKey` 存在时生效，不影响存量日志）。
  - `cheeseim.mongo.transactions-enabled` 在 `common.yml`/`application-all.yml` 默认 `false`、`application-cluster.yml` 默认 `true`，关闭时不再注册 `MongoTransactionManager` Bean；特征模块禁止 `@Transactional` 与 `org.springframework.transaction.*` 依赖。
  - `PostCommitCacheInvalidator` 在单进程内存维护有界合并重试队列（上限 4,096 项），节点重启后依赖各 `CacheRegion` 有限 TTL 收敛，不影响已提交 DB 状态。
  - 已读补齐使用稳定幂等键 `read:{user}:{conv}:{seq}`，不改变 `readSeq` 单调语义或 `/control-events` 游标协议。
- R20–R23 与 R25 兼容与迁移边界：
  - Go SDK 新增 `types.EventKindOverflow`、`engine.EventResyncRequired` 与可选接口 `engine.CoverageStore`，保留既有 `Client`/`Engine`/`Store` 公开签名与 wire 协议兼容；未实现 `CoverageStore` 的第三方自定义 Store 回退到基于单点/已有消息的保守区间推导。
  - CheeseDesk SQLite 通过 `PRAGMA user_version` 从 `0` 自动迁移至 `2`：新增独立 `control_watermarks` 与 `conversation_coverage` 表，从存量 `conversations`/`messages` 回填水位与覆盖区间；`DeleteConversation` 仅删除会话与消息记录，保留 `control_watermarks` 供已推进游标对晚到消息生效。
  - CheeseBox JSON 存储引入 `schema_version = 2`（新增 `delivered_seq_by_conv`/`read_seq_by_conv`/`revokes_by_server_id`/`covered_ranges_by_conv`），以临时文件 + `fsync` + `rename` 原子落盘；加载旧版 v0/v1 文件时自动推导 `[seq, seq]` 覆盖区间与撤回快照，损坏文件显式返回错误而非静默清空。
  - postoffice 不修改 `online:user:{userId}` / `online:session:{sessionId}` key 命名；会话反向索引删除切换为单 key Lua 比对 `connectionId`，旧连接延迟注销不覆盖新连接索引。
- V02–V06 兼容边界：
  - `UserInfoService` 新增 `updateReceiveOptions(String userId, int receiveOpt)` 写契约，api-server 侧 `UserInfoService` Dubbo 消费者已配置 `retries = 0`，避免写重试放大；HTTP `PUT /api/users/me/settings` 保持 204 成功响应与 400 参数校验响应。
  - `NotificationSender` 透传 `attributes` 与 `FriendRealtimeNotifier` 补充 `attributes["notificationType"]` 不改动 `message_protocol.proto` 字段与 wire 编码；`ProtoMessageOptions` 保留全部 8 字段及默认值。
  - `ImMetrics.offlinePushOutcome` 仅使用固定低基数标签值（`provider` / `result`）；CheeseBox `Puller = imsync.RangePuller` 保持既有调用签名兼容，公共 SDK/API 类型全部保留。

## 6. 新增文件登记

本次新增源码/测试文件（由docs/INDEX入口登记本账本统一追踪）：

- `server/api-server/src/main/java/com/cheeseocean/im/apiserver/config/ApiServerConsumerConfiguration.java`
- `server/api-server/src/test/java/com/cheeseocean/im/apiserver/config/ApiServerConsumerContextTest.java`
- `server/postoffice/src/test/java/com/cheeseocean/im/postoffice/handler/CommandSessionValidationTest.java`
- `server/postoffice/src/test/java/com/cheeseocean/im/postoffice/server/GatewayLifecycleAndBackpressureTest.java`
- `server/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java`（替换并移除postbox默认放行provider）
- `server/business/src/test/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImplTest.java`
- `server/business/src/test/java/com/cheeseocean/im/business/service/conversation/ConversationAuthorizationTest.java`
- `server/services/business/src/test/java/com/cheeseocean/im/business/service/user/UserServiceImplTest.java`
- `server/postbox/src/test/java/com/cheeseocean/im/postbox/service/HistoryQueryAuthorizationTest.java`
- `server/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressCanonicalBatchTest.java`
- `server/common-api/src/main/java/com/cheeseocean/im/common/api/enums/PushOutcomeType.java`
- `server/common-api/src/main/java/com/cheeseocean/im/common/api/enums/PushAttemptState.java`
- `server/postman/src/main/java/com/cheeseocean/im/postman/listener/OfflinePushDeliveryException.java`
- `server/postman/src/main/java/com/cheeseocean/im/postman/provider/PushPayloadFields.java`
- `server/postman/src/test/java/com/cheeseocean/im/postman/state/RedisPushStateStoreTest.java`
- `server/postman/src/test/java/com/cheeseocean/im/postman/service/OfflinePushRecoveryTest.java`
- `server/postman/src/test/java/com/cheeseocean/im/postman/provider/CanonicalPushPayloadTest.java`
- `server/common-core/src/main/java/com/cheeseocean/im/common/core/cache/PostCommitCacheInvalidator.java`
- `server/common-core/src/test/java/com/cheeseocean/im/common/core/cache/PostCommitCacheInvalidatorTest.java`
- `server/business/src/test/java/com/cheeseocean/im/business/service/conversation/ConversationSyncAndTransactionTest.java`
- `server/common-api/src/main/java/com/cheeseocean/im/common/api/dto/message/SeqRangePage.java`
- `server/postbox/src/test/java/com/cheeseocean/im/postbox/service/HistoryQueryGapRepairTest.java`
- `server/postmaster/src/test/java/com/cheeseocean/im/postmaster/listener/IngressDurabilityAndUnreadTest.java`
- `sdks/go/sync/coverage.go`
- `sdks/go/sync/coverage_test.go`
- `sdks/go/transport/tcpim/lifecycle_reliability_test.go`
- `sdks/go/engine/remediation_test.go`

## 7. 提交前远端整合记录

push前发现远端新增 `78555eb`、`644549b`，保留并合并，未覆盖远端提交。
R01–R25 全部 25 项审查修复与 V01–V06 全部 6 项虚实现/清理均已完成代码验收；M01–M05 与真实环境验收按表中条件继续推进。

- 保留sender维度mapping ID、真实收件数unreadDelta、原子版本cursor/保留窗口检查、同设备全部session扫描、Mongo block窗口下推、有界连接清理池与出站writable守卫。
- 配置写的两份授权逻辑合并为统一领域规则及写前全量预检，保留仅更新已有视图与稳定403/1201；保留sync独立读前校验，并对齐规范s:与g:/ng:。
- R06回归适配seq感知 `advanceUserMaxSeq`；双消息部分发布/重放按实际收件seq列表传入。新增sync的g:/ng:当前成员与退出成员回归。
- KafkaTemplate保留非事务兼容开关；QueueAdapter仍显式事务并强制read_committed。
- R25（无阻塞 EventLoop 摘除、清理池过载槽位释放、session 反向索引 Lua 围栏、TCP/WS/投递统一背压）与 R20–R23（连接代际隔离、有界可靠事件与尾部收敛、覆盖区间补洞、原子控制快照与旧格式迁移）已完成跨语言代码验收。
- V02–V06（用户设置持久化与双缓存失效、好友实时通知 `attributes`/`notificationType` 透传、离线推送低基数 Micrometer 指标闭环、`MessageOptions` 8 字段支持矩阵对齐、零引用死代码清理与 CheeseDesk `EventResyncRequired` 接线）已完成代码验收。

整合后已通过 Java 全量 16 模块检查（`./gradlew check --no-daemon`）及 Go SDK / CheeseBox / CheeseDesk `-race` 测试与构建。

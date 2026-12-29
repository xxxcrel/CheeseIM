# common-api/ARCH.md — 跨模块契约事实快照

> 服务端所有模块的共享契约层。任何字段变更需评估对各服务与基础设施模块的影响。
> 详细评估见 `server/docs/architecture/ASSESSMENT.md`。

跨模块业务失败使用稳定 `ErrorCode`（绑定 `ErrorAction` 恢复策略）+ `BusinessException`；不得把底层异常文本当作 RPC/HTTP 契约。`:common-api:exportErrorCatalog` 按数字升序导出 `contracts/errors/error-codes.json`，`:common-api:verifyErrorCatalog` 在临时目录重生成并校验零漂移。

构建使用 Java 与 Protobuf 插件，产出普通 JAR；依赖版本由根构建的 BOM 与约束管理，不应用 Spring Boot Gradle 插件。`protoc` 与 Protobuf runtime 均使用 `protobufVersion`。

## 1. 子包

| 包 | 内容 | 是否可变 |
| --- | --- | --- |
| `business/domain/` | 领域 POJO：User/Friendship/FriendRequest/Blacklist/Group/GroupMember/GroupRequest/Conversation 系列，以及 `ConversationControlEvent` | 频繁 |
| `dto/message/` | `Message` + `MessageOptions` + `OfflinePushInfo`（1:1 映射 `ProtoMessage`）；`SendMessageResp` 含稳定错误码 | 与 proto 同步 |
| `permission/` | 单聊与群发送权限聚合契约；群权限支持同群多 sender 批查 | 稳定 |
| `message/` | `MessageSender`（发送受理）、`MessageHistoryQueryService`、`MessageMutationService` 等消息域契约 | 稳定 |
| `dispatch/` | `OnlineDispatcher`（直推不可用时降级通道）与 `ControlNotificationDispatcher`（跨节点在线控制通知） | 稳定 |
| `route/` | `OnlineRouteQueryService`（用户在线路由查询契约） | 稳定 |
| `dto/dispatch/` | `DispatchPayload`（聊天消息或 typed `ServerEnvelope` 控制通知，含统一 deliveryId） | 稳定 |
| `event/` | 活跃事件含 `OfflinePushEvent` / `GroupFanoutEvent` / `FriendRelationEvent`；`DeliveryEvent` / `ConversationSettingsEvent` / `UserSettingsEvent` 为无仓库内生产引用的兼容保留模型 | 删除公共模型前评估外部消费者 |
| `enums/` | `CommandType` `ChatType` `ContentType` `MessageStatus` `MessageSource` `PlatformType` `ConversationKind` `ConversationAction` `ConversationVersionOperation` `ReceiveOption` `DeliveryState` `SessionStatus` `ConnectionState` `DispatchResultCode` 等 | 稳定但会扩 |
| `protocol/proto/` | `protoc` 生成的 Java 代码，**不要手改** | 不可手改 |
| `proto/` | `message_protocol.proto` 源文件 | 改需评估 + 重生成 |

## 2. Protobuf 协议（权威）

- 客户端协议：`src/main/proto/message_protocol.proto`；内部队列协议：`src/main/proto/queue.proto`（含 `ProtoQueueMessage`），包 `cheeseim.protocol`。
- 两个顶层 envelope：`ProtoClientEnvelope`（C→S）、`ProtoServerEnvelope`（S→C），均用 `oneof payload`。
- Java `ServerEnvelope.of` 是控制通知进入 Dubbo 的统一边界，会把 `Map.of/List.of` 递归归一化为稳定集合实现；禁止绕过该入口把 JDK 内部 `CollSer` 带入严格序列化链路。
- `CHAT_READ(33)` / `CHAT_REVOKE(34)` / `FORCE_LOGOUT(35)` / `CHAT_TYPING(36)` / `CHAT_DELIVERY(37)` 已有类型化 payload。`CHAT_DELIVERY` 仅适用于规范单聊（`s:<min>:<max>`），使用 `(userId, deviceId, conversationId) -> deliveredSeq` 高水位批量确认，网关 channel write 不代表客户端送达；群聊与通知不上报设备送达。
- 控制面对外使用 HTTP JSON，内部使用 Dubbo POJO；同一 proto 中的 `ProtoConversation*`、
  `ProtoFriend*`、`ProtoGroupSummary` 定义跨语言字段语义，详见 `docs/PROTOCOL.md`。

## 3. ConversationId 规范（强约束）

`ConversationIdUtil` 是 id 形态唯一权威：

| 类型 | id 形态 | queue key |
| --- | --- | --- |
| 单聊 PRIVATE | `s:{min(uidA,uidB)}:{max(uidA,uidB)}` | 同上 |
| 群聊 GROUP | `g:{groupId}` | `groupId` |
| 通知 NOTIFICATION | `n:{recvUserId}` | 同上 |
| 通知-群 | `ng:{groupId}` | `groupId` |

群会话唯一使用 `g:{groupId}`；禁止引入其它群会话前缀。`INGRESS` 队列通过 `ConversationIdUtil.buildIngressPartitionKey` 按规范持久身份（`s:`/`g:`/`n:`/`ng:`）分区路由。

## 4. 领域对象不变量

- 领域类全部 `Serializable` + Lombok `@Data`，**禁止 import `org.springframework.data.*`**（根 AGENTS 第 3 条）。
- `Message.seq` 是 server-filled，客户端发送时留空。
- `MessageOptions` 五位 `Boolean` 与 `ProtoMessageOptions` 1:1（`message_protocol.proto` 中原 tag 2/6/8 已 `reserved`）。
- `needHistory/needOnlinePush/notification` 由 ingress 消费，`needUnreadCount` 由 `postmaster` 热未读与历史存储适配器（`storage-mongo` / `storage-jdbc`）冷重算执行，`needOfflinePush` 由发送管线覆写、`postman` 门控并由 `postbox` 执行离线推送。
- 枚举新值一律加在末尾，受 Protobuf 兼容性约束。
- `KickoffCommand.connectionId` 存在时必须精确踢指定连接，消费方不得在目标缺失时降级扩大到 device/session/user。
- `RouteSnapshot.platformId` 使用 `PlatformType.code`，用于跨节点 admission；禁止用展示名作为稳定策略字段。
- `KickoffCommand.loginLeaseGeneration` 与 `RouteSnapshot.loginLeaseGeneration` 是 fencing token；存在时消费端
  必须同时匹配 connectionId + generation，禁止只比较用户或设备。

## 5. 事件载荷不变量

- `QueueMessageMapper` 使用 `ProtoQueueMessage` 封装 `ProtoMessage`、`gatewayRecvAtMs`、`membershipVersion` 与 `payloadFingerprint`。客户端消息与发送指纹使用 `ProtoMessageMapper`。
- 生产 delivery 队列携带 `ProtoQueueMessage`；普通群 fanout 已按成员重写 receiverId。
  `DeliveryEvent` 旧 POJO 不代表当前队列载荷，空 targetUserIds 不构成运行时读扩散信号。
- `OfflinePushEvent.sessionType` / `contentType` 暂用 `Integer`，是历史遗留，新增请保持一致。
- `ReadStateService` 是所有已读入口的唯一共享契约；`ConversationSyncService.ackReadSeq` 暂保留兼容，新增入口禁止绕过前者复制推进逻辑。
- `DeliveryStateService` 是设备送达 ACK 唯一共享契约；Redis Lua 单调推进热水位，Mongo write-behind 只保存聚合后的设备会话高水位。
- `DispatchResultCode` 是 postoffice 与直连投递调用方共享的稳定分类；`SOCKET_WRITTEN` 只表示 ChannelFuture 成功，不能替代客户端 `CHAT_DELIVERY` ACK。
- `GroupFanoutEvent` 是 postmaster ingress 到独立群扩散 worker 的内部队列契约，不属于客户端协议。
- `GroupMembershipCommandService` 是成员关系唯一写契约；批变更返回单调 `membershipVersion`。
- `GroupMemberPage` 的游标固定为 `(joinedVersion,userId,epochId)`；禁止回退 offset 或 joinTime 快照。
- `ConversationPermissionService` 是会话访问权限的共享契约；接口名不暴露 Dubbo/RPC 基础设施，provider 和 consumer 均使用该名称。
- 该 provider 唯一归 `postbook`，按 canonical ID 归属与当前群成员授权，不能以会话视图存在或缓存作为授权凭证。
  `SetConversationRequest` 只更新已有授权视图；`CONVERSATION_ACCESS_DENIED(1201)` 由 HTTP 映射 403，不改 proto 字段。
- `GroupMessageSendPermissionService` 是群发送权限唯一共享契约；`GroupSendPermissionCode` 使用稳定 code，禁止退化为字符串原因或 ordinal。
- `MessageMutationService` 是撤回入口唯一共享契约；撤回不改写 `message_block`，历史读取必须 merge `message_mutation`。
- `ConversationControlEvent` 是已读、撤回的可靠控制事件载荷；业务侧只 append，`common-core` 负责 Mongo outbox 的 cursor、claim 与交付状态，客户端可按 cursor 补齐。输入中不属于可靠事件，只使用 Redis 短 TTL 状态和在线尽力通知。

## 6. 改动评估 checklist

- [ ] 改 proto 后 `./gradlew :common-api:generateProto`？
- [ ] 改领域对象字段名后所有 `Converter` / Mapper 同步？
- [ ] 持久化/wire 枚举新增值后 `fromCode` 分支覆盖 + protos int32 兼容？纯展示/本地枚举是否仍未被误用为 code？
- [ ] 改事件结构后 `postoffice` / `postmaster` / `postman` / `postbox` 生产与消费方对齐？

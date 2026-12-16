# CheeseIM IM 媒体与对象存储架构设计

> 状态：**Proposed（正式设计稿，待分阶段落地）**。
> 范围：`common-core` 对象存储 SPI、`common-api` 媒体契约与富媒体内容规范、`infra/object-storage-{s3,local}`、`services/media-server`、`api-server` 媒体入口、`postoffice` 零 RPC 令牌校验、`postmaster` 附件查询/预览与 `postbox` 离线推送适配。
> 与现有代码冲突时以代码为准；架构演进需同步遵守根 `AGENTS.md`、`server/AGENTS.md` 与 [STORAGE.md](STORAGE.md) 的边界约束。

---

## 一、背景、现状基线与目标

### 1.1 CheeseIM 1.0.0 现状基线

当前仓库已具备富媒体消息的信令通路与附件元数据索引底座，但尚未接入对象存储与下载鉴权闭环：

| 维度 | 当前已落地实现 | 待补齐缺口 |
| --- | --- | --- |
| 协议与枚举 | `message_protocol.proto` 的 `ProtoMessage.content` 支持任意字节；`ContentType` 已定义 `IMAGE(102)` / `VOICE(103)` / `VIDEO(104)` / `FILE(105)` 及 `hasAttachment()` | 缺少统一富媒体 JSON 载荷契约；`MessagePreviewType` 尚未包含媒体枚举 |
| 网关限额 | `postoffice` `ChatMessageHandler` 已放行上述 4 类消息，并限制单条消息元数据不超过 `cheeseim.message.max-media-metadata-bytes`（默认 `32768` B） | 缺少对 `attachmentId` 合法性与发送者归属的本地验签，存在伪造引用风险 |
| 历史与附件索引 | `BlockHistoryPersistenceService` + `JdbcMessageHistoryRepository` / `MongoMessageHistoryRepository` 在写历史时自动提取 `attachmentId` 并写入 `im_attachment_metadata`；仓储已提供 `findAttachmentMetadata(attachmentId)` | `findAttachmentMetadata` 尚无上层调用方；现有主键为 `PRIMARY KEY (attachment_id)` + `INSERT IGNORE`，直接复用同一 `attachmentId` 会静默丢弃后续消息关联 |
| 控制面与对象存储 | 无 | 无 `ObjectStorageProvider` SPI、无 S3/Local 适配器、无 `/api/im/media/**` 端点（见 `docs/DISASTER_RECOVERY.md` 阻断项） |
| 预览与离线推送 | `MessagePreviewResolver` 与 `OfflinePushEventFactory` 仅处理文本及系统/撤回/已读 | `IMAGE`/`FILE` 等消息在会话列表和离线通知栏会直接透出原始 JSON |

### 1.2 设计目标

1. **存储可插拔与零厂商泄漏**：业务层仅依赖 `common-core` 的 `ObjectStorageProvider` SPI，不编译依赖 AWS SDK / MinIO SDK；生产通过 `runtimeOnly` 自动装配，受 `verifyModuleDependencyGraphBoundary` 门禁约束。
2. **数据面与控制面分离**：客户端通过短期预签名 URL 直接向对象存储上传与下载，不经 `api-server` 或 `postoffice` 代理大文件流量。
3. **严守热链路红线**：`postoffice` 同步发送链路（`MessageSendPipeline` / `MessageSender`）不新增任何 Dubbo 或对象存储 RPC，通过本地 HMAC `attachmentToken` 完成零 RPC 归属校验。
4. **物理对象与消息引用解耦**：`MediaObject` 管理物理存储与上传生命周期，`AttachmentMetadata` 管理消息上下文关联；下载鉴权串联 `postmaster`（附件归属与撤回态）与 `business`（`ConversationPermissionService` 实时会话成员权限）。
5. **平滑兼容与渐进扩展**：复用 `BUSINESS` 存储域（PostgreSQL 主实现 + MySQL / MongoDB 扩展适配）与 `attachmentId` 消息约定；Phase 1–4 仅新增 1 个 `media-server`，重型媒体处理待负载上量后再拆独立 `media-worker`。

### 1.3 第一阶段非目标

- 自研对象存储或文件传输协议。
- 多云实时双写、跨存储实时同步与自动故障切换。
- 完整的内容审核平台或在线文档协同编辑。
- 新增独立 `StorageDomain.MEDIA` 数据库域（待媒体元数据规模成为独立瓶颈后再拆分）。

---

## 二、整体架构与模块边界

### 2.1 四层架构总览

```mermaid
flowchart TB
    Client["IM Client (Web / Desk / Box / Go SDK)"]
    API["api-server (:18079 HTTP)"]
    Postoffice["postoffice (:5148 TCP / :5147 WS)"]
    Media["media-server (Media Control & Async Worker)"]
    Postmaster["postmaster (Seq / History / Attachment Ref)"]
    Business["business (ConversationPermissionService)"]

    subgraph Core["common-core"]
        SPI["ObjectStorageProvider SPI"]
        Repo["MediaRepository Port"]
    end

    subgraph Infra["infra (runtimeOnly)"]
        S3["object-storage-s3"]
        Local["object-storage-local"]
    end

    subgraph Storage["Object Storage & CDN"]
        RGW["Ceph RGW / MinIO / AWS S3"]
        CDN["CDN (Optional)"]
    end

    DB[("PostgreSQL Primary / MySQL / Mongo")]

    Client -->|"1. upload-init / complete / download-urls"| API
    API -->|"Dubbo (retries=0)"| Media
    Media --> Repo
    Repo --> DB
    Media --> SPI
    SPI --> S3
    SPI --> Local
    S3 --> RGW

    Client -->|"2. Direct PUT / Multipart"| RGW
    Client -->|"3. CHAT_SEND (attachmentId + attachmentToken)"| Postoffice
    Postoffice -->|"INGRESS"| Postmaster
    Postmaster -->|"History + im_attachment_metadata"| DB

    Media -->|"Lookup Attachment & Revoke"| Postmaster
    Media -->|"Realtime Permission Check"| Business
    Client -->|"4. Presigned GET"| CDN
    CDN --> RGW
```

### 2.2 模块职责与依赖矩阵

新增模块严格遵循 `server/AGENTS.md` 的四层目录布局与扁平 Gradle 项目名规范：

```text
server/
├── common/
│   ├── common-api/
│   │   └── media/                  # MediaService RPC 契约、富媒体内容规范、MessagePreviewType 扩展
│   └── common-core/
│       └── objectstorage/          # ObjectStorageProvider SPI、Capabilities、Registry、HealthProbe、AttachmentTokenSigner
├── infra/
│   ├── object-storage-s3/          # AWS SDK v2 S3 Client（统一适配 Ceph RGW / MinIO / AWS S3 / OSS / COS）
│   └── object-storage-local/       # 本地开发与契约测试实现（配合 api-server dev 流式端点）
└── services/
    └── media-server/               # 媒体对象生命周期、上传会话、下载鉴权编排与内置有界异步任务执行器
```

Gradle 依赖方向（与既有 6 服务保持一致）：

```text
api-server    → compile: common-api, common-core | runtimeOnly: infra-state（及 local profile 可选 object-storage-local）
media-server  → compile: common-api, common-core | runtimeOnly: infra-state, object-storage-s3, object-storage-local, storage-postgres, storage-mysql, storage-mongo
object-storage-s3    → common-api, common-core（封装 AWS SDK v2，禁止向外暴露 SDK 类型）
object-storage-local → common-api, common-core
bootstrap-all → 增加 media-server 与 object-storage-* 的传递 runtimeOnly 装配
```

| 模块 | 职责 | 禁止事项 |
| --- | --- | --- |
| `api-server` | `/api/im/media/**` HTTP 接入、本地 HS256 验签、IP/用户限流、幂等拦截、`MediaFacade` 编排；仅在 `local` provider 启用时挂载本地流式中转端点 | 不直连 DB；不下沉 HTTP Request/Response；不引入 S3 SDK；Dubbo consumer 全量 `retries=0` |
| `media-server` | `MediaObject` 与上传会话状态机、预签名上传/下载签发、Magic Bytes 校验、下载鉴权编排、孤儿清理与 Phase 5 异步缩略图任务；`enabled-domains: business` | 不承载生产大文件字节流代理；不直接 import 具体存储 SDK；不使用 `@Transactional`（统一经 `PersistenceTransactionExecutor`） |
| `postoffice` | 对 `IMAGE`/`VOICE`/`VIDEO`/`FILE` 消息执行 `max-media-metadata-bytes` 限制与 `attachmentToken` 本地零 RPC 验签 | 不新增 Dubbo RPC；不直连对象存储 |
| `postmaster` | 持久化消息历史与 `im_attachment_metadata`；通过 `MessageHistoryQueryService` 暴露附件归属与撤回态查询；在 `MessagePreviewResolver` 生成富媒体预览 | 不操作对象存储 |
| `business` | 通过 `ConversationPermissionService` 提供单聊参与者与当前群成员实时权限判定 | 不持有消息历史与媒体对象 |
| `postbox` | 通过 `OfflinePushEventFactory` 消费友好富媒体推送文案，禁止推送原始 JSON | 不引入 DB 或对象存储依赖 |

---

## 三、对象存储 SPI 设计（`common-core`）

### 3.1 核心接口

SPI 严禁暴露 `software.amazon.awssdk.*` 等第三方类型；具体产品差异全部收敛在 Provider 内部：

```java
public interface ObjectStorageProvider {

    /** 实现类型标识，如 "s3"、"local"；与逻辑 storageProfile 严格区分。 */
    String providerId();

    ObjectStorageCapabilities capabilities();

    UploadPlan createUploadPlan(UploadRequest request);

    UploadPartPlan createUploadPartPlan(UploadPartRequest request);

    StorageObjectMetadata headObject(ObjectKey key);

    /** 读取对象头部字节区间（如前 4KB–16KB），供服务端执行真实 Magic Bytes 格式探测。 */
    byte[] readRange(ObjectKey key, long offset, int length);

    void completeMultipartUpload(CompleteUploadRequest request);

    void abortMultipartUpload(AbortUploadRequest request);

    DownloadGrant createDownloadGrant(DownloadRequest request);

    void deleteObject(ObjectKey key);

    void copyObject(CopyObjectRequest request);

    ObjectStorageHealthStatus healthCheck();
}
```

### 3.2 能力声明与 Registry

```java
public record ObjectStorageCapabilities(
        boolean directUpload,
        boolean directDownload,
        boolean multipartUpload,
        boolean objectCopy,
        boolean checksumVerification,
        boolean presignedUrl,
        long minPartSizeBytes,
        int maxPartCount,
        long maxSingleObjectBytes
) {}
```

- `ObjectStorageProviderRegistry` 维护 `storageProfile`（逻辑配置名，如 `primary` / `backup`）到已初始化 `ObjectStorageProvider` 实例的映射。
- `providerId`（实现类型，如 `s3`）与 `storageProfile`（逻辑部署名，如 `primary`）严格分离。
- 启动期任一已声明的 Profile 初始化失败必须 fail-fast 报错，禁止静默降级至 `local` Provider。

### 3.3 第一阶段 Provider 范围

| 模块 | `providerId` | 用途与实现要点 |
| --- | --- | --- |
| `infra/object-storage-s3` | `s3` | 基于 AWS SDK v2 S3 Client，统一适配 Ceph RGW、MinIO、AWS S3、OSS/COS S3 兼容网关；支持 `path-style-access`、Presigned PUT/GET、Multipart、Range GET 与健康探测 |
| `infra/object-storage-local` | `local` | 仅用于 `all-in-one` 本地联调与自动化 TCK；基于本地目录存储，通过短期签名令牌配合 `api-server` 仅限 local profile 的 `/api/im/media/local-transfer/{token}` 端点模拟客户端直传/直下，保证客户端协议一致 |

---

## 四、领域模型与存储设计

### 4.1 兼容性与多消息引用策略

现有 [schema-history.sql](../../../distro/postgres/schema-history.sql) 中 `im_attachment_metadata` 定义为 `PRIMARY KEY (attachment_id)` 且写入采用 `INSERT IGNORE`。据此明确第一阶段兼容契约：

1. 第一阶段保持 `mediaId == attachmentId`，兼容现有 `im_attachment_metadata` 写入链路与 `ProtoMessage` 载荷结构。
2. **禁止跨会话直接复用同一 `attachmentId`**：单次上传产生的 `mediaId` 仅绑定至一条发送消息；转发或秒传时须生成新的 `attachmentId`（或在 Phase 2 将 `im_attachment_metadata` 升级为复合主键 `(attachment_id, conversation_id, server_msg_id)` 后再开放一物多引）。
3. **租户字段兼容**：当前 `SessionPrincipal.tenantId` 为预留字段、业务表尚未启用多租户列。媒体新表预留 `tenant_id VARCHAR(64) NOT NULL DEFAULT 'default'`，服务层将 `null`/blank 归一化为 `"default"`，避免依赖未实现的自动填充。

### 4.2 媒体对象状态机

```mermaid
stateDiagram-v2
    [*] --> INIT
    INIT --> UPLOADING
    UPLOADING --> VERIFYING
    VERIFYING --> AVAILABLE

    INIT --> EXPIRED
    UPLOADING --> EXPIRED
    UPLOADING --> FAILED
    VERIFYING --> FAILED

    AVAILABLE --> DELETING
    EXPIRED --> DELETING
    FAILED --> DELETING
    DELETING --> DELETED
    DELETING --> FAILED
```

- 消息引用关系不进入 `MediaObject` 状态机（不设 `REFERENCED` 状态），避免与未来多消息引用语义冲突。
- 数据库与对象存储无分布式事务，采用“先落 `INIT`/`UPLOADING` → 客户端直传 → `VERIFYING` 校验对象存在与格式 → 置 `AVAILABLE` → 定时对账与补偿清理”最终一致模型。

### 4.3 数据库表规划（复用 `BUSINESS` 域）

遵循 `distro/postgres/schema-business.sql` 规范（时间字段统一 `BIGINT` 毫秒时间戳，关系型由 jOOQ 从 `distro/postgres/` DDL 生成，MySQL/Mongo 同步适配）：

- **Phase 1–4 核心 2 表**（消除 `im_media_object` 与 `im_media_storage_location` 的位置字段双写冗余，主物理位置归口 `im_media_object`；后续需要多副本迁移时再追加 `im_media_storage_location`）：

#### `im_media_object`

| 字段 | 类型 | 约束与说明 |
| --- | --- | --- |
| `media_id` | `VARCHAR(128)` | `PRIMARY KEY`，第一阶段与 `attachmentId` 等值 |
| `tenant_id` | `VARCHAR(64)` | `NOT NULL DEFAULT 'default'` |
| `owner_id` | `VARCHAR(128)` | `NOT NULL`，上传者 `userId` |
| `media_type` | `VARCHAR(32)` | `NOT NULL`，`IMAGE` / `VOICE` / `VIDEO` / `FILE` / `AVATAR` |
| `file_name` | `VARCHAR(512)` | 清洗后的原始文件名 |
| `mime_type` | `VARCHAR(128)` | `NOT NULL`，`VERIFYING` 后以服务端探测结果回写 |
| `file_size` | `BIGINT` | `NOT NULL`，`VERIFYING` 后以对象存储实际 `contentLength` 回写 |
| `checksum` | `VARCHAR(128)` | 可选 SHA-256 校验值 |
| `width` / `height` / `duration_ms` | `INTEGER` | 图片/视频宽高、音视频时长（可选） |
| `storage_profile` | `VARCHAR(64)` | `NOT NULL`，逻辑存储 Profile |
| `bucket` | `VARCHAR(128)` | `NOT NULL` |
| `object_key` | `VARCHAR(512)` | `NOT NULL`，服务端生成的分层路径 `{tenantId}/{mediaType}/{yyyy}/{MM}/{uuid}` |
| `status` | `VARCHAR(32)` | `NOT NULL`，对应状态机枚举稳定 code/名称 |
| `created_at` / `updated_at` | `BIGINT` | `NOT NULL`，Epoch 毫秒 |

核心索引：`(tenant_id, owner_id, created_at DESC)`、`(status, updated_at)`。

#### `im_media_upload_session`

| 字段 | 类型 | 约束与说明 |
| --- | --- | --- |
| `upload_id` | `VARCHAR(128)` | `PRIMARY KEY` |
| `media_id` | `VARCHAR(128)` | `NOT NULL UNIQUE` |
| `tenant_id` | `VARCHAR(64)` | `NOT NULL DEFAULT 'default'` |
| `owner_id` | `VARCHAR(128)` | `NOT NULL` |
| `provider_upload_id` | `VARCHAR(256)` | S3 Multipart Upload ID，仅服务端内部持久化，禁止返回客户端 |
| `upload_mode` | `VARCHAR(32)` | `NOT NULL`，`PUT` / `MULTIPART` |
| `expected_size` | `BIGINT` | `NOT NULL` |
| `expected_checksum` | `VARCHAR(128)` | 可选 |
| `part_size` | `BIGINT` | 分片大小（Multipart 时有效） |
| `status` | `VARCHAR(32)` | `NOT NULL`，`OPEN` / `COMPLETED` / `ABORTED` / `EXPIRED` |
| `expires_at` / `created_at` / `updated_at` | `BIGINT` | `NOT NULL`，Epoch 毫秒 |

核心索引：`(status, expires_at)`。

- **现有 `im_attachment_metadata` 增量索引**：补充 `idx_im_attachment_conv_created (conversation_id, created_at)` 与 `idx_im_attachment_created (created_at)`，支撑孤儿引用核对与保留期联动清理。
- **Phase 5 异步处理扩展表**：按需新增 `im_media_variant`（`variant_id`、`media_id`、`variant_type`、`storage_profile`、`bucket`、`object_key`、`mime_type`、`file_size`、`status`；唯一索引 `(media_id, variant_type)`）与 `im_media_task`（`task_id`、`media_id`、`task_type`、`status`、`retry_count`、`next_retry_at`、`last_error`；索引 `(status, next_retry_at)`）。

---

## 五、端到端核心流程

### 5.1 上传与零 RPC 发送鉴权流程

```mermaid
sequenceDiagram
    participant C as IM Client
    participant API as api-server
    participant M as media-server
    participant S as Object Storage
    participant PO as postoffice
    participant PM as postmaster

    C->>API: POST /api/im/media/uploads (Idempotency-Key)
    API->>M: MediaService.createUpload
    M->>S: createUploadPlan (PUT / Multipart)
    S-->>M: UploadPlan
    M-->>API: mediaId + uploadId + UploadPlan
    API-->>C: UploadPlan

    C->>S: Direct PUT / Multipart Upload Parts
    S-->>C: 200 OK (ETag)

    C->>API: POST /api/im/media/uploads/{uploadId}/complete
    API->>M: MediaService.completeUpload (idempotent)
    M->>S: completeMultipart (if needed) + headObject + readRange(16KB)
    S-->>M: actualSize + Magic Bytes
    M-->>API: MediaObject(AVAILABLE) + short-lived attachmentToken
    API-->>C: mediaId + attachmentToken

    C->>PO: TCP/WS CHAT_SEND (IMAGE/FILE + attachmentToken)
    Note over PO: Local HMAC verify attachmentToken (0 RPC)<br/>check ownerId / mediaId / contentType / exp
    PO->>PM: INGRESS -> seq + HISTORY + im_attachment_metadata
    PO-->>C: CHAT_SEND_ACK
```

要点：
- `completeUpload` 严格幂等：已 `AVAILABLE` 直接重新签发短期 `attachmentToken` 返回；`EXPIRED`/`FAILED` 明确报错；对象不存在或大小/Magic Bytes 不合法时置 `FAILED` 并拒绝放行。
- `attachmentToken` 使用共享对称密钥（支持 `secret` / `previousSecret` 双密钥平滑轮换，复用现有 `ImToken` 轮换模式）在 `media-server` 签发、`postoffice` 本地验签；默认 TTL 10 分钟，仅用于发送校验，进入 `INGRESS` 前可从 `attributes` 剥离。
- `completeUpload` 与 `CHAT_SEND` 属于两阶段独立操作；发消息失败不立即删除已上传对象，交由宽限期后的孤儿清理任务统一回收。

### 5.2 批量下载鉴权流程

聊天窗口打开时通常同时渲染多条图片/文件消息，必须提供批量下载授权端点，避免单条请求打满 `ApiUserRateLimitInterceptor`（默认 120 次/60 秒）。

```mermaid
sequenceDiagram
    participant C as IM Client
    participant API as api-server
    participant M as media-server
    participant PM as postmaster
    participant B as business
    participant S as Object Storage

    C->>API: POST /api/im/media/download-urls (max 50 items)
    API->>M: MediaService.createDownloadGrants(principal, items)
    M->>PM: MessageHistoryQueryService.findAttachmentsAndRevokeState(attachmentIds)
    PM-->>M: conversationId + serverMsgId + revoked
    M->>B: ConversationPermissionService.checkBatch(userId, conversationIds)
    B-->>M: allowedConversationIds
    M->>S: createDownloadGrant (short-lived Presigned GET)
    S-->>M: DownloadGrant
    M-->>API: per-item grant / denied reason
    API-->>C: downloadUrls + expiresAt
    C->>S: Direct GET (or via CDN)
```

下载鉴权规则：
1. `MediaObject.status` 必须为 `AVAILABLE`，且租户匹配。
2. **消息附件**：
   - 若已写入 `im_attachment_metadata`：先检查 `im_message_mutation` 确认消息未被撤回（策略可配置，默认撤回后拒绝签发新链接），再调用 `business` `ConversationPermissionService` 实时校验当前用户为单聊参与者或当前群成员（零正授权缓存）。
   - 若尚未关联消息（刚上传待发预览）：仅允许 `MediaObject.ownerId == principal.userId` 访问。
3. **头像（`AVATAR`）**：按用户资料公开策略放行，不依赖消息附件关联。
4. **安全响应头**：普通文件（`FILE`）预签名链接强制附加 `response-content-disposition=attachment; filename*=UTF-8''...` 与 `X-Content-Type-Options: nosniff`，防止浏览器直接渲染 HTML/SVG 触发存储型 XSS；图片/缩略图允许 `inline`。

---

## 六、消息契约、预览与离线推送对齐

### 6.1 富媒体消息 `content` JSON 规范

`ProtoMessage.content` 仅携带业务展示所需轻量 JSON（上限受 `cheeseim.message.max-media-metadata-bytes = 32768` 约束），**严禁包含 `accessKey`、`secretKey`、`bucket`、`objectKey`、`providerUploadId`、永久对象 URL 或长期签名 URL**：

```json
// ContentType.IMAGE (102)
{
  "attachmentId": "med_01j...",
  "mimeType": "image/jpeg",
  "fileSize": 1024000,
  "width": 1920,
  "height": 1080,
  "thumbAttachmentId": "med_01j..._thumb"
}

// ContentType.FILE (105)
{
  "attachmentId": "med_01j...",
  "fileName": "architecture.pdf",
  "mimeType": "application/pdf",
  "fileSize": 4194304,
  "sha256": "..."
}
```

### 6.2 会话预览与离线推送映射

必须同步补齐 `MessagePreviewType`、`postmaster` `MessagePreviewResolver` 与 `common-core` `OfflinePushEventFactory`，杜绝将原始 JSON 透传给会话列表或手机通知栏：

| `ContentType` | `MessagePreviewType` | 会话预览 & 离线推送默认文案 |
| --- | --- | --- |
| `IMAGE(102)` | `IMAGE` | `[图片]` |
| `VOICE(103)` | `VOICE` | `[语音]` |
| `VIDEO(104)` | `VIDEO` | `[视频]` |
| `FILE(105)` | `FILE` | `[文件]` 或 `[文件] <fileName>`（按安全截断） |

---

## 七、HTTP API 规范（`api-server`）

统一挂载在既有 C 端前缀 `/api/im/media` 下，自动受 `ApiAuthenticationInterceptor`（默认拒绝）、`ApiRateLimitFilter`、`ApiUserRateLimitInterceptor` 与 `ApiIdempotencyInterceptor` 保护：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/im/media/uploads` | 创建上传会话，返回 `PUT` 或 `MULTIPART` 上传计划（支持 `Idempotency-Key`） |
| `POST` | `/api/im/media/uploads/{uploadId}/parts` | 按需获取指定分片号列表的预签名上传授权（上限每批 20 片，避免一次签发过多 URL） |
| `POST` | `/api/im/media/uploads/{uploadId}/complete` | 幂等完成上传，执行 `headObject` + Magic Bytes 探测，返回 `MediaObject` 与 `attachmentToken` |
| `DELETE` | `/api/im/media/uploads/{uploadId}` | 主动取消未完成上传并触发 `abortMultipartUpload` |
| `GET` | `/api/im/media/{mediaId}` | 查询媒体基础元信息（需通过同口径权限校验） |
| `GET` | `/api/im/media/{mediaId}/download` | 单条获取短期下载授权（可选 `variant=original|thumbnail`） |
| `POST` | `/api/im/media/download-urls` | **批量**获取短期下载授权（单次强制上限 50 条，按项返回结果或拒绝码） |
| `DELETE` | `/api/im/media/{mediaId}` | 仅限上传者在未绑定消息时删除；已绑定消息走消息撤回/删除与后台生命周期清理 |
| `PUT/GET` | `/api/im/media/local-transfer/{token}` | 仅 `local` Provider 激活时注册的本地开发流式传输端点，生产集群 profile 禁用 |

---

## 八、配置、部署、安全与可观测性

### 8.1 配置规范

遵循 `AGENTS.md` 第 10 条：`application-cluster.yml` 严禁内置 `localhost` 默认地址，生产全量走环境变量与 Kubernetes Secret 注入：

```yaml
cheeseim:
  media:
    storage:
      avatar-bucket: ${CHEESEIM_MEDIA_AVATAR_BUCKET:cheeseim-avatar}
      avatar-public-base-url: ${CHEESEIM_MEDIA_AVATAR_PUBLIC_BASE_URL:}
      avatar-public-url-ttl-seconds: ${CHEESEIM_MEDIA_AVATAR_PUBLIC_URL_TTL_SECONDS:86400}
      profile-by-type:
        AVATAR: ${CHEESEIM_MEDIA_AVATAR_STORAGE_PROFILE:}
    attachment-token:
      secret: ${CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET:}
      previous-secret: ${CHEESEIM_MEDIA_ATTACHMENT_TOKEN_PREVIOUS_SECRET:}
      ttl-seconds: ${CHEESEIM_MEDIA_ATTACHMENT_TOKEN_TTL_SECONDS:600}
    upload:
      max-image-bytes: ${CHEESEIM_MEDIA_MAX_IMAGE_BYTES:20971520}
      max-file-bytes: ${CHEESEIM_MEDIA_MAX_FILE_BYTES:104857600}
      multipart-threshold-bytes: ${CHEESEIM_MEDIA_MULTIPART_THRESHOLD_BYTES:10485760}
      part-size-bytes: ${CHEESEIM_MEDIA_PART_SIZE_BYTES:8388608}
      session-expiration-seconds: ${CHEESEIM_MEDIA_UPLOAD_SESSION_TTL_SECONDS:3600}
    download:
      url-expiration-seconds: ${CHEESEIM_MEDIA_DOWNLOAD_URL_TTL_SECONDS:600}
      max-batch-size: ${CHEESEIM_MEDIA_DOWNLOAD_MAX_BATCH:50}
      block-revoked-attachments: ${CHEESEIM_MEDIA_BLOCK_REVOKED_ATTACHMENTS:true}
    cleanup:
      unreferenced-grace-seconds: ${CHEESEIM_MEDIA_UNREFERENCED_GRACE_SECONDS:86400}
  object-storage:
    default-profile: ${CHEESEIM_OBJECT_STORAGE_DEFAULT_PROFILE:primary}
    providers:
      primary:
        provider: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_PROVIDER:s3}
        endpoint: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_ENDPOINT:}
        public-endpoint: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_PUBLIC_ENDPOINT:}
        region: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_REGION:us-east-1}
        bucket: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_BUCKET:}
        path-style-access: ${CHEESEIM_OBJECT_STORAGE_PRIMARY_PATH_STYLE:true}
        credentials:
          access-key: ${CHEESEIM_S3_ACCESS_KEY:}
          secret-key: ${CHEESEIM_S3_SECRET_KEY:}
```

说明：
- 分离内网 `endpoint`（`media-server` 执行 `headObject`/`readRange`/`deleteObject`）与外网 `public-endpoint`（签发给客户端直传/直下的 Presigned URL Host，避免 K8s 内网域名泄漏到客户端）。
- **头像独立 Bucket 与隔离策略**：`MediaType.AVATAR` 默认写入独立 Bucket `cheeseim-avatar`（与私密聊天附件所在的 `cheeseim-media` 隔离生命周期与访问策略）；生产环境还可通过 `cheeseim.media.storage.profile-by-type.AVATAR=avatar` 路由至独立对象存储 Profile，并可选配置 `avatar-public-base-url` 输出长缓存 CDN URL（私密聊天附件严禁走公共域名，始终签发短期 Presigned URL）。

### 8.2 生命周期清理与灾备

1. **孤儿上传清理**：
   - S3 Bucket 配置原生 Lifecycle 规则自动中止过期未完成的 Multipart Upload（如 24h）。
   - `media-server` 复用 `DistributedLeaseLock` 定时扫描超过 `unreferenced-grace-seconds` 且在 `im_attachment_metadata` 中无关联记录的 `AVAILABLE`/`EXPIRED`/`FAILED` 对象，二次确认无引用后先删对象存储再置 `DELETED`。
2. **故障隔离与健康检查**：
   - 对象存储不可用不得影响登录、文本收发与会话同步；`media-server` 的 Liveness 仅检查进程存活，Readiness 与 `ObjectStorageHealthProbe` 独立上报，避免对象存储抖动触发 K8s 级联重启。
3. **生产灾备（补齐 `docs/DISASTER_RECOVERY.md` 阻断项）**：
   - 第一阶段采用“主集群写入 + 异步复制到独立故障域备集群 + Bucket Versioning + KMS 加密”，不采用多云同步双写。
   - 生产对象存储选型（优先 Ceph RGW / 公有云 S3/OSS）须在目标版本完成 Multipart、Presigned URL、Range GET、Checksum 与异步复制恢复演练。

### 8.3 监控指标（Micrometer）

统一前缀 `cheeseim_media_*`，日志严禁打印密钥与完整签名查询串：

- `cheeseim_media_upload_total{media_type,mode,result}` / `cheeseim_media_upload_duration`
- `cheeseim_media_download_grant_total{media_type,result}`
- `cheeseim_media_attachment_token_verify_total{result}`（`postoffice` 本地验签统计）
- `cheeseim_media_storage_provider_health{profile,provider}`
- `cheeseim_media_orphan_cleanup_total{result}` / `cheeseim_media_task_total{task_type,result}`

---

## 九、分阶段实施计划与验收标准

| 阶段 | 核心交付 | 验收标准 |
| --- | --- | --- |
| **Phase 1：SPI 与本地闭环** | `common-core` `ObjectStorageProvider` SPI / `Registry` / `AttachmentTokenSigner`；`infra/object-storage-local`；共享 Provider TCK | 业务模块零存储 SDK 依赖；`verifyModuleDependencyGraphBoundary` 通过；Local Provider 通过 PUT/Multipart/Head/Range/Delete 契约测试 |
| **Phase 2：S3 统一适配器** | `infra/object-storage-s3`（AWS SDK v2，支持内/外网双 endpoint、`path-style-access`、Presigned PUT/GET、Multipart、Range GET、健康探针） | 集成测试通过 MinIO（Testcontainers）及目标版本 Ceph RGW 实测；覆盖中断上传、重复完成与异常恢复 |
| **Phase 3：`media-server` 与表结构** | `im_media_object` / `im_media_upload_session` DDL（PG/MySQL/Mongo）；`MediaRepository`；`media-server` 上传状态机、Magic Bytes 探测、孤儿清理；`api-server` `/api/im/media/**`（含批量下载） | 上传/完成幂等；伪造扩展名被 Magic Bytes 拦截；未绑定与已过期会话拒绝越权访问；`bootstrap-all` 单 JVM 联调打通 |
| **Phase 4：IM 消息全链路集成** | `postoffice` `attachmentToken` 本地零 RPC 验签；`postmaster` `MessageHistoryQueryService` 附件与撤回态查询；`business` 批量权限校验接入；修复 `MessagePreviewResolver` 与 `OfflinePushEventFactory` | 单聊/普通群/超级群图片与文件端到端收发、断线重连拉取、撤回后禁下、非群成员 403 拦截全部验证通过；会话列表与离线推送无 JSON 泄露 |
| **Phase 5：异步媒体处理与生产化** | `im_media_variant` / `im_media_task`；图片缩略图、视频封面生成；按负载拆独立 `media-worker`；CDN 回源鉴权与跨区异步复制演练 | 媒体处理积压或失败不影响实时消息链路；补齐 `docs/DISASTER_RECOVERY.md` 富媒体 RPO/RTO 验收记录 |

---

## 十、落地前需确认的业务策略

以下策略由配置承载，不固化在 SPI 中，实施 Phase 3 前需定稿默认值：

1. 图片、语音、视频、普通文件的单文件大小上限与允许 MIME 白名单。
2. 消息撤回后附件是否立即禁止新签发下载链接（默认建议：禁止）。
3. 群成员退群/被踢后是否继续允许下载历史附件（默认跟随 `ConversationPermissionService` 实时策略：拒绝）。
4. 头像是否使用独立公开 Bucket / CDN 缓存策略，与私密聊天附件隔离。
5. 未引用孤儿对象的保留宽限期（默认 24 小时）及历史消息超期后物理对象的保留周期。

# postdepot ARCH（事实快照）

> 包裹仓（媒体对象管理与异步加工服务）。详细设计见 `server/docs/architecture/MEDIA_STORAGE.md`。

## 1. 模块边界

- **入口类**：`com.cheeseocean.im.postdepot.PostDepot`（`application-postdepot.yml` / `modules/postdepot.yml`）
- **暴露端口**：Management `19086`（Netty）/ Dubbo `20886`（无业务 HTTP 端口）
- **存储域**：`cheeseim.storage.enabled-domains: business`（复用主存储的 `im_media_object` 与 `im_media_upload_session` 表）
- **对象存储装配**：编译期仅依赖 `common-api` 与 `common-core` 对象存储 SPI（`ObjectStorageProvider`），运行期经 `runtimeOnly` 装配 `object-storage-s3` / `object-storage-local`

## 2. 核心组件

| 组件 | 路径 | 职责 |
| --- | --- | --- |
| `MediaServiceImpl` | `service/MediaServiceImpl.java` | 导出 `@DubboService MediaService`，承接上传会话创建、分片授权、完成确认、短期 `attachmentToken` 签发与批量下载 URL 授权 |
| `ImConversationMediaAccessAuthorizer` | `service/ImConversationMediaAccessAuthorizer.java` | 联合 `postmaster` 附件归属/撤回态快照与 `postbook` 会话权限，对媒体下载执行 fail-closed 鉴权 |
| `MagicBytesDetector` | `service/MagicBytesDetector.java` | 读取对象头部魔数校验真实 MIME 类型，防止伪造 `Content-Type` |
| `MediaTaskWorkerService` | `service/MediaTaskWorkerService.java` | 租约化异步媒体加工 worker（驱动 `ImageThumbnailGenerator` 生成受控尺寸缩略图并指数退避重试） |
| `MediaOrphanCleanupService` | `service/MediaOrphanCleanupService.java` | 定时清理超期未引用与失败/过期对象（先删对象存储再置 `DELETED`） |
| `MediaReconciliationService` | `service/MediaReconciliationService.java` | 对账清理残留分片会话与孤立对象状态 |
| `MediaBackgroundScheduler` | `service/MediaBackgroundScheduler.java` | 统一驱动 worker、对账与孤儿清理定时任务（`DistributedLeaseLock` 互斥） |

## 3. 架构红线

- 不在生产链路中代理大文件字节流，全部通过短期预签名 URL 由客户端直传/直下对象存储；
- 源码禁止直接 import `com.cheeseocean.im.objectstorage.*` 或云厂商 SDK（由 `verifyObjectStorageArchitectureBoundary` 校验）；
- 源码禁止使用 `@Transactional`，数据库事务统一经 `PersistenceTransactionExecutor` 执行。

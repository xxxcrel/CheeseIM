package com.cheeseocean.im.common.api.media;

import java.util.List;

/**
 * 媒体管理跨服务 RPC 契约，由 {@code media-server} 导出、{@code api-server} 消费。
 *
 * @author xxxcrel
 */
public interface MediaService {

    /**
     * 创建媒体对象与上传会话，并返回短期直传或分片上传计划。
     */
    MediaUploadPlanResult createUpload(MediaCreateUploadCommand command);

    /**
     * 按需为 Multipart 上传会话签发指定分片号列表的上传授权（单次上限由服务端配置约束）。
     */
    List<MediaUploadPartGrant> createUploadPartGrants(
            String tenantId,
            String requesterUserId,
            String uploadId,
            List<Integer> partNumbers);

    /**
     * 幂等完成上传，校验对象存在性、实际大小与 Magic Bytes，返回可用媒体信息与短期 {@code attachmentToken}。
     */
    MediaCompleteUploadResult completeUpload(
            String tenantId,
            String requesterUserId,
            String uploadId,
            List<MediaCompletedPartInput> parts);

    /**
     * 主动取消尚未完成的上传会话并中止底层分片上传。
     */
    void abortUpload(String tenantId, String requesterUserId, String uploadId);

    /**
     * 鉴权并查询媒体对象信息。
     */
    MediaObjectInfo getMediaObject(String tenantId, String requesterUserId, String mediaId);

    /**
     * 鉴权并签发单条短期下载授权（默认下载原图/原文件）。
     */
    MediaDownloadGrantResult createDownloadGrant(String tenantId, String requesterUserId, String mediaId);

    /**
     * 鉴权并签发指定衍生版本（如 {@link MediaVariantType#THUMBNAIL}）的短期下载授权；
     * 若衍生版本尚未就绪则自动回退到原始对象，避免异步处理窗口阻塞客户端展示。
     */
    default MediaDownloadGrantResult createDownloadGrant(
            String tenantId,
            String requesterUserId,
            String mediaId,
            MediaVariantType variantType) {
        return createDownloadGrant(tenantId, requesterUserId, mediaId);
    }

    /**
     * 批量鉴权并签发短期下载授权（强制有界，避免聊天窗首屏触发用户限流）。
     */
    List<MediaDownloadGrantResult> createDownloadGrants(
            String tenantId,
            String requesterUserId,
            List<String> mediaIds);

    /**
     * 批量鉴权并签发指定衍生版本的短期下载授权；单条未就绪时自动回退至原始对象。
     */
    default List<MediaDownloadGrantResult> createDownloadGrants(
            String tenantId,
            String requesterUserId,
            List<String> mediaIds,
            MediaVariantType variantType) {
        return createDownloadGrants(tenantId, requesterUserId, mediaIds);
    }

    /**
     * 校验归属并删除媒体对象（仅允许上传者删除未绑定或授权删除的资源）。
     */
    void deleteMedia(String tenantId, String requesterUserId, String mediaId);
}

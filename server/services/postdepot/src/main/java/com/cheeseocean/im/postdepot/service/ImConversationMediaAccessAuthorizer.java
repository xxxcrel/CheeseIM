package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postdepot.config.MediaProperties;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 IM 会话实时权限与撤回态的双段媒体下载鉴权器：
 * <ol>
 *   <li>头像（{@link MediaType#AVATAR}）对已认证用户放行；</li>
 *   <li>批量向 {@code postmaster} 查询 {@code im_attachment_metadata} 与撤回态（{@code im_message_mutation}）；</li>
 *   <li>未绑定任何消息的附件仅允许上传者本人预览；已撤回且开启拦截策略的附件拒绝签发下载链接；</li>
 *   <li>已绑定会话的附件实时调用 {@code business} {@link ConversationPermissionService} 校验单聊参与者/当前群成员权限，
 *       不缓存正授权，下游异常一律 fail-closed 拒绝。</li>
 * </ol>
 *
 * @author xxxcrel
 */
public class ImConversationMediaAccessAuthorizer implements MediaAccessAuthorizer {

    private final MessageHistoryQueryService historyQueryService;
    private final ConversationPermissionService conversationPermissionService;
    private final MediaProperties mediaProperties;

    public ImConversationMediaAccessAuthorizer(
            MessageHistoryQueryService historyQueryService,
            ConversationPermissionService conversationPermissionService,
            MediaProperties mediaProperties) {
        this.historyQueryService = historyQueryService;
        this.conversationPermissionService = conversationPermissionService;
        this.mediaProperties = mediaProperties == null ? new MediaProperties() : mediaProperties;
    }

    @Override
    public Map<String, Boolean> authorizeBatch(
            String tenantId,
            String requesterUserId,
            Collection<MediaObject> mediaObjects) {
        if (mediaObjects == null || mediaObjects.isEmpty()) {
            return Map.of();
        }
        Map<String, Boolean> decisions = new LinkedHashMap<>(mediaObjects.size());
        if (requesterUserId == null || requesterUserId.isBlank()) {
            for (MediaObject obj : mediaObjects) {
                decisions.put(obj.getMediaId(), false);
            }
            return decisions;
        }
        String normalizedUser = requesterUserId.trim();
        List<MediaObject> attachmentCandidates = new ArrayList<>();
        for (MediaObject obj : mediaObjects) {
            if (obj.getMediaType() == MediaType.AVATAR) {
                decisions.put(obj.getMediaId(), true);
            } else {
                decisions.put(obj.getMediaId(), false);
                attachmentCandidates.add(obj);
            }
        }
        if (attachmentCandidates.isEmpty()) {
            return decisions;
        }
        if (historyQueryService == null || conversationPermissionService == null) {
            CommonLoggers.POSTDEPOT.warn("Media attachment authorizer missing history or permission provider; fail-closed");
            return decisions;
        }

        List<String> attachmentIds = attachmentCandidates.stream()
                .map(MediaObject::getMediaId)
                .toList();
        Map<String, AttachmentAccessInfo> attachmentInfos;
        try {
            Map<String, AttachmentAccessInfo> queried = historyQueryService.findAttachmentAccessInfos(attachmentIds);
            attachmentInfos = queried == null ? Map.of() : queried;
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Failed to query attachment access metadata from postmaster; fail-closed", ex);
            return decisions;
        }

        Set<String> conversationsToCheck = new LinkedHashSet<>();
        Map<String, String> mediaToConversation = new HashMap<>();
        boolean blockRevoked = mediaProperties.getDownload().isBlockRevokedAttachments();

        for (MediaObject obj : attachmentCandidates) {
            String mediaId = obj.getMediaId();
            AttachmentAccessInfo info = attachmentInfos.get(mediaId);
            if (info == null || info.getConversationId() == null || info.getConversationId().isBlank()) {
                // 尚未绑定历史消息（上传后发送前预览）：仅允许上传者本人访问。
                decisions.put(mediaId, normalizedUser.equals(obj.getOwnerId()));
                continue;
            }
            if (blockRevoked && info.isRevoked()) {
                decisions.put(mediaId, false);
                continue;
            }
            mediaToConversation.put(mediaId, info.getConversationId());
            conversationsToCheck.add(info.getConversationId());
        }

        if (conversationsToCheck.isEmpty()) {
            return decisions;
        }

        Map<String, Boolean> conversationPermissions = new HashMap<>(conversationsToCheck.size());
        for (String conversationId : conversationsToCheck) {
            conversationPermissions.put(conversationId, checkConversationPermission(tenantId, normalizedUser, conversationId));
        }

        for (Map.Entry<String, String> entry : mediaToConversation.entrySet()) {
            decisions.put(entry.getKey(), Boolean.TRUE.equals(conversationPermissions.get(entry.getValue())));
        }
        return decisions;
    }

    private boolean checkConversationPermission(String tenantId, String userId, String conversationId) {
        ConversationPermissionRequest request = new ConversationPermissionRequest();
        request.setTenantId(tenantId);
        request.setUserId(userId);
        request.setConversationId(conversationId);
        try {
            PermissionCheckResult result = conversationPermissionService.check(request);
            return result != null && result.isAllowed();
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn(
                    "ConversationPermissionService check failed for userId={}, conversationId={}; fail-closed",
                    userId, conversationId, ex);
            return false;
        }
    }
}

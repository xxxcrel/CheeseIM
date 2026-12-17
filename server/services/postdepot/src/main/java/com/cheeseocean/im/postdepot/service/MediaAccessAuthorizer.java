package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.core.business.model.MediaObject;

import java.util.Collection;
import java.util.Map;

/**
 * 媒体访问权限判定扩展点。
 *
 * <p>Phase 3 默认按“头像公开 + 上传者本人访问”放行；Phase 4 将无侵入接入
 * {@code postmaster}（{@code im_attachment_metadata} + {@code im_message_mutation} 撤回态）与
 * {@code business}（{@code ConversationPermissionService} 实时会话成员权限）。</p>
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface MediaAccessAuthorizer {

    /**
     * 批量判定 {@code requesterUserId} 对给定媒体对象集合的读取权限，返回 {@code mediaId -> 是否允许}。
     */
    Map<String, Boolean> authorizeBatch(String tenantId, String requesterUserId, Collection<MediaObject> mediaObjects);
}

package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.core.business.model.MediaObject;

import java.util.Collection;
import java.util.Map;

/**
 * 媒体访问权限判定扩展点。
 *
 * <p>默认由 {@code MediaServerConfiguration} 装配 {@link ImConversationMediaAccessAuthorizer}：
 * 头像对已认证用户放行；未绑定消息的附件仅允许上传者本人预览；已绑定会话的附件批量向
 * {@code postmaster} 查询 {@code im_attachment_metadata} 与撤回态（{@code im_message_mutation}），
 * 并实时调用 {@code ConversationPermissionService} 校验会话成员权限；依赖缺失或下游异常一律 fail-closed 拒绝。</p>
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

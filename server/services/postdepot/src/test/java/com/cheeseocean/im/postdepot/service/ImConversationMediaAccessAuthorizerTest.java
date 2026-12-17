package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ImConversationMediaAccessAuthorizerTest {

    @Test
    void shouldAuthorizeAvatarParticipantAndUnboundOwnerWhileBlockingRevokedAndNonMembers() {
        MessageHistoryQueryService historyService = mock(MessageHistoryQueryService.class);
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);
        MediaProperties props = new MediaProperties();

        ImConversationMediaAccessAuthorizer authorizer = new ImConversationMediaAccessAuthorizer(
                historyService, permissionService, props);

        MediaObject avatar = media("med_avatar", "alice", MediaType.AVATAR);
        MediaObject allowedImg = media("med_allowed", "alice", MediaType.IMAGE);
        MediaObject deniedGroupFile = media("med_denied", "alice", MediaType.FILE);
        MediaObject revokedImg = media("med_revoked", "alice", MediaType.IMAGE);
        MediaObject unboundMine = media("med_unbound_bob", "bob", MediaType.IMAGE);
        MediaObject unboundOther = media("med_unbound_alice", "alice", MediaType.IMAGE);

        when(historyService.findAttachmentAccessInfos(List.of(
                "med_allowed", "med_denied", "med_revoked", "med_unbound_bob", "med_unbound_alice")))
                .thenReturn(Map.of(
                        "med_allowed", accessInfo("med_allowed", "s:alice:bob", "srv-1", false),
                        "med_denied", accessInfo("med_denied", "g:secret-group", "srv-2", false),
                        "med_revoked", accessInfo("med_revoked", "s:alice:bob", "srv-3", true)));

        when(permissionService.check(any(ConversationPermissionRequest.class))).thenAnswer(inv -> {
            ConversationPermissionRequest req = inv.getArgument(0);
            return "s:alice:bob".equals(req.getConversationId())
                    ? PermissionCheckResult.allow()
                    : PermissionCheckResult.deny("CONVERSATION_ACCESS_DENIED", "denied");
        });

        Map<String, Boolean> result = authorizer.authorizeBatch(
                "default",
                "bob",
                List.of(avatar, allowedImg, deniedGroupFile, revokedImg, unboundMine, unboundOther));

        assertThat(result.get("med_avatar")).isTrue();
        assertThat(result.get("med_allowed")).isTrue();
        assertThat(result.get("med_denied")).isFalse();
        assertThat(result.get("med_revoked")).isFalse();
        assertThat(result.get("med_unbound_bob")).isTrue();
        assertThat(result.get("med_unbound_alice")).isFalse();
    }

    @Test
    void shouldFailClosedWhenDownstreamPermissionOrHistoryThrows() {
        MessageHistoryQueryService historyService = mock(MessageHistoryQueryService.class);
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);
        ImConversationMediaAccessAuthorizer authorizer = new ImConversationMediaAccessAuthorizer(
                historyService, permissionService, new MediaProperties());

        MediaObject img = media("med_1", "alice", MediaType.IMAGE);
        when(historyService.findAttachmentAccessInfos(List.of("med_1")))
                .thenThrow(new RuntimeException("postmaster unavailable"));

        Map<String, Boolean> decisions = authorizer.authorizeBatch("default", "bob", List.of(img));
        assertThat(decisions.get("med_1")).isFalse();
    }

    private static MediaObject media(String id, String ownerId, MediaType type) {
        MediaObject obj = new MediaObject();
        obj.setMediaId(id);
        obj.setOwnerId(ownerId);
        obj.setMediaType(type);
        return obj;
    }

    private static AttachmentAccessInfo accessInfo(String id, String convId, String msgId, boolean revoked) {
        AttachmentAccessInfo info = new AttachmentAccessInfo();
        info.setAttachmentId(id);
        info.setConversationId(convId);
        info.setServerMsgId(msgId);
        info.setRevoked(revoked);
        return info;
    }
}

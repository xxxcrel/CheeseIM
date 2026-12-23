package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaHistoryIntegrationTest {

    @Test
    void messagePreviewResolverShouldFormatAttachmentTypesCleanly() {
        MessagePreviewResolver resolver = new MessagePreviewResolver();

        MessageSlot imgSlot = new MessageSlot();
        imgSlot.setContentType(ContentType.IMAGE.getCode());
        imgSlot.setContent("{\"attachmentId\":\"med_1\"}".getBytes(StandardCharsets.UTF_8));
        MessagePreviewResolver.Preview imgPreview = resolver.resolve(imgSlot, "bob");
        assertThat(imgPreview.type()).isEqualTo(MessagePreviewType.IMAGE);
        assertThat(imgPreview.text()).isEqualTo("[Image]");

        MessageSlot fileSlot = new MessageSlot();
        fileSlot.setContentType(ContentType.FILE.getCode());
        fileSlot.setContent("{\"attachmentId\":\"med_2\",\"fileName\":\"architecture-v1.pdf\"}".getBytes(StandardCharsets.UTF_8));
        MessagePreviewResolver.Preview filePreview = resolver.resolve(fileSlot, "bob");
        assertThat(filePreview.type()).isEqualTo(MessagePreviewType.FILE);
        assertThat(filePreview.text()).isEqualTo("[File] architecture-v1.pdf");

        MessageSlot voiceSlot = new MessageSlot();
        voiceSlot.setContentType(ContentType.VOICE.getCode());
        voiceSlot.setContent("{\"attachmentId\":\"med_3\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(resolver.resolve(voiceSlot, "bob"))
                .isEqualTo(new MessagePreviewResolver.Preview("[Voice]", MessagePreviewType.VOICE));

        MessageSlot videoSlot = new MessageSlot();
        videoSlot.setContentType(ContentType.VIDEO.getCode());
        videoSlot.setContent("{\"attachmentId\":\"med_4\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(resolver.resolve(videoSlot, "bob"))
                .isEqualTo(new MessagePreviewResolver.Preview("[Video]", MessagePreviewType.VIDEO));

        MessageSlot systemSlot = new MessageSlot();
        systemSlot.setContentType(ContentType.SYSTEM_NOTIFY.getCode());
        assertThat(resolver.resolve(systemSlot, "bob"))
                .isEqualTo(new MessagePreviewResolver.Preview("System notification", MessagePreviewType.SYSTEM));

        MessageSlot revokeSlot = new MessageSlot();
        revokeSlot.setContentType(ContentType.REVOKE_NOTIFY.getCode());
        revokeSlot.setSenderId("alice");
        assertThat(resolver.resolve(revokeSlot, "alice"))
                .isEqualTo(new MessagePreviewResolver.Preview("You recalled a message", MessagePreviewType.REVOKE));
        assertThat(resolver.resolve(revokeSlot, "bob"))
                .isEqualTo(new MessagePreviewResolver.Preview("Recalled a message", MessagePreviewType.REVOKE));
    }

    @Test
    void historyQueryServiceShouldBatchLookupAttachmentAccessAndRevokeStatus() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, new MessagePreviewResolver());

        AttachmentMetadata activeMeta = new AttachmentMetadata();
        activeMeta.setId("med_active");
        activeMeta.setConversationId("s:alice:bob");
        activeMeta.setServerMsgId("srv-1");
        activeMeta.setSenderId("alice");
        activeMeta.setContentType(ContentType.IMAGE.getCode());

        AttachmentMetadata revokedMeta = new AttachmentMetadata();
        revokedMeta.setId("med_revoked");
        revokedMeta.setConversationId("g:grp-1");
        revokedMeta.setServerMsgId("srv-2");
        revokedMeta.setSenderId("alice");
        revokedMeta.setContentType(ContentType.FILE.getCode());

        when(repo.findAttachmentMetadataBatch(List.of("med_active", "med_revoked", "med_unbound")))
                .thenReturn(Map.of("med_active", activeMeta, "med_revoked", revokedMeta));

        MessageMutation revokeMutation = new MessageMutation();
        revokeMutation.setServerMsgId("srv-2");
        when(repo.findRevokedMutations(List.of("srv-1", "srv-2"))).thenReturn(List.of(revokeMutation));

        Map<String, AttachmentAccessInfo> infos = service.findAttachmentAccessInfos(
                List.of("med_active", "med_revoked", "med_unbound"));

        assertThat(infos).containsOnlyKeys("med_active", "med_revoked");
        assertThat(infos.get("med_active").getConversationId()).isEqualTo("s:alice:bob");
        assertThat(infos.get("med_active").isRevoked()).isFalse();
        assertThat(infos.get("med_revoked").getConversationId()).isEqualTo("g:grp-1");
        assertThat(infos.get("med_revoked").isRevoked()).isTrue();
    }
}

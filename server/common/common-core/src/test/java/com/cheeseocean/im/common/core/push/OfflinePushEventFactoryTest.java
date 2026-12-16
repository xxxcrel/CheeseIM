package com.cheeseocean.im.common.core.push;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class OfflinePushEventFactoryTest {

    private final OfflinePushEventFactory factory = new OfflinePushEventFactory();

    @Test
    void shouldRenderFriendlySummariesForAttachmentMessagesInsteadOfRawJson() {
        OfflinePushEvent imageEvent = factory.create(
                "bob",
                message(ContentType.IMAGE, "{\"attachmentId\":\"med_1\",\"mimeType\":\"image/png\"}"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(imageEvent.getContent()).isEqualTo("[图片]");

        OfflinePushEvent voiceEvent = factory.create(
                "bob",
                message(ContentType.VOICE, "{\"attachmentId\":\"med_2\"}"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(voiceEvent.getContent()).isEqualTo("[语音]");

        OfflinePushEvent videoEvent = factory.create(
                "bob",
                message(ContentType.VIDEO, "{\"attachmentId\":\"med_3\"}"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(videoEvent.getContent()).isEqualTo("[视频]");

        OfflinePushEvent fileEvent = factory.create(
                "bob",
                message(ContentType.FILE, "{\"attachmentId\":\"med_4\",\"fileName\":\"quarterly-report.pdf\"}"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(fileEvent.getContent()).isEqualTo("[文件] quarterly-report.pdf");

        OfflinePushEvent plainFileEvent = factory.create(
                "bob",
                message(ContentType.FILE, "{\"attachmentId\":\"med_5\"}"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(plainFileEvent.getContent()).isEqualTo("[文件]");

        OfflinePushEvent textEvent = factory.create(
                "bob",
                message(ContentType.TEXT, "Hello Bob"),
                OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThat(textEvent.getContent()).isEqualTo("Hello Bob");
    }

    private static Message message(ContentType contentType, String content) {
        Message msg = new Message();
        msg.setSenderId("alice");
        msg.setReceiverId("bob");
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(contentType);
        msg.setContent(content.getBytes(StandardCharsets.UTF_8));
        msg.setServerMsgId("srv-1");
        msg.setSeq(1L);
        return msg;
    }
}

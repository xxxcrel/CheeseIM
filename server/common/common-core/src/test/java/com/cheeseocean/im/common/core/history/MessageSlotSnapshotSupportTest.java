package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.message.OfflinePushInfo;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link MessageSlotSnapshotSupport} 快照解释、防御性拷贝与入口字段保护契约测试。
 *
 * @author xxxcrel
 */
class MessageSlotSnapshotSupportTest {

    private static final byte[] NON_UTF8_BYTES = new byte[]{
            (byte) 0xFF, 0x00, (byte) 0xFE, 0x01, (byte) 0x80, (byte) 0xC3, 0x28
    };

    @Test
    void toMessageShouldPreserveNonUtf8BytesAndDefensivelyCopyMutableFields() {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(7L);
        slot.setClientMsgId("c-7");
        slot.setServerMsgId("s-7");
        slot.setSenderId("u1");
        slot.setSenderName("Alice");
        slot.setReceiverId("u2");
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent(NON_UTF8_BYTES.clone());
        slot.setSendTime(1_000L);
        slot.setCreateTime(2_000L);
        slot.setStatus(MessageStatus.ACCEPTED.getCode());
        slot.setPlatformType(PlatformType.IOS.getCode());
        slot.setUniqueId("uniq-7");
        slot.setSource(MessageSource.USER.getCode());
        slot.setMembershipVersion(3L);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedUnreadCount(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(true);
        options.setNotification(false);
        slot.setOptions(options);
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("k1", "v1");
        slot.setAttributes(attrs);

        Message msg = MessageSlotSnapshotSupport.toMessage(slot);

        assertThat(msg.getReceiverId()).isEqualTo("u2");
        assertThat(msg.getContent()).isEqualTo(NON_UTF8_BYTES);
        assertThat(msg.getChatType()).isEqualTo(ChatType.PRIVATE);
        assertThat(msg.getContentType()).isEqualTo(ContentType.TEXT);
        assertThat(msg.getStatus()).isEqualTo(MessageStatus.ACCEPTED);
        assertThat(msg.getPlatformType()).isEqualTo(PlatformType.IOS);
        assertThat(msg.getSource()).isEqualTo(MessageSource.USER);
        assertThat(msg.getMembershipVersion()).isEqualTo(3L);

        // 修改返回消息的可变字段不得污染原快照。
        msg.getContent()[0] = 0x11;
        msg.getOptions().setNeedOfflinePush(false);
        msg.getAttributes().put("k2", "v2");

        assertThat(slot.contentBytes()).isEqualTo(NON_UTF8_BYTES);
        assertThat(slot.getOptions().getNeedOfflinePush()).isTrue();
        assertThat(slot.getAttributes()).containsExactly(Map.entry("k1", "v1"));
    }

    @Test
    void toMessageShouldSupportLegacyStringAndIgnoreUnknownContentAndEnums() {
        MessageSlot stringSlot = new MessageSlot();
        stringSlot.setContent("legacy-utf8");
        stringSlot.setSessionType(9999);
        stringSlot.setContentType(9999);
        stringSlot.setStatus(9999);
        stringSlot.setPlatformType(9999);
        stringSlot.setSource(9999);

        Message stringMsg = MessageSlotSnapshotSupport.toMessage(stringSlot);
        assertThat(stringMsg.getContent()).isEqualTo("legacy-utf8".getBytes(StandardCharsets.UTF_8));
        assertThat(stringMsg.getChatType()).isNull();
        assertThat(stringMsg.getContentType()).isNull();
        assertThat(stringMsg.getStatus()).isNull();
        assertThat(stringMsg.getPlatformType()).isEqualTo(PlatformType.UNKNOWN);
        assertThat(stringMsg.getSource()).isNull();

        MessageSlot unknownContentSlot = new MessageSlot();
        unknownContentSlot.setContent(12345);
        assertThat(MessageSlotSnapshotSupport.toMessage(unknownContentSlot).getContent()).isNull();
        assertThat(unknownContentSlot.contentBytes()).isNull();
    }

    @Test
    void applySnapshotForReplayShouldPreserveEntryOnlyFieldsAndAvoidNullOverwrite() {
        Message target = new Message();
        target.setServerMsgId("committed-srv");
        target.setSeq(42L);
        target.setSendTime(5_000L);
        target.setCreateTime(5_000L);
        target.setConversationId("g:crew");
        target.setMembershipVersion(9L);
        target.setGatewayRecvAtMs(123_456L);
        target.setPayloadFingerprint("fp-entry");
        target.setSenderAvatar("https://cdn/avatar.png");
        OfflinePushInfo pushInfo = new OfflinePushInfo();
        pushInfo.setTitle("entry-title");
        target.setOfflinePushInfo(pushInfo);
        target.setReceiverId("orig-receiver");
        target.setGroupId("crew");
        target.setChatType(ChatType.GROUP);
        target.setContentType(ContentType.TEXT);
        target.setContent("entry".getBytes(StandardCharsets.UTF_8));

        MessageSlot snapshot = new MessageSlot();
        snapshot.setSenderName("Bob");
        snapshot.setReceiverId("   ");
        snapshot.setGroupId(null);
        snapshot.setSessionType(9999);
        snapshot.setContentType(ContentType.TEXT.getCode());
        snapshot.setContent(NON_UTF8_BYTES.clone());
        MessageOptions snapshotOptions = new MessageOptions();
        snapshotOptions.setNeedOfflinePush(true);
        snapshot.setOptions(snapshotOptions);
        Map<String, String> snapshotAttrs = new LinkedHashMap<>();
        snapshotAttrs.put("trace", "t1");
        snapshot.setAttributes(snapshotAttrs);

        MessageSlotSnapshotSupport.applySnapshotForReplay(target, snapshot);

        // 入口专有字段与已提交身份不得被快照覆盖。
        assertThat(target.getGatewayRecvAtMs()).isEqualTo(123_456L);
        assertThat(target.getPayloadFingerprint()).isEqualTo("fp-entry");
        assertThat(target.getSenderAvatar()).isEqualTo("https://cdn/avatar.png");
        assertThat(target.getOfflinePushInfo()).isSameAs(pushInfo);
        assertThat(target.getServerMsgId()).isEqualTo("committed-srv");
        assertThat(target.getSeq()).isEqualTo(42L);
        assertThat(target.getSendTime()).isEqualTo(5_000L);
        assertThat(target.getCreateTime()).isEqualTo(5_000L);
        assertThat(target.getConversationId()).isEqualTo("g:crew");
        assertThat(target.getMembershipVersion()).isEqualTo(9L);

        // 快照空值/非法枚举不覆盖已有字段。
        assertThat(target.getReceiverId()).isEqualTo("orig-receiver");
        assertThat(target.getGroupId()).isEqualTo("crew");
        assertThat(target.getChatType()).isEqualTo(ChatType.GROUP);

        // 快照有效字段正确恢复并执行防御性拷贝。
        assertThat(target.getSenderNickName()).isEqualTo("Bob");
        assertThat(target.getContent()).isEqualTo(NON_UTF8_BYTES);
        assertThat(target.getOptions().getNeedOfflinePush()).isTrue();
        assertThat(target.getAttributes()).containsExactly(Map.entry("trace", "t1"));

        target.getContent()[0] = 0x22;
        target.getOptions().setNeedOfflinePush(false);
        target.getAttributes().put("trace", "mutated");

        assertThat(snapshot.contentBytes()).isEqualTo(NON_UTF8_BYTES);
        assertThat(snapshot.getOptions().getNeedOfflinePush()).isTrue();
        assertThat(snapshot.getAttributes()).containsExactly(Map.entry("trace", "t1"));
    }
}

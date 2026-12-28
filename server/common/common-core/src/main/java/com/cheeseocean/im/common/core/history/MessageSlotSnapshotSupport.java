package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.history.model.MessageSlot;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * {@link MessageSlot} 与 {@link Message} 之间的唯一共享快照解释与防御性拷贝规则。
 *
 * <p>集中维护查询重建（{@link #toMessage}）与入站重放恢复（{@link #applySnapshotForReplay}）的字段语义：
 * <ul>
 *   <li>收件人仅读取规范字段 {@code receiverId}，不再回退遗留别名；</li>
 *   <li>对可变字段 {@code byte[] content}、{@link MessageOptions} 与 {@code Map<String, String> attributes}
 *       执行防御性拷贝，避免跨异步边界或返回对象修改污染共享快照；</li>
 *   <li>重放恢复显式保留入口专有字段（如 {@code gatewayRecvAtMs}、{@code payloadFingerprint}、
 *       {@code offlinePushInfo}、{@code senderAvatar}），禁止快照空值或未知枚举覆盖既有值。</li>
 * </ul></p>
 *
 * @author xxxcrel
 */
public final class MessageSlotSnapshotSupport {

    private MessageSlotSnapshotSupport() {
    }

    /**
     * 将已提交历史槽位构造为新的 {@link Message}（用于历史查询/同步补拉），可变字段均做防御性拷贝。
     */
    public static Message toMessage(MessageSlot slot) {
        if (slot == null) {
            return null;
        }
        Message message = new Message();
        message.setSeq(slot.getSeq());
        message.setClientMsgId(slot.getClientMsgId());
        message.setServerMsgId(slot.getServerMsgId());
        message.setSenderId(slot.getSenderId());
        message.setSenderNickName(slot.getSenderName());
        message.setReceiverId(slot.getReceiverId());
        message.setGroupId(slot.getGroupId());
        message.setChatType(fromCode(slot.getSessionType(), ChatType::fromCode));
        message.setContentType(fromCode(slot.getContentType(), ContentType::fromCode));
        message.setContent(copyContentBytes(slot.getContent()));
        message.setSendTime(slot.getSendTime());
        message.setCreateTime(slot.getCreateTime());
        message.setStatus(fromCode(slot.getStatus(), MessageStatus::fromCode));
        message.setPlatformType(fromCode(slot.getPlatformType(), PlatformType::fromCode));
        message.setUniqueId(slot.getUniqueId());
        message.setSource(fromCode(slot.getSource(), MessageSource::fromCode));
        message.setMembershipVersion(slot.getMembershipVersion());
        message.setOptions(copyOptions(slot.getOptions()));
        message.setAttributes(copyAttributes(slot.getAttributes()));
        return message;
    }

    /**
     * 在入站重放路径上将已提交快照恢复到目标 {@link Message}。
     *
     * <p>调用方须先从 {@link HistoryCommitResult} 写入权威提交身份与时间（{@code serverMsgId}、
     * {@code seq}、{@code sendTime}、{@code createTime}、{@code conversationId}、{@code membershipVersion}）；
     * 本方法不修改这些字段，也不覆盖入口专有字段（{@code gatewayRecvAtMs}、{@code payloadFingerprint}、
     * {@code offlinePushInfo}、{@code senderAvatar}）。</p>
     */
    public static void applySnapshotForReplay(Message target, MessageSlot snapshot) {
        if (target == null || snapshot == null) {
            return;
        }
        if (snapshot.getSenderName() != null) {
            target.setSenderNickName(snapshot.getSenderName());
        }
        if (!isBlank(snapshot.getReceiverId())) {
            target.setReceiverId(snapshot.getReceiverId());
        }
        if (!isBlank(snapshot.getGroupId())) {
            target.setGroupId(snapshot.getGroupId());
        }
        if (snapshot.getSessionType() != null) {
            ChatType chatType = fromCode(snapshot.getSessionType(), ChatType::fromCode);
            if (chatType != null) {
                target.setChatType(chatType);
            }
        }
        if (snapshot.getContentType() != null) {
            ContentType contentType = fromCode(snapshot.getContentType(), ContentType::fromCode);
            if (contentType != null) {
                target.setContentType(contentType);
            }
        }
        byte[] content = copyContentBytes(snapshot.getContent());
        if (content != null) {
            target.setContent(content);
        }
        if (snapshot.getStatus() != null) {
            MessageStatus status = fromCode(snapshot.getStatus(), MessageStatus::fromCode);
            if (status != null) {
                target.setStatus(status);
            }
        }
        if (snapshot.getPlatformType() != null) {
            PlatformType platformType = fromCode(snapshot.getPlatformType(), PlatformType::fromCode);
            if (platformType != null) {
                target.setPlatformType(platformType);
            }
        }
        if (snapshot.getUniqueId() != null) {
            target.setUniqueId(snapshot.getUniqueId());
        }
        if (snapshot.getSource() != null) {
            MessageSource source = fromCode(snapshot.getSource(), MessageSource::fromCode);
            if (source != null) {
                target.setSource(source);
            }
        }
        if (snapshot.getOptions() != null) {
            target.setOptions(copyOptions(snapshot.getOptions()));
        }
        if (snapshot.getAttributes() != null) {
            target.setAttributes(copyAttributes(snapshot.getAttributes()));
        }
    }

    /**
     * 深拷贝 {@link MessageOptions}；源对象为 {@code null} 时返回 {@code null}。
     */
    public static MessageOptions copyOptions(MessageOptions source) {
        if (source == null) {
            return null;
        }
        MessageOptions copy = new MessageOptions();
        copy.setNeedHistory(source.getNeedHistory());
        copy.setNeedUnreadCount(source.getNeedUnreadCount());
        copy.setNeedOnlinePush(source.getNeedOnlinePush());
        copy.setNeedOfflinePush(source.getNeedOfflinePush());
        copy.setNotification(source.getNotification());
        return copy;
    }

    /**
     * 深拷贝 {@link MessageOptions}；源对象为 {@code null} 时返回空默认实例。
     */
    public static MessageOptions copyOptionsOrDefault(MessageOptions source) {
        MessageOptions copy = copyOptions(source);
        return copy == null ? new MessageOptions() : copy;
    }

    /**
     * 复制消息属性表；源对象为 {@code null} 时返回空 {@link LinkedHashMap}。
     */
    public static Map<String, String> copyAttributes(Map<String, String> source) {
        return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
    }

    /**
     * 将槽位内容规范为防御性拷贝的字节数组；仅支持 {@code byte[]} 与遗留 {@code String}（UTF-8）。
     * BSON {@code Binary} 等存储专用类型必须在存储适配器边界解码，不得流入此层。
     */
    public static byte[] copyContentBytes(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return bytes.clone();
        }
        if (value instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }

    /**
     * 安全解析持久化枚举码；空值或非法码返回 {@code null}。
     */
    public static <T> T fromCode(Integer code, IntFunction<T> mapper) {
        if (code == null || mapper == null) {
            return null;
        }
        try {
            return mapper.apply(code);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

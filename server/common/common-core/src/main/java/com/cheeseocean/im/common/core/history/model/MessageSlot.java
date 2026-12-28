package com.cheeseocean.im.common.core.history.model;

import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import lombok.Data;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 历史块内的消息槽位；是存储端口模型，不耦合具体存储引擎持久化实体。
 *
 * <p>收件人统一使用 {@link #receiverId}；{@link #content} 在磁盘读回边界由适配器规范为 {@code byte[]}
 * （兼容遗留 {@code String} 槽位读路径，但领域层不依赖 BSON/JDBC 专用类型）。</p>
 *
 * @author xxxcrel
 */
@Data
public class MessageSlot {
    private Long seq;
    private String clientMsgId;
    private String serverMsgId;
    private String senderId;
    private String senderName;
    private String receiverId;
    private String groupId;
    private Integer sessionType;
    private Integer contentType;
    private Object content;
    private Long sendTime;
    private Long createTime;
    private Integer status;
    private Integer platformType;
    private String uniqueId;
    private Integer source;
    /** 群消息入站时的成员关系版本；非群会话为 0。 */
    private long membershipVersion;
    private MessageOptions options = new MessageOptions();
    private Map<String, String> attributes = new HashMap<>();

    /**
     * 以防御性拷贝形式返回规范字节载荷；仅支持 {@code byte[]} 与遗留 {@code String}（UTF-8），
     * 其它未知表示返回 {@code null}。
     */
    public byte[] contentBytes() {
        if (content == null) {
            return null;
        }
        if (content instanceof byte[] bytes) {
            return bytes.clone();
        }
        if (content instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }
}

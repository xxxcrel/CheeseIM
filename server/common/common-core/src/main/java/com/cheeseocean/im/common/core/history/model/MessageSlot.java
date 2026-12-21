package com.cheeseocean.im.common.core.history.model;

import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import lombok.Data;

import java.util.HashMap;
import java.util.Map;

/**
 * 历史块内的消息槽位；是存储端口模型，不属于 Mongo Document。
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
    private String recvId;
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
}

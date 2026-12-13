package com.cheeseocean.im.postbox.entity;

import com.cheeseocean.im.common.api.enums.PlatformType;
import lombok.Data;

import java.io.Serializable;
import java.util.Map;

/**
 * 发往第三方推送通道的标准化离线推送载荷。
 *
 * @author xxxcrel
 */
@Data
public class PushMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    private String messageID;
    private String userID;
    private String deviceToken;
    /** 终端平台编码，对应 {@link PlatformType}（1:iOS 2:Android 3:Windows 4:OSX 5:Web 6:MiniWeb 7:Linux 8:CLI）。 */
    private Integer platformID;
    /** 可选推送厂商通道标识（如 APNs / FCM / Huawei / Xiaomi / JPush），用于 Android OEM 精准路由。 */
    private String vendor;
    private String title;
    private String content;
    private String senderID;
    private String senderNickname;
    /** 规范会话 ID（s:/g:/n:/ng:）。 */
    private String conversationID;
    /** 群组 ID，仅群聊（g:）与群通知（ng:）场景携带。 */
    private String groupID;
    /** 会话内消息序列号，供客户端点击推送后按 seq 补拉。 */
    private Long seq;
    /** 会话类型编码，对应 {@code ChatType}（1:单聊, 2:群聊, 3:通知）。 */
    private Integer conversationType;
    /** 消息内容类型编码，对应 {@code ContentType}。 */
    private Integer messageType;
    /** 推送类型编码；为空时默认回退 {@link #messageType}。 */
    private Integer pushType;
    /** 推送优先级（1:低, 2:正常, 3:高）。 */
    private Integer priority;
    private String sound;
    private Integer badge;
    private String category;
    /** 推送过期时间（毫秒时间戳）。 */
    private Long expireTime;
    private Map<String, Object> extras;
    private Long createTime;

    public PushMessage() {
        this.priority = 2;
        this.sound = "default";
        this.badge = 1;
        this.createTime = System.currentTimeMillis();
    }

    public PushMessage(String userID, String title, String content) {
        this();
        this.userID = userID;
        this.title = title;
        this.content = content;
    }

    public PlatformType getPlatformType() {
        return PlatformType.fromCode(platformID);
    }

    public void setPlatformType(PlatformType platformType) {
        this.platformID = platformType == null ? null : platformType.getCode();
    }

    public Integer getPushType() {
        return pushType != null ? pushType : messageType;
    }

    public void setPushType(Integer pushType) {
        this.pushType = pushType;
        if (this.messageType == null) {
            this.messageType = pushType;
        }
    }

    @Override
    public String toString() {
        return "PushMessage{" +
                "messageID='" + messageID + '\'' +
                ", userID='" + userID + '\'' +
                ", platformID=" + platformID +
                ", title='" + title + '\'' +
                ", content='" + content + '\'' +
                ", senderID='" + senderID + '\'' +
                ", conversationID='" + conversationID + '\'' +
                ", conversationType=" + conversationType +
                ", messageType=" + messageType +
                ", priority=" + priority +
                '}';
    }
}

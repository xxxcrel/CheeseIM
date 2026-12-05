package com.cheeseocean.im.postman.entity;

import com.cheeseocean.im.common.api.enums.PlatformType;
import lombok.Data;

import java.io.Serializable;
import java.util.Map;

/**
 * 推送消息类。
 *
 * @author xxxcrel
 */
@Data
public class PushMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 消息ID */
    private String messageID;

    /** 用户ID */
    private String userID;

    /** 设备Token */
    private String deviceToken;

    /** 平台ID（1:iOS, 2:Android, 3:Web, 4:Windows, 5:Mac, 6:Linux） */
    private Integer platformID;

    /** 推送标题 */
    private String title;

    /** 推送内容 */
    private String content;

    /** 发送者ID */
    private String senderID;

    /** 发送者昵称 */
    private String senderNickname;

    /** 规范会话 ID（s:/g:/n:/ng:） */
    private String conversationID;

    /** 群组 ID，仅群聊（g:）与群通知（ng:）场景携带 */
    private String groupID;

    /** 会话内消息序列号，供客户端点击推送后按 seq 补拉 */
    private Long seq;

    /** 会话类型（1:单聊, 2:群聊, 3:通知） */
    private Integer conversationType;

    /** 消息类型（101:文本, 102:图片, 103:语音, 104:视频, 105:文件, 106:位置等） */
    private Integer messageType;

    /** 推送类型，历史代码里与 messageType 混用。 */
    private Integer pushType;

    /** 推送优先级（1:低, 2:正常, 3:高） */
    private Integer priority;

    /** 推送声音 */
    private String sound;

    /** 角标数量 */
    private Integer badge;

    /** 推送类别 */
    private String category;

    /** 推送过期时间（毫秒时间戳） */
    private Long expireTime;

    /** 扩展数据 */
    private Map<String, Object> extras;

    /** 创建时间 */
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

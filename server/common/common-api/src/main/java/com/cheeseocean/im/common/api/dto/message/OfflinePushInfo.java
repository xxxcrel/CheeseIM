package com.cheeseocean.im.common.api.dto.message;

import lombok.Data;

import java.io.Serializable;
import java.util.Map;

/**
 * 离线推送信息。
 *
 * @author xxxcrel
 */
@Data
public class OfflinePushInfo implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 推送标题。 */
    private String title;
    /** 推送摘要描述。 */
    private String desc;
    /** 附加扩展信息。 */
    private String ex;
    /** iOS 推送提示音。 */
    private String iOSPushSound;
    /** 是否计入 iOS 角标。 */
    private Boolean iOSBadgeCount;
    private String signalInfo;

    private Map<String, Object> pushExtras;

    public OfflinePushInfo() {
        this.iOSPushSound = "default";
        this.iOSBadgeCount = true;
    }

    public OfflinePushInfo(String title, String desc) {
        this();
        this.title = title;
        this.desc = desc;
    }
}

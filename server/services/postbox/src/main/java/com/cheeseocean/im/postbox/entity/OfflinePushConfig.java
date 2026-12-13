package com.cheeseocean.im.postbox.entity;

import lombok.Data;

import java.io.Serializable;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * 用户离线推送偏好与每日配额/免打扰时段配置。
 *
 * @author xxxcrel
 */
@Data
public class OfflinePushConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    private String userID;
    private boolean enabled;
    private Integer maxDailyCount;
    private Integer currentDailyCount;
    /** 免打扰开始时间（HH:mm）。 */
    private String quietStartTime;
    /** 免打扰结束时间（HH:mm）。 */
    private String quietEndTime;
    private boolean allowDuringQuietTime;
    private Long lastUpdateTime;

    public OfflinePushConfig() {
        this.enabled = true;
        // 默认不限制每日推送配额（<=0 表示不限）且默认不开启服务端时区免打扰，均由用户显式开启。
        this.maxDailyCount = 0;
        this.currentDailyCount = 0;
        this.quietStartTime = "22:00";
        this.quietEndTime = "08:00";
        this.allowDuringQuietTime = true;
        this.lastUpdateTime = System.currentTimeMillis();
    }

    public OfflinePushConfig(String userID) {
        this();
        this.userID = userID;
    }

    /**
     * 检查是否在免打扰时间。
     */
    public boolean isInQuietTime() {
        if (quietStartTime == null || quietEndTime == null) {
            return false;
        }
        try {
            LocalTime now = LocalTime.now();
            LocalTime startTime = LocalTime.parse(quietStartTime, DateTimeFormatter.ofPattern("HH:mm"));
            LocalTime endTime = LocalTime.parse(quietEndTime, DateTimeFormatter.ofPattern("HH:mm"));
            if (startTime.isAfter(endTime)) {
                return now.isAfter(startTime) || now.isBefore(endTime);
            } else {
                return now.isAfter(startTime) && now.isBefore(endTime);
            }
        } catch (Exception e) {
            return false;
        }
    }
}

package com.cheeseocean.im.postman.entity;

import lombok.Data;

import java.io.Serializable;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * 用户离线推送配置类。
 *
 * @author xxxcrel
 */
@Data
public class OfflinePushConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 用户ID */
    private String userID;

    /** 是否启用离线推送 */
    private boolean enabled;

    /** 每日推送上限 */
    private Integer maxDailyCount;

    /** 当前每日推送计数 */
    private Integer currentDailyCount;

    /** 免打扰开始时间（格式：HH:mm） */
    private String quietStartTime;

    /** 免打扰结束时间（格式：HH:mm） */
    private String quietEndTime;

    /** 免打扰期间是否允许推送 */
    private boolean allowDuringQuietTime;

    /** 最后更新时间 */
    private Long lastUpdateTime;

    public OfflinePushConfig() {
        this.enabled = true;
        this.maxDailyCount = 100;
        this.currentDailyCount = 0;
        this.quietStartTime = "22:00";
        this.quietEndTime = "08:00";
        this.allowDuringQuietTime = false;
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

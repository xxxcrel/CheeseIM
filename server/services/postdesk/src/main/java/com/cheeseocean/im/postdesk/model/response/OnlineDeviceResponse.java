package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 用户当前在线终端设备快照。
 *
 * @author xxxcrel
 */
@Data
public class OnlineDeviceResponse {

    private String deviceId;
    private String sessionId;
    private int platformId;
    private String platformName;
    private String gatewayNode;
    private long connectedAt;
    private long lastActiveTime;
    private boolean current;
}

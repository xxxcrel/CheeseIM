package com.cheeseocean.im.common.api.dto.user;

import lombok.Data;

import java.io.Serializable;

@Data
public class WsTicketPrincipal implements Serializable {

    private String ticket;
    private String userId;
    private String tenantId;
    private String sessionId;
    private String deviceId;
    private String platform;
    private Long tokenVersion;
    private Long expireAt;
    private boolean used;

    public boolean isExpired(long now) {
        return expireAt != null && expireAt <= now;
    }
}

package com.cheeseocean.im.authcenter.auth;

import lombok.Data;

@Data
public class AccessTokenPrincipal {

    private String accessToken;
    private String userId;
    private Integer platformId;
    private String deviceId;
    private String platform;
    private Long expireAt;
    private String sessionId;
    private Long tokenVersion;
}

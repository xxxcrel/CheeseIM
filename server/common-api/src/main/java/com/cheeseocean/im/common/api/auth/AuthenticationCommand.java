package com.cheeseocean.im.common.api.auth;

import lombok.Data;

/** 认证领域命令。 */
@Data
public class AuthenticationCommand {

    private String userId;
    private String identityAssertion;
    private Integer platformId;
    private String deviceId;
    private String clientVersion;
    private String refreshToken;
}

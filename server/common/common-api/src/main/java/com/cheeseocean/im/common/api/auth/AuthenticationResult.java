package com.cheeseocean.im.common.api.auth;

import lombok.Data;

/** 认证领域结果，不含 HTTP 表达。 */
@Data
public class AuthenticationResult {

    private String userId;
    private String sessionId;
    private String accessToken;
    private String refreshToken;
    private Long accessExpireAt;
    private Long refreshExpireAt;
}

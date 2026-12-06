package com.cheeseocean.im.common.api.auth;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/** 认证领域结果，不含 HTTP 表达。 */
@Data
public class AuthenticationResult implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private String userId;
    private String sessionId;
    private String accessToken;
    private String refreshToken;
    private Long accessExpireAt;
    private Long refreshExpireAt;
}

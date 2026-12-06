package com.cheeseocean.im.common.api.auth;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/** 认证领域命令。 */
@Data
public class AuthenticationCommand implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private String userId;
    private String identityAssertion;
    private Integer platformId;
    private String deviceId;
    private String clientVersion;
    private String refreshToken;
}

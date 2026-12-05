package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/** HTTP 登录请求。 */
@Data
public class AuthLoginRequest {

    private String userId;
    private String identityAssertion;
    private Integer platformId;
    private String deviceId;
    private String clientVersion;
}

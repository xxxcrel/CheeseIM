package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/** HTTP token 刷新请求。 */
@Data
public class AuthRefreshRequest {

    private String refreshToken;
}

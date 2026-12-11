package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * HTTP 登出请求。
 *
 * @author xxxcrel
 */
@Data
public class LogoutRequest {

    private String sessionId;
}

package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * HTTP 踢下线请求。
 *
 * @author xxxcrel
 */
@Data
public class KickoffDeviceRequest {

    private String userId;
}

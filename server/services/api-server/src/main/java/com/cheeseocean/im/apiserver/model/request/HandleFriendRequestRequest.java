package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * 处理好友申请请求参数。
 *
 * @author xxxcrel
 */
@Data
public class HandleFriendRequestRequest {
    private String friendUserId;
}

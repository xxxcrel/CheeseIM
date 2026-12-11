package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * 发起好友申请请求参数。
 *
 * @author xxxcrel
 */
@Data
public class SendFriendRequestRequest {
    private String friendUserId;
    private String requestMessage;
}

package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/** HTTP 黑名单操作请求。 */
@Data
public class BlacklistActionRequest {

    private String targetUserId;
}

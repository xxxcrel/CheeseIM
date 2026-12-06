package com.cheeseocean.im.common.api.permission;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 会话权限校验请求。
 *
 * @author xxxcrel
 */
@Data
public class ConversationPermissionRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private String tenantId;
    private String userId;
    private String conversationId;
}

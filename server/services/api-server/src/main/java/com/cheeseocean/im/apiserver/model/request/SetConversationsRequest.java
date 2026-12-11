package com.cheeseocean.im.apiserver.model.request;

import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import lombok.Data;

/**
 * 批量更新会话配置请求参数。
 *
 * @author xxxcrel
 */
@Data
public class SetConversationsRequest {
    private SetConversationRequest payload;
}

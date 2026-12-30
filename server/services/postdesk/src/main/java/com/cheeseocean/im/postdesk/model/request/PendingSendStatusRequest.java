package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 批量查询待确认发送消息终态的 HTTP 请求。
 *
 * @author xxxcrel
 */
@Data
public class PendingSendStatusRequest {

    @NotEmpty(message = "clientMsgIds 不能为空")
    @Size(max = 100, message = "clientMsgIds 数量不能超过 100")
    private List<@NotBlank(message = "clientMsgId 不能为空") String> clientMsgIds;
}

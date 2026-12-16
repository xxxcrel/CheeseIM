package com.cheeseocean.im.common.api.message;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 附件消息归属与撤回态快照，供 {@code media-server} 下载鉴权查询（不含物理存储信息）。
 *
 * @author xxxcrel
 */
@Data
public class AttachmentAccessInfo implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private String attachmentId;
    private String conversationId;
    private String serverMsgId;
    private String senderId;
    private Integer contentType;
    private boolean revoked;
}

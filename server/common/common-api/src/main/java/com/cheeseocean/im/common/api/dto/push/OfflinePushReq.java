package com.cheeseocean.im.common.api.dto.push;

import lombok.Data;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

/**
 * 离线推送触发请求载荷。
 *
 * @author xxxcrel
 */
@Data
public class OfflinePushReq implements Serializable {

    private static final long serialVersionUID = 1L;

    private String userId;
    private String conversationId;
    private String groupId;
    private Long seq;
    private String serverMsgId;
    private String senderId;
    private Integer sessionType;
    private Integer contentType;
    private String content;
    private Map<String, String> ext = new HashMap<>();

    public void setExt(Map<String, String> ext) {
        this.ext = ext == null ? new HashMap<>() : new HashMap<>(ext);
    }
}

package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 用户自助托管 Agent Bot 展示响应。token 仅在创建与轮换接口一次性返回。
 *
 * @author xxxcrel
 */
@Data
public class BotResponse {

    private String botUserId;
    private String displayName;
    private String iconPreset;
    private String ownerUserId;
    private String status;
    private boolean online;
    private long createdAt;
    private String token;
    private Long issuedAt;
    private Long expiresAt;
}

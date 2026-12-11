package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.message.Message;

/**
 * 消息路由与入库策略判定引擎。
 *
 * @author xxxcrel
 */
public interface MessagePolicyEngine {

    MessageRouteDecision decide(Message event);
}

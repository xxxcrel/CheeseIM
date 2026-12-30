package com.cheeseocean.im.postmaster.service;

/**
 * ingress 实际执行的路由决策；协议保留选项不在此声明为已实现能力。
 * 离线推送开关由 postmaster 在发送 {@code OFFLINE_PUSH} 时按消息选项判定，离线推送由 postman 执行。
 *
 * @author xxxcrel
 */
public record MessageRouteDecision(
        boolean persistHistory,
        boolean sendDelivery,
        boolean notification) {
}

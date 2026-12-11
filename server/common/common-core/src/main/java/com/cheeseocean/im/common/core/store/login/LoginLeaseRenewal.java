package com.cheeseocean.im.common.core.store.login;

/**
 * 待批量续租或释放的本地连接租约身份。
 *
 * @author xxxcrel
 */
public record LoginLeaseRenewal(
        String tenantId,
        String userId,
        String connectionId,
        long generation) {
}

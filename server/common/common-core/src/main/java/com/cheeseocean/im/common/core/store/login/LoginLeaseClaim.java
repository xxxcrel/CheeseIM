package com.cheeseocean.im.common.core.store.login;

import java.util.List;

/**
 * 全局登录 lease claim 结果。
 *
 * @author xxxcrel
 */
public record LoginLeaseClaim(
        Status status,
        long generation,
        List<LoginLease> evicted) {

    public enum Status {
        ACCEPTED,
        REJECTED_LIMIT
    }

    public boolean accepted() {
        return status == Status.ACCEPTED;
    }
}

package com.cheeseocean.im.common.core.startup;

import org.springframework.core.env.Environment;

/** 业务入口在配置合并后、创建业务 Bean 前校验进程装配。 */
public final class BusinessRuntimeMode {

    private static final String MODE = "cheeseim.runtime.mode";

    private BusinessRuntimeMode() {
    }

    /** 聚合入口只允许单 JVM 配置。 */
    public static void posthub(Environment environment) {
        if (!"standalone".equals(environment.getProperty(MODE)) || environment.matchesProfiles("cluster")) {
            throw new IllegalStateException("posthub 仅支持 cheeseim.runtime.mode=standalone，不能启用 cluster profile");
        }
    }

    /** 拆分入口的 cluster 配置必须与激活的 profile 一致。 */
    public static void service(Environment environment) {
        String mode = environment.getProperty(MODE);
        if ("standalone".equals(mode)) {
            throw new IllegalStateException("独立服务不支持 standalone，旧配置请改为 cheeseim.runtime.mode=standard");
        }
        String expected = environment.matchesProfiles("cluster") ? "cluster" : "standard";
        if (!expected.equals(mode)) {
            throw new IllegalStateException("独立服务当前 profile 要求 cheeseim.runtime.mode=" + expected);
        }
    }
}

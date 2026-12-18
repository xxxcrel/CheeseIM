package com.cheeseocean.im.common.ops;

/**
 * {@code ops-agent} 管理子上下文路径常量，供 {@code ops-agent} 控制器与 {@code ops-center} 客户端共用。
 *
 * @author xxxcrel
 */
public final class OpsEndpoints {

    private OpsEndpoints() {
    }

    public static final String BASE = "/ops";
    public static final String NODE = BASE + "/node";
    public static final String LIFECYCLE = BASE + "/lifecycle";
    public static final String QUEUE_LISTENERS = BASE + "/queue/listeners";
    public static final String LOG_LEVEL = BASE + "/log-level";
    public static final String CONNECTIONS_SUMMARY = BASE + "/connections/summary";
    public static final String RUNTIME_CONFIG = BASE + "/runtime-config";
    public static final String FILTER_STATUS = BASE + "/filter/status";
    public static final String FILTER_SNAPSHOT = BASE + "/filter/snapshot";
    public static final String FILTER_MARKED = BASE + "/filter/marked";
    public static final String DIAGNOSTICS_PREFIX = BASE + "/diagnostics/";
    public static final String REPAIR_SEQ_CACHE_PREFIX = BASE + "/repair/seq-cache/";
}

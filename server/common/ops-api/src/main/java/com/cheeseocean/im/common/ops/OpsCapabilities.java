package com.cheeseocean.im.common.ops;

/**
 * 控制面能力点常量，供 {@code @RequiresCapability} 与审计日志统一引用。
 *
 * @author xxxcrel
 */
public final class OpsCapabilities {

    private OpsCapabilities() {
    }

    public static final String NODE_VIEW = "node.view";
    public static final String NODE_DRAIN = "node.drain";
    public static final String QUEUE_VIEW = "queue.view";
    public static final String QUEUE_PAUSE = "queue.pause";
    public static final String RUNTIME_LOG = "runtime.log";
    public static final String RUNTIME_CONFIG_VIEW = "runtime.config.view";
    public static final String RUNTIME_CONFIG = "runtime.config";
    public static final String FILTER_VIEW = "filter.view";
    public static final String FILTER_RULE = "filter.rule";
    public static final String FILTER_PUBLISH = "filter.publish";
    public static final String DLT_VIEW = "dlt.view";
    public static final String DLT_REDRIVE = "dlt.redrive";
    public static final String DIAGNOSTICS_VIEW = "diagnostics.view";
    public static final String REPAIR_SEQ_CACHE = "repair.seq_cache";
    public static final String AUDIT_VIEW = "audit.view";
}

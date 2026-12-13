package com.cheeseocean.im.common.core.business.repository;

/**
 * 跨存储引擎共享的查询硬上限常量，防止 Mongo 与 JDBC 各自声明导致行为漂移。
 */
public final class RepositoryLimits {

    /** 单用户全量会话列表与会话 ID 列表读取硬上限。 */
    public static final int MAX_CONVERSATIONS_PER_USER = 5_000;

    private RepositoryLimits() {
    }
}

package com.cheeseocean.im.common.core.concurrent;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统一命名守护线程工厂，消除各模块重复编写的匿名 {@link ThreadFactory}。
 */
public final class DaemonThreadFactory implements ThreadFactory {

    private final String prefix;
    private final boolean daemon;
    private final AtomicInteger seq = new AtomicInteger(1);

    public DaemonThreadFactory(String prefix) {
        this(prefix, true);
    }

    public DaemonThreadFactory(String prefix, boolean daemon) {
        this.prefix = prefix;
        this.daemon = daemon;
    }

    @Override
    public Thread newThread(Runnable runnable) {
        Thread thread = new Thread(runnable, prefix + seq.getAndIncrement());
        thread.setDaemon(daemon);
        return thread;
    }
}

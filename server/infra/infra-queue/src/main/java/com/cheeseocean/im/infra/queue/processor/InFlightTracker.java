package com.cheeseocean.im.infra.queue.processor;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 队列消费在途批次/消息计数器，支持有界超时等待在途处理归零。
 *
 * @author xxxcrel
 */
public final class InFlightTracker {

    private final AtomicInteger count = new AtomicInteger();
    private final Object monitor = new Object();

    public void enter() {
        count.incrementAndGet();
    }

    public void exit() {
        if (count.decrementAndGet() <= 0) {
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }
    }

    public int current() {
        return Math.max(0, count.get());
    }

    public boolean awaitZero(Duration timeout) {
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        synchronized (monitor) {
            while (count.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return count.get() <= 0;
                }
                long millis = remainingNanos / 1_000_000L;
                int nanos = (int) (remainingNanos % 1_000_000L);
                try {
                    monitor.wait(millis, nanos);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return count.get() <= 0;
                }
            }
            return true;
        }
    }
}

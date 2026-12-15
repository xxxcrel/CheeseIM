package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import io.netty.channel.Channel;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网关业务命令执行器。
 *
 * <p>Netty EventLoop 只负责收发和编解码。需要保持单连接 FIFO 顺序的命令（AUTH / CHAT_SEND / CHAT_REVOKE 等）
 * 按连接哈希投递到固定单线程分片；送达回执、已读回执与输入态等幂等/单调状态命令走独立并发池
 * {@code statusExecutor}，避免同步状态 RPC 在热分片上造成 {@code CHAT_SEND} 队头阻塞。队列满时拒绝新任务，
 * 由调用方立即回复 503，避免在内存中无界堆积。</p>
 *
 * @author xxxcrel
 */
@Component
public class BusinessMessageExecutor {

    private final ThreadPoolExecutor[] executors;
    private final int totalCapacity;
    private final ThreadPoolExecutor statusExecutor;
    private final int statusCapacity;
    private final ThreadPoolExecutor authExecutor;
    private final int authCapacity;

    public BusinessMessageExecutor(ServerProperties serverProperties) {
        ServerProperties.BusinessConfig businessConfig = serverProperties.getBusiness();
        int shardCount = businessConfig.getActualThreads();
        int queueCapacity = Math.max(1, businessConfig.getQueueCapacity());
        int queueCapacityPerShard = Math.max(1, (queueCapacity + shardCount - 1) / shardCount);
        this.executors = new ThreadPoolExecutor[shardCount];
        this.totalCapacity = queueCapacityPerShard * shardCount;

        for (int shard = 0; shard < shardCount; shard++) {
            executors[shard] = new ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(queueCapacityPerShard),
                    new BusinessThreadFactory(shard),
                    new ThreadPoolExecutor.AbortPolicy()
            );
        }

        int statusThreads = businessConfig.getActualStatusThreads();
        this.statusCapacity = Math.max(1, businessConfig.getStatusQueueCapacity());
        this.statusExecutor = new ThreadPoolExecutor(
                statusThreads,
                statusThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(this.statusCapacity),
                new StatusThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy()
        );
        // AUTH 含同步 Token 撤销与路由/租约 Redis 往返，必须与有序分片池隔离，防止重连风暴阻塞 CHAT_SEND。
        int authThreads = businessConfig.getActualAuthThreads();
        this.authCapacity = Math.max(1, businessConfig.getAuthQueueCapacity());
        this.authExecutor = new ThreadPoolExecutor(
                authThreads,
                authThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(this.authCapacity),
                new AuthThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy()
        );
        ImMetrics.registerBusinessExecutorGauges(this::totalQueued, this::maxShardQueued, () -> totalCapacity);
    }

    public int totalQueued() {
        int total = 0;
        for (ThreadPoolExecutor executor : executors) {
            total += executor.getQueue().size();
        }
        return total;
    }

    public int maxShardQueued() {
        int max = 0;
        for (ThreadPoolExecutor executor : executors) {
            max = Math.max(max, executor.getQueue().size());
        }
        return max;
    }

    public int totalCapacity() {
        return totalCapacity;
    }

    public int statusQueued() {
        return statusExecutor.getQueue().size();
    }

    public int statusCapacity() {
        return statusCapacity;
    }

    /**
     * 提交连接上的有序业务命令。
     *
     * @return 分片队列仍有容量时返回 {@code true}；满载或已关闭时返回 {@code false}
     */
    public boolean submit(Channel channel, Runnable task) {
        if (channel == null || task == null) {
            return false;
        }

        try {
            executors[shardIndex(channel)].execute(task);
            return true;
        } catch (RejectedExecutionException exception) {
            ImMetrics.gatewayEvent("business_queue_full");
            return false;
        }
    }

    /**
     * 提交无需单连接串行保序的状态类命令（如 CHAT_DELIVERY / CHAT_READ / CHAT_TYPING）。
     *
     * @return 并发池队列仍有容量时返回 {@code true}；满载或已关闭时返回 {@code false}
     */
    public boolean submitAuxiliary(Channel channel, Runnable task) {
        if (channel == null || task == null) {
            return false;
        }

        try {
            statusExecutor.execute(task);
            return true;
        } catch (RejectedExecutionException exception) {
            ImMetrics.gatewayEvent("status_queue_full");
            return false;
        }
    }

    /**
     * 提交长连接认证命令到独立并发池，隔离重连风暴对已在线用户 CHAT_SEND 分片的队头阻塞。
     */
    public boolean submitAuth(Channel channel, Runnable task) {
        if (channel == null || task == null) {
            return false;
        }
        try {
            authExecutor.execute(task);
            return true;
        } catch (RejectedExecutionException exception) {
            ImMetrics.gatewayEvent("auth_queue_full");
            return false;
        }
    }

    @PreDestroy
    public void shutdown() {
        for (ThreadPoolExecutor executor : executors) {
            executor.shutdown();
        }
        statusExecutor.shutdown();
        authExecutor.shutdown();
    }

    private int shardIndex(Channel channel) {
        // ChannelId.hashCode() 是 O(1) 缓存值，避免每次命令分配 asLongText() 长字符串。
        int hash = channel.id().hashCode();
        hash ^= hash >>> 16;
        return (hash & Integer.MAX_VALUE) % executors.length;
    }

    private static final class BusinessThreadFactory implements ThreadFactory {

        private final int shard;
        private final AtomicInteger sequence = new AtomicInteger();

        private BusinessThreadFactory(int shard) {
            this.shard = shard;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable,
                    "postoffice-business-" + shard + "-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    private static final class StatusThreadFactory implements ThreadFactory {

        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable,
                    "postoffice-status-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    private static final class AuthThreadFactory implements ThreadFactory {

        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable,
                    "postoffice-auth-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}

package com.cheeseocean.im.postbox.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 离线推送专用有界双执行器配置，禁止占用 JVM common ForkJoinPool。
 *
 * <p>{@code offlinePushBatchExecutor} 仅用于消费批内并发编排，{@code offlinePushExecutor}
 * 专用于厂商推送派发，两池物理隔离以消除嵌套阻塞等待引发的自死锁。</p>
 *
 * @author xxxcrel
 */
@Configuration
@EnableConfigurationProperties(OfflinePushExecutorProperties.class)
public class OfflinePushExecutorConfiguration {

    @Bean("offlinePushExecutor")
    public Executor offlinePushExecutor(OfflinePushExecutorProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, properties.getCorePoolSize()));
        executor.setMaxPoolSize(Math.max(executor.getCorePoolSize(), properties.getMaxPoolSize()));
        executor.setQueueCapacity(Math.max(1, properties.getQueueCapacity()));
        executor.setThreadNamePrefix("offline-push-vendor-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(25);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    @Bean("offlinePushBatchExecutor")
    public Executor offlinePushBatchExecutor(OfflinePushExecutorProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, properties.getBatchCorePoolSize()));
        executor.setMaxPoolSize(Math.max(executor.getCorePoolSize(), properties.getBatchMaxPoolSize()));
        executor.setQueueCapacity(Math.max(1, properties.getBatchQueueCapacity()));
        executor.setThreadNamePrefix("offline-push-batch-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(25);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}

package com.cheeseocean.im.postbox.config;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author xxxcrel
 */
class OfflinePushExecutorConfigurationTest {

    @Test
    void saturatedExecutorShouldRejectInsteadOfUsingUnboundedOrCallerPool() throws Exception {
        OfflinePushExecutorProperties properties = new OfflinePushExecutorProperties();
        properties.setCorePoolSize(1);
        properties.setMaxPoolSize(1);
        properties.setQueueCapacity(1);
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor)
                new OfflinePushExecutorConfiguration().offlinePushExecutor(properties);
        CountDownLatch release = new CountDownLatch(1);
        try {
            executor.execute(() -> await(release));
            executor.execute(() -> await(release));

            assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> { }));
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void separateBatchAndVendorExecutorsShouldNeverSelfDeadlockUnderNestedDispatch() throws Exception {
        OfflinePushExecutorProperties properties = new OfflinePushExecutorProperties();
        properties.setBatchCorePoolSize(2);
        properties.setBatchMaxPoolSize(2);
        properties.setBatchQueueCapacity(16);
        properties.setCorePoolSize(2);
        properties.setMaxPoolSize(2);
        properties.setQueueCapacity(16);
        OfflinePushExecutorConfiguration configuration = new OfflinePushExecutorConfiguration();
        ThreadPoolTaskExecutor batchExecutor = (ThreadPoolTaskExecutor) configuration.offlinePushBatchExecutor(properties);
        ThreadPoolTaskExecutor vendorExecutor = (ThreadPoolTaskExecutor) configuration.offlinePushExecutor(properties);
        try {
            java.util.List<java.util.concurrent.CompletableFuture<Void>> parents = new java.util.ArrayList<>();
            for (int i = 0; i < 10; i++) {
                parents.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    java.util.concurrent.CompletableFuture.runAsync(() -> {
                    }, vendorExecutor).join();
                }, batchExecutor));
            }
            java.util.concurrent.CompletableFuture.allOf(parents.toArray(new java.util.concurrent.CompletableFuture<?>[0]))
                    .get(2, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            batchExecutor.shutdown();
            vendorExecutor.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }
}

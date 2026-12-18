package com.cheeseocean.im.postbox.config;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 离线推送双池与按厂商并发舱壁配置。
 *
 * <p>批量编排池（{@code batch*}）与厂商派发池（{@code core/max/queue}）相互隔离，
 * 避免父子任务共用同一有界线程池导致自死锁；各厂商独立并发信号量用于阻断单厂商慢抖扩散。</p>
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.push.executor")
public class OfflinePushExecutorProperties {
    /** 厂商派发池核心线程数。 */
    private int corePoolSize = 64;
    /** 厂商派发池最大线程数。 */
    private int maxPoolSize = 128;
    /** 厂商派发池有界队列容量。 */
    private int queueCapacity = 512;
    /** 批量消费编排池核心线程数。 */
    private int batchCorePoolSize = 32;
    /** 批量消费编排池最大线程数。 */
    private int batchMaxPoolSize = 64;
    /** 批量消费编排池有界队列容量。 */
    private int batchQueueCapacity = 1_024;
    /** 单厂商最大并发在途调用数（舱壁隔离阈值）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.OFFLINE_PUSH,
            description = "单离线推送厂商最大并发在途调用上限（舱壁隔离）",
            min = 1,
            max = 256)
    private volatile int maxConcurrencyPerVendor = 128;

    /** 获取单厂商舱壁许可的最大等待时间（毫秒）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.OFFLINE_PUSH,
            description = "获取单厂商推送舱壁许可的最大等待毫秒数",
            min = 10,
            max = 5_000)
    private volatile long vendorPermitAcquireTimeoutMs = 200L;
}

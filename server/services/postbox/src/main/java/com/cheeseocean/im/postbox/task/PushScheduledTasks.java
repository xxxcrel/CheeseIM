package com.cheeseocean.im.postbox.task;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postbox.service.impl.DeviceTokenServiceImpl;
import org.slf4j.Logger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 离线推送模块定时维护任务。
 *
 * @author xxxcrel
 */
@Component
@EnableScheduling
@ConditionalOnExpression("'${cheeseim.push.scheduled-tasks.enabled:true}' == 'true'")
public class PushScheduledTasks {

    private static final Logger logger = CommonLoggers.POSTBOX;

    private final DeviceTokenServiceImpl deviceTokenService;

    public PushScheduledTasks(DeviceTokenServiceImpl deviceTokenService) {
        this.deviceTokenService = deviceTokenService;
    }

    /**
     * 定期清理过期设备 Token。
     */
    @Scheduled(fixedRateString = "#{${cheeseim.push.device-token.cleanup-interval-hours:6} * 60 * 60 * 1000}")
    public void cleanupExpiredDeviceTokens() {
        try {
            long startTime = System.currentTimeMillis();
            int cleanedCount = deviceTokenService.cleanupExpiredTokens();
            long duration = System.currentTimeMillis() - startTime;
            logger.info("过期设备Token清理完成: cleanedCount={}, duration={}ms", cleanedCount, duration);
        } catch (Exception e) {
            logger.error("清理过期设备Token失败", e);
        }
    }
}

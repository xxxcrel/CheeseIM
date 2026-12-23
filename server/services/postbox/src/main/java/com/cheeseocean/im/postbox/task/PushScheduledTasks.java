package com.cheeseocean.im.postbox.task;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postbox.service.impl.DeviceTokenServiceImpl;
import lombok.RequiredArgsConstructor;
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
@RequiredArgsConstructor
public class PushScheduledTasks {

    private static final Logger logger = CommonLoggers.POSTBOX;

    private final DeviceTokenServiceImpl deviceTokenService;

    /**
     * 定期清理过期设备 Token。
     */
    @Scheduled(fixedRateString = "#{${cheeseim.push.device-token.cleanup-interval-hours:6} * 60 * 60 * 1000}")
    public void cleanupExpiredDeviceTokens() {
        try {
            long startTime = System.currentTimeMillis();
            int cleanedCount = deviceTokenService.cleanupExpiredTokens();
            long duration = System.currentTimeMillis() - startTime;
            logger.info("event=device_token_cleanup_task_completed cleanedCount={} durationMs={}", cleanedCount, duration);
        } catch (Exception e) {
            logger.error("event=device_token_cleanup_task_failed", SafeLogSanitizer.sanitizeThrowable(e));
        }
    }
}

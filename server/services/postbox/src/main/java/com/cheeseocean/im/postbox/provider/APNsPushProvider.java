package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.eatthepath.pushy.apns.ApnsClient;
import com.eatthepath.pushy.apns.ApnsClientBuilder;
import com.eatthepath.pushy.apns.DeliveryPriority;
import com.eatthepath.pushy.apns.PushNotificationResponse;
import com.eatthepath.pushy.apns.PushType;
import com.eatthepath.pushy.apns.auth.ApnsSigningKey;
import com.eatthepath.pushy.apns.util.ApnsPayloadBuilder;
import com.eatthepath.pushy.apns.util.SimpleApnsPayloadBuilder;
import com.eatthepath.pushy.apns.util.SimpleApnsPushNotification;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.File;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 基于 Apple Push Notification service 的 iOS 离线推送通道实现。
 *
 * @author xxxcrel
 */
@Service
public class APNsPushProvider implements PushProvider {

    private static final Logger logger = CommonLoggers.POSTBOX;

    @Value("${cheeseim.push.apns.enabled:false}")
    private boolean enabled;

    @Value("${cheeseim.push.apns.key-path:}")
    private String keyPath;

    @Value("${cheeseim.push.apns.key-id:}")
    private String keyId;

    @Value("${cheeseim.push.apns.team-id:}")
    private String teamId;

    @Value("${cheeseim.push.apns.bundle-id:}")
    private String bundleId;

    @Value("${cheeseim.push.apns.production:true}")
    private boolean production;

    @Value("${cheeseim.push.apns.concurrent-connections:16}")
    private int concurrentConnections = 16;

    private ApnsClient apnsClient;

    @PostConstruct
    public void init() {
        if (!enabled) {
            logger.info("APNs推送服务已禁用");
            return;
        }

        try {
            if (keyPath == null || keyPath.trim().isEmpty() ||
                    keyId == null || keyId.trim().isEmpty() ||
                    teamId == null || teamId.trim().isEmpty() ||
                    bundleId == null || bundleId.trim().isEmpty()) {
                logger.warn("APNs推送配置不完整，跳过初始化");
                return;
            }

            File keyFile = new File(keyPath);
            if (!keyFile.exists()) {
                logger.error("APNs密钥文件不存在: {}", keyPath);
                return;
            }

            ApnsSigningKey signingKey = ApnsSigningKey.loadFromPkcs8File(keyFile, teamId, keyId);

            ApnsClientBuilder clientBuilder = new ApnsClientBuilder()
                    .setApnsServer(production ?
                            ApnsClientBuilder.PRODUCTION_APNS_HOST :
                            ApnsClientBuilder.DEVELOPMENT_APNS_HOST)
                    .setSigningKey(signingKey)
                    .setConcurrentConnections(Math.max(4, concurrentConnections));

            apnsClient = clientBuilder.build();

            logger.info("APNs推送服务初始化成功: bundleId={}, production={}, keyId={}",
                    bundleId, production, keyId);

        } catch (Exception e) {
            logger.error("APNs推送服务初始化失败", e);
            enabled = false;
        }
    }

    @Override
    public PushResult sendPush(PushMessage pushMessage) {
        if (!isAvailable()) {
            return PushResult.terminalFailure("APNs服务不可用", getProviderName());
        }

        try {
            String deviceToken = pushMessage.getDeviceToken();
            if (deviceToken == null || deviceToken.trim().isEmpty()) {
                return PushResult.terminalFailure("设备Token不能为空", getProviderName());
            }

            String payload = buildPayload(pushMessage);

            SimpleApnsPushNotification pushNotification = new SimpleApnsPushNotification(
                    deviceToken, bundleId, payload);

            if (pushMessage.getExpireTime() != null) {
                pushNotification = new SimpleApnsPushNotification(
                        deviceToken, bundleId, payload,
                        Instant.ofEpochMilli(pushMessage.getExpireTime()),
                        DeliveryPriority.IMMEDIATE, PushType.ALERT);
            }

            long startTime = System.currentTimeMillis();
            PushNotificationResponse<SimpleApnsPushNotification> response =
                    apnsClient.sendNotification(pushNotification).get(5, TimeUnit.SECONDS);
            long responseTime = System.currentTimeMillis() - startTime;

            if (response.isAccepted()) {
                PushResult result = PushResult.success(
                        response.getApnsId() != null ? response.getApnsId().toString() : null,
                        getProviderName());
                result.setResponseTime(responseTime);
                result.setMessageID(pushMessage.getMessageID());

                logger.debug("APNs推送成功: userID={}, deviceToken={}, apnsId={}, responseTime={}ms",
                        pushMessage.getUserID(),
                        maskToken(deviceToken),
                        response.getApnsId(),
                        responseTime);

                return result;
            } else {
                String rejectionReason = response.getRejectionReason().orElse("Unknown");
                PushResult result = isRetryableApnsRejection(rejectionReason)
                        ? PushResult.retryableFailure("APNs推送被拒绝: " + rejectionReason, getProviderName())
                        : PushResult.terminalFailure("APNs推送被拒绝: " + rejectionReason, getProviderName());
                result.setResponseTime(responseTime);
                result.setMessageID(pushMessage.getMessageID());

                logger.warn("APNs推送被拒绝: userID={}, deviceToken={}, reason={}, responseTime={}ms",
                        pushMessage.getUserID(),
                        maskToken(deviceToken),
                        rejectionReason,
                        responseTime);

                return result;
            }

        } catch (TimeoutException e) {
            logger.warn("APNs推送超时: userID={}", pushMessage.getUserID());
            return PushResult.ambiguousFailure("APNs推送超时", getProviderName());

        } catch (ExecutionException e) {
            logger.error("APNs推送执行异常: userID={}", pushMessage.getUserID(), e);
            return PushResult.ambiguousFailure("APNs推送执行异常: " + e.getMessage(), getProviderName());

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("APNs推送被中断: userID={}", pushMessage.getUserID(), e);
            return PushResult.ambiguousFailure("APNs推送被中断: " + e.getMessage(), getProviderName());

        } catch (Exception e) {
            logger.error("APNs推送异常: userID={}", pushMessage.getUserID(), e);
            return PushResult.retryableFailure("APNs推送异常: " + e.getMessage(), getProviderName());
        }
    }

    String buildPayload(PushMessage pushMessage) {
        ApnsPayloadBuilder payloadBuilder = new SimpleApnsPayloadBuilder();
        if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
            payloadBuilder.setAlertTitle(pushMessage.getTitle());
        }
        if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
            payloadBuilder.setAlertBody(pushMessage.getContent());
        }
        if (pushMessage.getBadge() != null && pushMessage.getBadge() > 0) {
            payloadBuilder.setBadgeNumber(pushMessage.getBadge());
        }
        if (pushMessage.getSound() != null && !pushMessage.getSound().trim().isEmpty()) {
            payloadBuilder.setSound(pushMessage.getSound());
        } else {
            payloadBuilder.setSound("default");
        }
        if (pushMessage.getCategory() != null && !pushMessage.getCategory().trim().isEmpty()) {
            payloadBuilder.setCategoryName(pushMessage.getCategory());
        }
        for (Map.Entry<String, Object> entry : PushPayloadFields.toObjectMap(pushMessage).entrySet()) {
            payloadBuilder.addCustomProperty(entry.getKey(), entry.getValue());
        }
        return payloadBuilder.build();
    }

    private boolean isRetryableApnsRejection(String reason) {
        return "TooManyRequests".equals(reason)
                || "InternalServerError".equals(reason)
                || "ServiceUnavailable".equals(reason)
                || "Shutdown".equals(reason)
                || "ExpiredProviderToken".equals(reason);
    }

    @Override
    public String getProviderName() {
        return "APNs";
    }

    @Override
    public boolean supportsPlatform(PlatformType platformType) {
        return platformType == PlatformType.IOS;
    }

    @Override
    public boolean isAvailable() {
        return enabled && apnsClient != null;
    }

    private String maskToken(String token) {
        if (token == null || token.length() < 10) {
            return "***";
        }
        return token.substring(0, 6) + "***" + token.substring(token.length() - 4);
    }

    @PreDestroy
    public void destroy() {
        if (apnsClient != null) {
            try {
                apnsClient.close().get(5, TimeUnit.SECONDS);
                logger.info("APNs客户端已关闭");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.warn("等待关闭APNs客户端被中断", e);
            } catch (Exception e) {
                logger.error("关闭APNs客户端失败", e);
            }
        }
    }
}

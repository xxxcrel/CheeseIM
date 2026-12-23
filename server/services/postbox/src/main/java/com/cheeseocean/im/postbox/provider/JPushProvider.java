package com.cheeseocean.im.postbox.provider;

import cn.jiguang.common.ClientConfig;
import cn.jiguang.common.resp.APIConnectionException;
import cn.jiguang.common.resp.APIRequestException;
import cn.jpush.api.JPushClient;
import cn.jpush.api.push.model.Message;
import cn.jpush.api.push.model.Options;
import cn.jpush.api.push.model.Platform;
import cn.jpush.api.push.model.PushPayload;
import cn.jpush.api.push.model.audience.Audience;
import cn.jpush.api.push.model.notification.AndroidNotification;
import cn.jpush.api.push.model.notification.IosAlert;
import cn.jpush.api.push.model.notification.IosNotification;
import cn.jpush.api.push.model.notification.Notification;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postbox.entity.PushMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 基于极光 JPush SDK 的多平台离线推送通道实现。
 *
 * @author xxxcrel
 */
@Service
public class JPushProvider implements PushProvider {

    private static final Logger logger = CommonLoggers.POSTBOX;

    @Value("${cheeseim.push.jpush.enabled:false}")
    private boolean enabled;

    @Value("${cheeseim.push.jpush.app-key:}")
    private String appKey;

    @Value("${cheeseim.push.jpush.master-secret:}")
    private String masterSecret;

    @Value("${cheeseim.push.jpush.production:true}")
    private boolean production;

    @Value("${cheeseim.push.jpush.time-to-live:86400}")
    private int timeToLive;

    private JPushClient jpushClient;

    @PostConstruct
    public void init() {
        if (!enabled) {
            logger.info("event=push_provider_disabled provider=JPush");
            return;
        }

        try {
            if (appKey == null || appKey.trim().isEmpty() ||
                    masterSecret == null || masterSecret.trim().isEmpty()) {
                logger.warn("event=push_provider_config_incomplete provider=JPush");
                return;
            }

            ClientConfig clientConfig = ClientConfig.getInstance();
            clientConfig.setTimeToLive(timeToLive);
            clientConfig.setApnsProduction(production);
            clientConfig.setConnectionTimeout(3_000);
            clientConfig.setReadTimeout(5_000);
            clientConfig.setMaxRetryTimes(0);

            jpushClient = new JPushClient(masterSecret, appKey, null, clientConfig);

            logger.info("event=push_provider_initialized provider=JPush appKey={} production={} timeToLive={}",
                    appKey, production, timeToLive);

        } catch (Exception e) {
            logger.error("event=push_provider_init_failed provider=JPush",
                    SafeLogSanitizer.sanitizeThrowable(e));
            enabled = false;
        }
    }

    @Override
    public PushResult sendPush(PushMessage pushMessage) {
        if (!isAvailable()) {
            return PushResult.terminalFailure("极光推送服务不可用", getProviderName());
        }

        try {
            String deviceToken = pushMessage.getDeviceToken();
            if (deviceToken == null || deviceToken.trim().isEmpty()) {
                return PushResult.terminalFailure("设备Token不能为空", getProviderName());
            }

            PushPayload payload = buildPushPayload(pushMessage);

            long startTime = System.currentTimeMillis();
            cn.jpush.api.push.PushResult result = jpushClient.sendPush(payload);
            long responseTime = System.currentTimeMillis() - startTime;

            if (result.isResultOK()) {
                PushResult pushResult = PushResult.success(
                        String.valueOf(result.msg_id), getProviderName());
                pushResult.setResponseTime(responseTime);
                pushResult.setMessageID(pushMessage.getMessageID());

                logger.debug("event=push_provider_sent provider=JPush userId={} deviceToken={} msgId={} durationMs={}",
                        pushMessage.getUserID(),
                        SafeLogSanitizer.maskToken(deviceToken),
                        result.msg_id,
                        responseTime);

                return pushResult;
            } else {
                Integer errorCode = result.error != null ? result.error.getCode() : null;
                String errorDetail = errorCode != null ? "JPush failed: " + errorCode : "JPush failed: unknown";
                PushResult pushResult = PushResult.terminalFailure(errorDetail, getProviderName());
                pushResult.setResponseTime(responseTime);
                pushResult.setMessageID(pushMessage.getMessageID());

                logger.warn("event=push_provider_rejected provider=JPush userId={} deviceToken={} errorCode={} durationMs={}",
                        pushMessage.getUserID(),
                        SafeLogSanitizer.maskToken(deviceToken),
                        errorCode,
                        responseTime);

                return pushResult;
            }

        } catch (APIConnectionException e) {
            logger.error("event=push_provider_connection_failed provider=JPush userId={}",
                    pushMessage.getUserID(), SafeLogSanitizer.sanitizeThrowable(e));
            return e.isReadTimedout()
                    ? PushResult.ambiguousFailure("JPush read timeout", getProviderName())
                    : PushResult.retryableFailure(
                            "JPush connection failed: " + SafeLogSanitizer.exceptionSummary(e),
                            getProviderName());

        } catch (APIRequestException e) {
            logger.error("event=push_provider_request_failed provider=JPush userId={} errorCode={}",
                    pushMessage.getUserID(), e.getErrorCode(), SafeLogSanitizer.sanitizeThrowable(e));
            boolean retryable = e.getStatus() >= 500 || e.getStatus() == 429 || e.getErrorCode() == 2002;
            String message = "JPush request failed: status=" + e.getStatus() + ", errorCode=" + e.getErrorCode();
            return retryable
                    ? PushResult.retryableFailure(message, getProviderName())
                    : PushResult.terminalFailure(message, getProviderName());

        } catch (Exception e) {
            logger.error("event=push_provider_failed provider=JPush userId={}",
                    pushMessage.getUserID(), SafeLogSanitizer.sanitizeThrowable(e));
            return PushResult.retryableFailure(
                    "JPush failed: " + SafeLogSanitizer.exceptionSummary(e),
                    getProviderName());
        }
    }

    PushPayload buildPushPayload(PushMessage pushMessage) {
        PushPayload.Builder builder = PushPayload.newBuilder();
        Map<String, String> payloadExtras = PushPayloadFields.toStringMap(pushMessage);

        PlatformType platformType = pushMessage.getPlatformType();
        Platform platform = determinePlatform(platformType);
        builder.setPlatform(platform);

        builder.setAudience(Audience.registrationId(pushMessage.getDeviceToken()));

        Notification.Builder notificationBuilder = Notification.newBuilder();

        if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
            notificationBuilder.setAlert(pushMessage.getTitle());
        } else if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
            notificationBuilder.setAlert(pushMessage.getContent());
        }

        if (platformType == PlatformType.IOS) {
            IosNotification.Builder iosBuilder = IosNotification.newBuilder();

            String iosTitle = pushMessage.getTitle() != null ? pushMessage.getTitle().trim() : "";
            String iosBody = pushMessage.getContent() != null ? pushMessage.getContent().trim() : "";
            if (!iosTitle.isEmpty() && !iosBody.isEmpty()) {
                iosBuilder.setAlert(IosAlert.newBuilder()
                        .setTitleAndBody(iosTitle, null, iosBody)
                        .build());
            } else if (!iosTitle.isEmpty()) {
                iosBuilder.setAlert(iosTitle);
            } else if (!iosBody.isEmpty()) {
                iosBuilder.setAlert(iosBody);
            }

            if (pushMessage.getBadge() != null && pushMessage.getBadge() > 0) {
                iosBuilder.setBadge(pushMessage.getBadge());
            }

            if (pushMessage.getSound() != null && !pushMessage.getSound().trim().isEmpty()) {
                iosBuilder.setSound(pushMessage.getSound());
            } else {
                iosBuilder.setSound("default");
            }

            for (Map.Entry<String, String> entry : payloadExtras.entrySet()) {
                iosBuilder.addExtra(entry.getKey(), entry.getValue());
            }

            notificationBuilder.addPlatformNotification(iosBuilder.build());

        } else if (platformType == PlatformType.ANDROID) {
            AndroidNotification.Builder androidBuilder = AndroidNotification.newBuilder();

            if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
                androidBuilder.setTitle(pushMessage.getTitle());
            }

            if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
                androidBuilder.setAlert(pushMessage.getContent());
            }

            if (pushMessage.getPriority() != null) {
                switch (pushMessage.getPriority()) {
                    case 0:
                        androidBuilder.setPriority(0);
                        break;
                    case 2:
                        androidBuilder.setPriority(2);
                        break;
                    default:
                        androidBuilder.setPriority(1);
                        break;
                }
            }

            for (Map.Entry<String, String> entry : payloadExtras.entrySet()) {
                androidBuilder.addExtra(entry.getKey(), entry.getValue());
            }

            notificationBuilder.addPlatformNotification(androidBuilder.build());
        }

        builder.setNotification(notificationBuilder.build());

        if (!payloadExtras.isEmpty()) {
            Message.Builder messageBuilder = Message.newBuilder();
            messageBuilder.setMsgContent(pushMessage.getContent() != null ? pushMessage.getContent() : "");

            for (Map.Entry<String, String> entry : payloadExtras.entrySet()) {
                messageBuilder.addExtra(entry.getKey(), entry.getValue());
            }

            builder.setMessage(messageBuilder.build());
        }

        Options.Builder optionsBuilder = Options.newBuilder();
        optionsBuilder.setApnsProduction(production);
        optionsBuilder.setTimeToLive(timeToLive);

        builder.setOptions(optionsBuilder.build());

        return builder.build();
    }

    private Platform determinePlatform(PlatformType platformType) {
        if (platformType == null || platformType == PlatformType.UNKNOWN) {
            return Platform.all();
        }
        return switch (platformType) {
            case IOS -> Platform.ios();
            case ANDROID -> Platform.android();
            default -> Platform.all();
        };
    }

    @Override
    public String getProviderName() {
        return "JPush";
    }

    @Override
    public boolean supportsPlatform(PlatformType platformType) {
        return platformType == PlatformType.IOS || platformType == PlatformType.ANDROID;
    }

    @Override
    public boolean isAvailable() {
        return enabled && jpushClient != null;
    }

    @PreDestroy
    public void destroy() {
        if (jpushClient != null) {
            try {
                jpushClient.close();
            } catch (Exception e) {
                logger.warn("event=push_provider_close_failed provider=JPush",
                        SafeLogSanitizer.sanitizeThrowable(e));
            }
        }
    }
}

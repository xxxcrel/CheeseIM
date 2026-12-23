package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Map;

/**
 * 基于 Firebase Cloud Messaging 的 Android 离线推送通道实现。
 *
 * @author xxxcrel
 */
@Service
public class FCMPushProvider implements PushProvider {

    private static final Logger logger = CommonLoggers.POSTBOX;

    @Value("${cheeseim.push.fcm.enabled:false}")
    private boolean enabled;

    @Value("${cheeseim.push.fcm.service-account-key:}")
    private String serviceAccountKeyPath;

    @Value("${cheeseim.push.fcm.project-id:}")
    private String projectId;

    @Value("${cheeseim.push.fcm.app-name:cheese-im-fcm}")
    private String appName;

    private FirebaseMessaging firebaseMessaging;

    @PostConstruct
    public void init() {
        if (!enabled) {
            logger.info("event=push_provider_disabled provider=FCM");
            return;
        }

        try {
            if (serviceAccountKeyPath == null || serviceAccountKeyPath.trim().isEmpty()) {
                logger.warn("event=push_provider_config_incomplete provider=FCM");
                return;
            }

            boolean appExists = false;
            for (FirebaseApp app : FirebaseApp.getApps()) {
                if (appName.equals(app.getName())) {
                    appExists = true;
                    break;
                }
            }

            if (!appExists) {
                try (FileInputStream serviceAccount = new FileInputStream(serviceAccountKeyPath)) {
                    FirebaseOptions options = FirebaseOptions.builder()
                            .setCredentials(GoogleCredentials.fromStream(serviceAccount))
                            .setProjectId(projectId)
                            .setConnectTimeout(5_000)
                            .setReadTimeout(8_000)
                            .build();

                    FirebaseApp.initializeApp(options, appName);
                }
            }

            firebaseMessaging = FirebaseMessaging.getInstance(FirebaseApp.getInstance(appName));

            logger.info("event=push_provider_initialized provider=FCM projectId={} appName={}", projectId, appName);

        } catch (IOException e) {
            logger.error("event=push_provider_key_read_failed provider=FCM",
                    SafeLogSanitizer.sanitizeThrowable(e));
            enabled = false;
        } catch (Exception e) {
            logger.error("event=push_provider_init_failed provider=FCM",
                    SafeLogSanitizer.sanitizeThrowable(e));
            enabled = false;
        }
    }

    @Override
    public PushResult sendPush(PushMessage pushMessage) {
        if (!isAvailable()) {
            return PushResult.terminalFailure("FCM服务不可用", getProviderName());
        }

        try {
            String deviceToken = pushMessage.getDeviceToken();
            if (deviceToken == null || deviceToken.trim().isEmpty()) {
                return PushResult.terminalFailure("设备Token不能为空", getProviderName());
            }

            Message.Builder messageBuilder = Message.builder();

            @SuppressWarnings("deprecation")
            Message.Builder ignoredTokenBuilder = messageBuilder.setToken(deviceToken);
            // FCM 仍按设备注册 Token 路由（setFid 为 Firebase Installation ID，不可直接替换）。

            Notification.Builder notificationBuilder = Notification.builder();

            if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
                notificationBuilder.setTitle(pushMessage.getTitle());
            }

            if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
                notificationBuilder.setBody(pushMessage.getContent());
            }

            messageBuilder.setNotification(notificationBuilder.build());

            Map<String, String> data = buildDataPayload(pushMessage);
            if (!data.isEmpty()) {
                messageBuilder.putAllData(data);
            }

            AndroidConfig.Builder androidConfigBuilder = AndroidConfig.builder();

            if (pushMessage.getPriority() != null) {
                switch (pushMessage.getPriority()) {
                    case 0:
                        androidConfigBuilder.setPriority(AndroidConfig.Priority.NORMAL);
                        break;
                    case 2:
                        androidConfigBuilder.setPriority(AndroidConfig.Priority.HIGH);
                        break;
                    default:
                        androidConfigBuilder.setPriority(AndroidConfig.Priority.NORMAL);
                        break;
                }
            }

            AndroidNotification.Builder androidNotificationBuilder = AndroidNotification.builder();

            if (pushMessage.getSound() != null && !pushMessage.getSound().trim().isEmpty()) {
                androidNotificationBuilder.setSound(pushMessage.getSound());
            }

            Object channelId = pushMessage.getExtras() != null ? pushMessage.getExtras().get("android_channel_id") : null;
            if (channelId != null) {
                androidNotificationBuilder.setChannelId(channelId.toString());
            } else {
                androidNotificationBuilder.setChannelId("default");
            }

            androidConfigBuilder.setNotification(androidNotificationBuilder.build());

            if (pushMessage.getExpireTime() != null) {
                long ttl = pushMessage.getExpireTime() - System.currentTimeMillis();
                if (ttl > 0) {
                    androidConfigBuilder.setTtl(ttl);
                }
            }

            messageBuilder.setAndroidConfig(androidConfigBuilder.build());

            Message message = messageBuilder.build();

            long startTime = System.currentTimeMillis();
            String response = firebaseMessaging.send(message);
            long responseTime = System.currentTimeMillis() - startTime;

            PushResult result = PushResult.success(response, getProviderName());
            result.setResponseTime(responseTime);
            result.setMessageID(pushMessage.getMessageID());

            logger.debug("event=push_provider_sent provider=FCM userId={} deviceToken={} messageId={} durationMs={}",
                    pushMessage.getUserID(),
                    SafeLogSanitizer.maskToken(deviceToken),
                    response,
                    responseTime);

            return result;

        } catch (FirebaseMessagingException e) {
            MessagingErrorCode messagingErrorCode = e.getMessagingErrorCode();
            String errorCode = messagingErrorCode != null ? messagingErrorCode.name() : String.valueOf(e.getErrorCode());
            String errorMessage = "FCM push failed: " + errorCode;

            PushResult result = isRetryableFcmError(messagingErrorCode)
                    ? PushResult.retryableFailure(errorMessage, getProviderName())
                    : PushResult.terminalFailure(errorMessage, getProviderName());
            result.setMessageID(pushMessage.getMessageID());

            logger.warn("event=push_provider_rejected provider=FCM userId={} deviceToken={} errorCode={} exception={}",
                    pushMessage.getUserID(),
                    SafeLogSanitizer.maskToken(pushMessage.getDeviceToken()),
                    errorCode,
                    SafeLogSanitizer.exceptionSummary(e));

            return result;

        } catch (Exception e) {
            logger.error("event=push_provider_failed provider=FCM userId={}",
                    pushMessage.getUserID(), SafeLogSanitizer.sanitizeThrowable(e));
            return PushResult.fromException("FCM push failed: ", e, getProviderName());
        }
    }

    Map<String, String> buildDataPayload(PushMessage pushMessage) {
        return PushPayloadFields.toStringMap(pushMessage);
    }

    private boolean isRetryableFcmError(MessagingErrorCode code) {
        return code == null
                || code == MessagingErrorCode.INTERNAL
                || code == MessagingErrorCode.UNAVAILABLE
                || code == MessagingErrorCode.QUOTA_EXCEEDED;
    }

    @Override
    public String getProviderName() {
        return "FCM";
    }

    @Override
    public boolean supportsPlatform(PlatformType platformType) {
        return platformType == PlatformType.ANDROID;
    }

    @Override
    public boolean isAvailable() {
        return enabled && firebaseMessaging != null;
    }
}

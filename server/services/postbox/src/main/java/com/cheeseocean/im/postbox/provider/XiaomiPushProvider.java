package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 基于小米 Push HTTP API 的 Android 离线推送通道实现。
 *
 * @author xxxcrel
 */
@Service
public class XiaomiPushProvider implements PushProvider {

    private static final Logger logger = CommonLoggers.POSTBOX;

    @Value("${cheeseim.push.xiaomi.enabled:false}")
    private boolean enabled;

    @Value("${cheeseim.push.xiaomi.app-secret:}")
    private String appSecret;

    @Value("${cheeseim.push.xiaomi.package-name:}")
    private String packageName;

    @Value("${cheeseim.push.xiaomi.push-url:https://api.xmpush.xiaomi.com/v3/message/regid}")
    private String pushUrl;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RestClient restClient;

    private final ObjectMapper objectMapper;

    public XiaomiPushProvider(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        if (!enabled) {
            logger.info("event=push_provider_disabled provider=Xiaomi");
            return;
        }

        try {
            if (appSecret == null || appSecret.trim().isEmpty() ||
                    packageName == null || packageName.trim().isEmpty()) {
                logger.warn("event=push_provider_config_incomplete provider=Xiaomi");
                return;
            }

            logger.info("event=push_provider_initialized provider=Xiaomi packageName={}", packageName);

        } catch (Exception e) {
            logger.error("event=push_provider_init_failed provider=Xiaomi",
                    SafeLogSanitizer.sanitizeThrowable(e));
            enabled = false;
        }
    }

    @Override
    public PushResult sendPush(PushMessage pushMessage) {
        if (!isAvailable()) {
            return PushResult.terminalFailure("小米推送服务不可用", getProviderName());
        }

        try {
            String deviceToken = pushMessage.getDeviceToken();
            if (deviceToken == null || deviceToken.trim().isEmpty()) {
                return PushResult.terminalFailure("设备Token不能为空", getProviderName());
            }

            Map<String, Object> message = buildPushMessage(pushMessage);

            long startTime = System.currentTimeMillis();
            String response = sendPushRequest(message);
            long responseTime = System.currentTimeMillis() - startTime;

            Map<String, Object> responseMap = objectMapper.readValue(response, MAP_TYPE);
            String result = responseMap.get("result") == null ? "" : responseMap.get("result").toString();

            if ("ok".equals(result)) {
                String messageId = responseMap.get("id") != null ?
                        responseMap.get("id").toString() : null;

                PushResult pushResult = PushResult.success(messageId, getProviderName());
                pushResult.setResponseTime(responseTime);
                pushResult.setMessageID(pushMessage.getMessageID());

                logger.debug("event=push_provider_sent provider=Xiaomi userId={} deviceToken={} messageId={} durationMs={}",
                        pushMessage.getUserID(),
                        SafeLogSanitizer.maskToken(deviceToken),
                        messageId,
                        responseTime);

                return pushResult;
            } else {
                String code = responseMap.get("code") != null ? responseMap.get("code").toString() : "";
                String errorDetail = "Xiaomi push failed: " + code + " - " + result;
                PushResult pushResult = isRetryableXiaomiError(code)
                        ? PushResult.retryableFailure(errorDetail, getProviderName())
                        : PushResult.terminalFailure(errorDetail, getProviderName());
                pushResult.setResponseTime(responseTime);
                pushResult.setMessageID(pushMessage.getMessageID());

                logger.warn("event=push_provider_rejected provider=Xiaomi userId={} deviceToken={} errorCode={} result={} durationMs={}",
                        pushMessage.getUserID(),
                        SafeLogSanitizer.maskToken(deviceToken),
                        code,
                        result,
                        responseTime);

                return pushResult;
            }

        } catch (Exception e) {
            logger.error("event=push_provider_failed provider=Xiaomi userId={}",
                    pushMessage.getUserID(), SafeLogSanitizer.sanitizeThrowable(e));
            return PushResult.fromException("Xiaomi push failed: ", e, getProviderName());
        }
    }

    private boolean isRetryableXiaomiError(String code) {
        // 20301 表示无效/不存在的 regId，属于终态失效 Token 而非可重试错误。
        return "20302".equals(code) || "66001".equals(code);
    }

    Map<String, Object> buildPushMessage(PushMessage pushMessage) {
        Map<String, Object> message = new HashMap<>();

        message.put("registration_id", pushMessage.getDeviceToken());

        if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
            message.put("title", pushMessage.getTitle());
        }

        if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
            message.put("description", pushMessage.getContent());
        }

        message.put("notify_type", 1);
        message.put("restricted_package_name", packageName);

        // 使用基于消息 ID 的独立 notify_id 避免小米通知栏槽位 0/1/2 互相覆盖。
        if (pushMessage.getMessageID() != null && !pushMessage.getMessageID().isBlank()) {
            message.put("notify_id", Math.floorMod(pushMessage.getMessageID().hashCode(), 100_000));
        } else if (pushMessage.getPriority() != null) {
            message.put("notify_id", Math.max(0, pushMessage.getPriority()));
        }

        if (pushMessage.getExpireTime() != null) {
            long ttl = (pushMessage.getExpireTime() - System.currentTimeMillis()) / 1000;
            if (ttl > 0) {
                message.put("time_to_live", ttl);
            }
        } else {
            message.put("time_to_live", 86400);
        }

        Map<String, String> extra = PushPayloadFields.toStringMap(pushMessage);
        if (!extra.isEmpty()) {
            message.put("extra", extra);
        }

        return message;
    }

    private String sendPushRequest(Map<String, Object> message) throws Exception {
        StringBuilder formData = new StringBuilder();
        for (Map.Entry<String, Object> entry : message.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            if ("extra".equals(entry.getKey()) && entry.getValue() instanceof Map<?, ?> extraMap) {
                // 小米 Push API 要求扩展字段以 extra.<key>=<value> 表单键展平传递。
                for (Map.Entry<?, ?> extraEntry : extraMap.entrySet()) {
                    if (extraEntry.getKey() == null || extraEntry.getValue() == null) {
                        continue;
                    }
                    appendFormField(formData, "extra." + extraEntry.getKey(), String.valueOf(extraEntry.getValue()));
                }
                continue;
            }
            appendFormField(formData, entry.getKey(), String.valueOf(entry.getValue()));
        }

        ResponseEntity<String> response = restClient.post()
                .uri(pushUrl)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("Authorization", "key=" + appSecret)
                .body(formData.toString())
                .retrieve()
                .toEntity(String.class);

        if (response.getStatusCode() == HttpStatus.OK) {
            return response.getBody();
        } else {
            throw new RuntimeException("小米推送请求失败: " + response.getStatusCode());
        }
    }

    private static void appendFormField(StringBuilder formData, String key, String value) {
        if (formData.length() > 0) {
            formData.append("&");
        }
        formData.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                .append("=")
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    @Override
    public String getProviderName() {
        return "Xiaomi";
    }

    @Override
    public boolean supportsPlatform(PlatformType platformType) {
        return platformType == PlatformType.ANDROID;
    }

    @Override
    public boolean isAvailable() {
        return enabled && appSecret != null && packageName != null;
    }
}

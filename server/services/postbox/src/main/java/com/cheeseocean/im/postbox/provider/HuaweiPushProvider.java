package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 基于华为 Push Kit 的 Android 离线推送通道实现。
 *
 * @author xxxcrel
 */
@Service
public class HuaweiPushProvider implements PushProvider {

    private static final Logger logger = CommonLoggers.POSTBOX;

    @Value("${cheeseim.push.huawei.enabled:false}")
    private boolean enabled;

    @Value("${cheeseim.push.huawei.app-id:}")
    private String appId;

    @Value("${cheeseim.push.huawei.app-secret:}")
    private String appSecret;

    @Value("${cheeseim.push.huawei.auth-url:https://oauth-login.cloud.huawei.com/oauth2/v3/token}")
    private String authUrl;

    @Value("${cheeseim.push.huawei.push-url:https://push-api.cloud.huawei.com/v1}")
    private String pushUrl;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RestClient restClient;

    private final ObjectMapper objectMapper;

    private final Object tokenRefreshLock = new Object();
    private volatile String accessToken;
    private volatile long tokenExpireTime;

    public HuaweiPushProvider(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        if (!enabled) {
            logger.info("华为推送服务已禁用");
            return;
        }

        try {
            if (appId == null || appId.trim().isEmpty() ||
                    appSecret == null || appSecret.trim().isEmpty()) {
                logger.warn("华为推送配置不完整，跳过初始化");
                return;
            }

            refreshAccessToken();

            logger.info("华为推送服务初始化成功: appId={}", appId);

        } catch (Exception e) {
            logger.error("华为推送服务初始化失败", e);
            enabled = false;
        }
    }

    @Override
    public PushResult sendPush(PushMessage pushMessage) {
        if (!isAvailable()) {
            return PushResult.terminalFailure("华为推送服务不可用", getProviderName());
        }

        try {
            String deviceToken = pushMessage.getDeviceToken();
            if (deviceToken == null || deviceToken.trim().isEmpty()) {
                return PushResult.terminalFailure("设备Token不能为空", getProviderName());
            }

            String bearerToken = resolveAccessToken();

            Map<String, Object> message = buildPushMessage(pushMessage);

            long startTime = System.currentTimeMillis();
            String response = sendPushRequest(message, bearerToken);
            long responseTime = System.currentTimeMillis() - startTime;

            Map<String, Object> responseMap = objectMapper.readValue(response, MAP_TYPE);
            String code = responseMap.get("code") == null ? "" : responseMap.get("code").toString();

            if ("80000000".equals(code)) {
                String requestId = responseMap.get("requestId") != null ?
                        responseMap.get("requestId").toString() : null;

                PushResult result = PushResult.success(requestId, getProviderName());
                result.setResponseTime(responseTime);
                result.setMessageID(pushMessage.getMessageID());

                logger.debug("华为推送成功: userID={}, deviceToken={}, requestId={}, responseTime={}ms",
                        pushMessage.getUserID(),
                        maskToken(deviceToken),
                        requestId,
                        responseTime);

                return result;
            } else {
                if ("80200003".equals(code)) {
                    // 仅当当前缓存仍为本次失败的旧令牌时才在锁内失效，防止并发覆盖刚刷新的有效令牌。
                    invalidateAccessTokenIfMatches(bearerToken);
                }
                String msg = responseMap.get("msg") != null ? responseMap.get("msg").toString() : "未知错误";
                PushResult result = isRetryableHuaweiCode(code)
                        ? PushResult.retryableFailure("华为推送失败: " + code + " - " + msg, getProviderName())
                        : PushResult.terminalFailure("华为推送失败: " + code + " - " + msg, getProviderName());
                result.setResponseTime(responseTime);
                result.setMessageID(pushMessage.getMessageID());

                logger.warn("华为推送失败: userID={}, deviceToken={}, code={}, msg={}",
                        pushMessage.getUserID(),
                        maskToken(deviceToken),
                        code,
                        msg);

                return result;
            }

        } catch (Exception e) {
            logger.error("华为推送异常: userID={}", pushMessage.getUserID(), e);
            return PushResult.fromException("华为推送异常: ", e, getProviderName());
        }
    }

    private boolean isRetryableHuaweiCode(String code) {
        return "81000001".equals(code) || "82000005".equals(code) || "80200003".equals(code);
    }

    Map<String, Object> buildPushMessage(PushMessage pushMessage) {
        Map<String, Object> message = new HashMap<>();

        Map<String, Object> notification = new HashMap<>();
        if (pushMessage.getTitle() != null && !pushMessage.getTitle().trim().isEmpty()) {
            notification.put("title", pushMessage.getTitle());
        }
        if (pushMessage.getContent() != null && !pushMessage.getContent().trim().isEmpty()) {
            notification.put("body", pushMessage.getContent());
        }

        Map<String, Object> androidNotification = new HashMap<>();
        if (pushMessage.getSound() != null && !pushMessage.getSound().trim().isEmpty()) {
            androidNotification.put("sound", pushMessage.getSound());
        }
        androidNotification.put("default_sound", true);
        androidNotification.put("channel_id", "default");

        Map<String, Object> clickAction = new HashMap<>();
        clickAction.put("type", 1);
        androidNotification.put("click_action", clickAction);

        notification.put("android", androidNotification);
        message.put("notification", notification);

        Map<String, String> data = PushPayloadFields.toStringMap(pushMessage);
        if (pushMessage.getPushType() != null) {
            data.put("pushType", pushMessage.getPushType().toString());
        }

        if (!data.isEmpty()) {
            try {
                message.put("data", objectMapper.writeValueAsString(data));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize Huawei push payload", e);
            }
        }

        Map<String, Object> android = new HashMap<>();
        android.put("collapse_key", -1);
        android.put("urgency", "HIGH");
        android.put("ttl", "86400s");
        message.put("android", android);

        List<String> tokens = Arrays.asList(pushMessage.getDeviceToken());
        message.put("token", tokens);

        return message;
    }

    private String sendPushRequest(Map<String, Object> message, String bearerToken) throws Exception {
        String url = pushUrl + "/" + appId + "/messages:send";

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("validate_only", false);
        requestBody.put("message", message);

        ResponseEntity<String> response = restClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(bearerToken))
                .body(requestBody)
                .retrieve()
                .toEntity(String.class);

        if (response.getStatusCode() == HttpStatus.OK) {
            return response.getBody();
        } else {
            throw new RuntimeException("华为推送请求失败: " + response.getStatusCode());
        }
    }

    private String resolveAccessToken() throws Exception {
        String current = this.accessToken;
        if (current != null && System.currentTimeMillis() < this.tokenExpireTime) {
            return current;
        }
        return refreshAccessToken();
    }

    private void invalidateAccessTokenIfMatches(String failedToken) {
        synchronized (tokenRefreshLock) {
            if (Objects.equals(this.accessToken, failedToken)) {
                this.accessToken = null;
                this.tokenExpireTime = 0L;
            }
        }
    }

    private String refreshAccessToken() throws Exception {
        synchronized (tokenRefreshLock) {
            String current = this.accessToken;
            if (current != null && System.currentTimeMillis() < this.tokenExpireTime) {
                return current;
            }
            String body = "grant_type=client_credentials"
                    + "&client_id=" + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                    + "&client_secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8);

            ResponseEntity<String> response = restClient.post()
                    .uri(authUrl)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);

            if (response.getStatusCode() == HttpStatus.OK) {
                Map<String, Object> responseMap = objectMapper.readValue(response.getBody(), MAP_TYPE);

                String refreshed = responseMap.get("access_token").toString();
                this.accessToken = refreshed;
                Integer expiresIn = Integer.parseInt(responseMap.get("expires_in").toString());
                // 提前 5 分钟触发令牌刷新。
                this.tokenExpireTime = System.currentTimeMillis() + (expiresIn - 300) * 1000L;

                logger.info("华为推送访问令牌已刷新: expiresIn={}", expiresIn);
                return refreshed;
            } else {
                throw new RuntimeException("获取华为推送访问令牌失败: " + response.getStatusCode());
            }
        }
    }

    @Override
    public String getProviderName() {
        return "Huawei";
    }

    @Override
    public boolean supportsPlatform(PlatformType platformType) {
        return platformType == PlatformType.ANDROID;
    }

    @Override
    public boolean isAvailable() {
        return enabled && appId != null && appSecret != null;
    }

    private String maskToken(String token) {
        if (token == null || token.length() < 10) {
            return "***";
        }
        return token.substring(0, 6) + "***" + token.substring(token.length() - 4);
    }
}

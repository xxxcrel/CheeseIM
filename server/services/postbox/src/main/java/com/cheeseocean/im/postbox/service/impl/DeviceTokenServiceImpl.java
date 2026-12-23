package com.cheeseocean.im.postbox.service.impl;

import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisClusterNode;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Redis 设备推送 Token 存储与过期清理服务。
 *
 * @author xxxcrel
 */
@Service
public class DeviceTokenServiceImpl {

    private static final Logger logger = CommonLoggers.POSTBOX;

    private static final String DEVICE_TOKEN_KEY_PREFIX = "cheese_im:device_token:";
    private static final String USER_DEVICE_TOKEN_KEY_PREFIX = "cheese_im:user_device_token:";
    private static final String TOKEN_ACTIVE_TIME_KEY_PREFIX = "cheese_im:token_active_time:";
    private static final String VENDOR_FIELD_PREFIX = "vendor:";
    private static final String CLEANUP_LOCK_KEY = "cheese_im:lock:device_token_cleanup";
    private static final Duration CLEANUP_LOCK_TTL = Duration.ofMinutes(5);
    private static final int CLEANUP_GRACE_DAYS = 7;
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);
    private static final int CLEANUP_SCAN_COUNT = 200;
    private static final int CLEANUP_MGET_BATCH_SIZE = 200;
    private static final int MAX_CLEANUP_KEYS_PER_RUN = 50_000;
    private static final long ACTIVE_TTL_TOUCH_INTERVAL_MS = Duration.ofHours(6).toMillis();
    private static final int ACTIVE_TTL_TOUCH_CACHE_MAX_ENTRIES = 200_000;

    private final StringRedisTemplate redisTemplate;
    private final int cacheExpireDays;
    // 节流活跃用户设备 Token 续期写操作，避免每次离线推送都触发重复 EXPIRE/HSET。
    private final BoundedLocalCache<String, Boolean> activeTouchThrottleCache =
            new BoundedLocalCache<>(ACTIVE_TTL_TOUCH_CACHE_MAX_ENTRIES);

    public DeviceTokenServiceImpl(
            StringRedisTemplate redisTemplate,
            @Value("${cheeseim.push.device-token.cache-expire-days:30}") int cacheExpireDays) {
        this.redisTemplate = redisTemplate;
        this.cacheExpireDays = cacheExpireDays;
    }

    /**
     * 设备 Token 及可选推送厂商路由标识。
     */
    public record DeviceTokenEntry(
            int platformId,
            String deviceToken,
            String vendor) {
    }

    public boolean saveDeviceToken(String userID, Integer platformID, String deviceToken) {
        return saveDeviceToken(userID, platformID, deviceToken, null);
    }

    public boolean saveDeviceToken(String userID, Integer platformID, String deviceToken, String vendor) {
        try {
            if (userID == null || userID.trim().isEmpty()
                    || platformID == null || platformID <= 0
                    || deviceToken == null || deviceToken.trim().isEmpty()) {
                logger.debug("event=device_token_invalid_param userId={} platformId={} deviceToken={}",
                        userID, platformID, SafeLogSanitizer.maskToken(deviceToken));
                return false;
            }

            String normalizedVendor = vendor == null || vendor.isBlank() ? null : vendor.trim();
            String tokenKey = DEVICE_TOKEN_KEY_PREFIX + deviceToken;
            String userTokenKey = USER_DEVICE_TOKEN_KEY_PREFIX + userID;
            String activeTimeKey = TOKEN_ACTIVE_TIME_KEY_PREFIX + deviceToken;
            long currentTime = System.currentTimeMillis();

            // 同设备换号登录时解绑旧账号的映射，防止旧账号离线推送泄露到新登录用户的设备。
            Object previousUserObj = redisTemplate.opsForHash().get(tokenKey, "userID");
            Object previousPlatformObj = redisTemplate.opsForHash().get(tokenKey, "platformID");
            if (previousUserObj != null && !userID.equals(previousUserObj.toString())) {
                String oldUserKey = USER_DEVICE_TOKEN_KEY_PREFIX + previousUserObj;
                String oldPlatformField = previousPlatformObj != null
                        ? previousPlatformObj.toString() : platformID.toString();
                redisTemplate.opsForHash().delete(oldUserKey, oldPlatformField, VENDOR_FIELD_PREFIX + oldPlatformField);
            }

            Map<String, String> tokenInfo = new HashMap<>();
            tokenInfo.put("userID", userID);
            tokenInfo.put("platformID", platformID.toString());
            tokenInfo.put("deviceToken", deviceToken);
            if (normalizedVendor != null) {
                tokenInfo.put("vendor", normalizedVendor);
            }
            tokenInfo.put("createTime", String.valueOf(currentTime));
            tokenInfo.put("lastActiveTime", String.valueOf(currentTime));

            Duration expireDuration = Duration.ofDays(cacheExpireDays);
            // tokenKey 与 activeTimeKey 多保留 7 天宽限期，确保定时清理任务能扫描到超期活跃时间并摘除 userTokenKey 死字段。
            Duration cleanupGraceDuration = Duration.ofDays(cacheExpireDays + CLEANUP_GRACE_DAYS);
            redisTemplate.opsForHash().putAll(tokenKey, tokenInfo);
            redisTemplate.expire(tokenKey, cleanupGraceDuration);

            redisTemplate.opsForHash().put(userTokenKey, platformID.toString(), deviceToken);
            String vendorField = VENDOR_FIELD_PREFIX + platformID;
            if (normalizedVendor != null) {
                redisTemplate.opsForHash().put(userTokenKey, vendorField, normalizedVendor);
            } else {
                redisTemplate.opsForHash().delete(userTokenKey, vendorField);
            }
            redisTemplate.expire(userTokenKey, expireDuration);

            redisTemplate.opsForValue().set(activeTimeKey, String.valueOf(currentTime), cleanupGraceDuration);

            logger.debug("event=device_token_saved userId={} platformId={} vendor={} deviceToken={}",
                    userID, platformID, normalizedVendor, SafeLogSanitizer.maskToken(deviceToken));
            return true;
        } catch (Exception e) {
            logger.error("event=device_token_save_failed userId={} platformId={} deviceToken={}",
                    userID, platformID, SafeLogSanitizer.maskToken(deviceToken),
                    SafeLogSanitizer.sanitizeThrowable(e));
            return false;
        }
    }

    public String getDeviceToken(String userID, Integer platformID) {
        try {
            String deviceToken = lookupDeviceToken(userID, platformID);
            if (deviceToken != null) {
                touchTokenActiveTime(deviceToken);
            }
            logger.debug("event=device_token_loaded userId={} platformId={} found={}",
                    userID, platformID, deviceToken != null);
            return deviceToken;
        } catch (Exception e) {
            logger.error("event=device_token_load_failed userId={} platformId={}",
                    userID, platformID, SafeLogSanitizer.sanitizeThrowable(e));
            return null;
        }
    }

    public Map<Integer, String> getUserDeviceTokens(String userID) {
        Map<Integer, String> result = new HashMap<>();
        try {
            if (userID == null || userID.trim().isEmpty()) {
                return result;
            }
            String userTokenKey = USER_DEVICE_TOKEN_KEY_PREFIX + userID;
            Map<Object, Object> tokenMap = redisTemplate.opsForHash().entries(userTokenKey);
            if (tokenMap != null && !tokenMap.isEmpty()) {
                for (Map.Entry<Object, Object> entry : tokenMap.entrySet()) {
                    String rawKey = entry.getKey() == null ? "" : entry.getKey().toString();
                    if (rawKey.startsWith(VENDOR_FIELD_PREFIX)) {
                        continue;
                    }
                    try {
                        Integer platformID = Integer.parseInt(rawKey);
                        result.put(platformID, entry.getValue().toString());
                    } catch (NumberFormatException e) {
                        logger.warn("event=device_token_platform_parse_failed key={}", entry.getKey());
                    }
                }
            }
            logger.debug("event=device_tokens_loaded userId={} count={}", userID, result.size());
        } catch (Exception e) {
            logger.error("event=device_tokens_load_failed userId={}", userID,
                    SafeLogSanitizer.sanitizeThrowable(e));
        }
        return result;
    }

    /**
     * 获取用户所有设备 Token 及其可选推送厂商通道标识。
     */
    /**
     * 读取用户设备 Token 列表，以 {@link Optional} 区分“真实查到空列表”与未配置场景，
     * 避免调用方在用户无设备 Token 时退回二次 {@code HGETALL}。
     */
    public Optional<List<DeviceTokenEntry>> findUserDeviceTokenEntries(String userID) {
        return Optional.of(getUserDeviceTokenEntries(userID));
    }

    public List<DeviceTokenEntry> getUserDeviceTokenEntries(String userID) {
        List<DeviceTokenEntry> entries = new ArrayList<>();
        try {
            if (userID == null || userID.trim().isEmpty()) {
                return entries;
            }
            String userTokenKey = USER_DEVICE_TOKEN_KEY_PREFIX + userID;
            Map<Object, Object> tokenMap = redisTemplate.opsForHash().entries(userTokenKey);
            if (tokenMap == null || tokenMap.isEmpty()) {
                return entries;
            }
            for (Map.Entry<Object, Object> entry : tokenMap.entrySet()) {
                String rawKey = entry.getKey() == null ? "" : entry.getKey().toString();
                if (rawKey.startsWith(VENDOR_FIELD_PREFIX)) {
                    continue;
                }
                try {
                    int platformID = Integer.parseInt(rawKey);
                    Object vendorObj = tokenMap.get(VENDOR_FIELD_PREFIX + platformID);
                    String vendor = vendorObj == null ? null : vendorObj.toString();
                    entries.add(new DeviceTokenEntry(platformID, entry.getValue().toString(), vendor));
                } catch (NumberFormatException e) {
                    logger.warn("event=device_token_platform_parse_failed key={}", entry.getKey());
                }
            }
            if (!entries.isEmpty()) {
                touchUserTokensIfDue(userID, userTokenKey, entries);
            }
        } catch (Exception e) {
            logger.error("event=device_token_entries_load_failed userId={}", userID,
                    SafeLogSanitizer.sanitizeThrowable(e));
            throw new IllegalStateException("Device token store unavailable for userID=" + userID, e);
        }
        return entries;
    }

    public boolean removeDeviceToken(String userID, Integer platformID) {
        try {
            String deviceToken = lookupDeviceToken(userID, platformID);
            if (deviceToken == null) {
                return userID != null && !userID.trim().isEmpty() && platformID != null && platformID > 0;
            }

            redisTemplate.delete(DEVICE_TOKEN_KEY_PREFIX + deviceToken);
            redisTemplate.opsForHash().delete(
                    USER_DEVICE_TOKEN_KEY_PREFIX + userID,
                    platformID.toString(),
                    VENDOR_FIELD_PREFIX + platformID);
            redisTemplate.delete(TOKEN_ACTIVE_TIME_KEY_PREFIX + deviceToken);

            logger.debug("event=device_token_removed userId={} platformId={} deviceToken={}",
                    userID, platformID, SafeLogSanitizer.maskToken(deviceToken));
            return true;
        } catch (Exception e) {
            logger.error("event=device_token_remove_failed userId={} platformId={}",
                    userID, platformID, SafeLogSanitizer.sanitizeThrowable(e));
            return false;
        }
    }

    public boolean updateTokenActiveTime(String userID, Integer platformID) {
        try {
            String deviceToken = lookupDeviceToken(userID, platformID);
            if (deviceToken == null) {
                return false;
            }
            touchTokenActiveTime(deviceToken);
            return true;
        } catch (Exception e) {
            logger.error("event=device_token_touch_failed userId={} platformId={}",
                    userID, platformID, SafeLogSanitizer.sanitizeThrowable(e));
            return false;
        }
    }

    /**
     * 通过分布式锁与 Cluster 兼容的按主节点游标 SCAN 清理过期设备 Token，避免多副本并发扫描或 Cluster 不兼容。
     */
    public int cleanupExpiredTokens() {
        String lockOwner = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(CLEANUP_LOCK_KEY, lockOwner, CLEANUP_LOCK_TTL);
        if (!Boolean.TRUE.equals(acquired)) {
            logger.debug("event=device_token_cleanup_skipped reason=lease_held");
            return 0;
        }
        int cleanedCount = 0;
        long expireTime = System.currentTimeMillis() - (cacheExpireDays * 24L * 60L * 60L * 1000L);
        ScanOptions options = ScanOptions.scanOptions()
                .match(TOKEN_ACTIVE_TIME_KEY_PREFIX + "*")
                .count(CLEANUP_SCAN_COUNT)
                .build();
        try {
            List<String> keys = scanActiveTimeKeys(options);
            for (int start = 0; start < keys.size(); start += CLEANUP_MGET_BATCH_SIZE) {
                int end = Math.min(keys.size(), start + CLEANUP_MGET_BATCH_SIZE);
                List<String> batchKeys = keys.subList(start, end);
                List<String> values = redisTemplate.opsForValue().multiGet(batchKeys);
                if (values == null) {
                    continue;
                }
                for (int i = 0; i < batchKeys.size() && i < values.size(); i++) {
                    String activeTimeKey = batchKeys.get(i);
                    String activeTimeStr = values.get(i);
                    if (activeTimeStr == null) {
                        continue;
                    }
                    try {
                        long activeTime = Long.parseLong(activeTimeStr);
                        if (activeTime >= expireTime) {
                            continue;
                        }
                        String deviceToken = activeTimeKey.substring(TOKEN_ACTIVE_TIME_KEY_PREFIX.length());
                        Map<Object, Object> tokenInfo = redisTemplate.opsForHash().entries(DEVICE_TOKEN_KEY_PREFIX + deviceToken);
                        if (tokenInfo != null && !tokenInfo.isEmpty()) {
                            String userID = (String) tokenInfo.get("userID");
                            Object platformIDObj = tokenInfo.get("platformID");
                            if (userID != null && platformIDObj != null
                                    && removeDeviceToken(userID, Integer.parseInt(platformIDObj.toString()))) {
                                cleanedCount++;
                            }
                        }
                    } catch (Exception e) {
                        logger.warn("event=device_token_cleanup_item_failed key={}",
                                SafeLogSanitizer.maskPrefixedToken(activeTimeKey, TOKEN_ACTIVE_TIME_KEY_PREFIX),
                                SafeLogSanitizer.sanitizeThrowable(e));
                    }
                }
            }
            logger.info("event=device_token_cleanup_completed cleanedCount={}", cleanedCount);
        } catch (Exception e) {
            logger.error("event=device_token_cleanup_failed", SafeLogSanitizer.sanitizeThrowable(e));
        } finally {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(CLEANUP_LOCK_KEY), lockOwner);
        }
        return cleanedCount;
    }

    private List<String> scanActiveTimeKeys(ScanOptions options) {
        List<String> keys = new ArrayList<>();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            if (connection instanceof RedisClusterConnection clusterConnection) {
                for (RedisClusterNode node : clusterConnection.clusterGetNodes()) {
                    if (!node.isMaster()) {
                        continue;
                    }
                    try (Cursor<byte[]> cursor = clusterConnection.scan(node, options)) {
                        while (cursor.hasNext() && keys.size() < MAX_CLEANUP_KEYS_PER_RUN) {
                            keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                        }
                    }
                    if (keys.size() >= MAX_CLEANUP_KEYS_PER_RUN) {
                        break;
                    }
                }
            } else {
                try (Cursor<byte[]> cursor = connection.keyCommands().scan(options)) {
                    while (cursor.hasNext() && keys.size() < MAX_CLEANUP_KEYS_PER_RUN) {
                        keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                    }
                }
            }
            return null;
        });
        return keys;
    }

    private String lookupDeviceToken(String userID, Integer platformID) {
        if (userID == null || userID.trim().isEmpty() || platformID == null || platformID <= 0) {
            return null;
        }
        return (String) redisTemplate.opsForHash().get(USER_DEVICE_TOKEN_KEY_PREFIX + userID, platformID.toString());
    }

    private void touchUserTokensIfDue(String userID, String userTokenKey, List<DeviceTokenEntry> entries) {
        long now = System.currentTimeMillis();
        if (Boolean.TRUE.equals(activeTouchThrottleCache.getIfPresent(userID, now))) {
            return;
        }
        activeTouchThrottleCache.put(userID, Boolean.TRUE, ACTIVE_TTL_TOUCH_INTERVAL_MS, now);
        try {
            redisTemplate.expire(userTokenKey, Duration.ofDays(cacheExpireDays));
            for (DeviceTokenEntry entry : entries) {
                if (entry.deviceToken() != null && !entry.deviceToken().isBlank()) {
                    touchTokenActiveTime(entry.deviceToken());
                }
            }
        } catch (Exception e) {
            logger.debug("event=device_token_ttl_touch_failed userId={}", userID,
                    SafeLogSanitizer.sanitizeThrowable(e));
        }
    }

    private void touchTokenActiveTime(String deviceToken) {
        long currentTime = System.currentTimeMillis();
        Duration cleanupGraceDuration = Duration.ofDays(cacheExpireDays + CLEANUP_GRACE_DAYS);
        String tokenKey = DEVICE_TOKEN_KEY_PREFIX + deviceToken;
        redisTemplate.opsForHash().put(tokenKey, "lastActiveTime", String.valueOf(currentTime));
        redisTemplate.expire(tokenKey, cleanupGraceDuration);
        redisTemplate.opsForValue().set(
                TOKEN_ACTIVE_TIME_KEY_PREFIX + deviceToken,
                String.valueOf(currentTime),
                cleanupGraceDuration
        );
    }
}

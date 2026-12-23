package com.cheeseocean.im.common.core.i18n;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 服务端展示文案英文基础资源解析器。
 *
 * <p>固定从 {@code i18n/display.properties} 加载消息预览、离线推送默认摘要与网关控制提示，
 * 避免内部模块硬编码中文；客户端 UI 优先按结构化枚举（如 {@code MessagePreviewType}）本地化展示。</p>
 *
 * @author xxxcrel
 */
public class DisplayMessageResolver {

    public static final String KEY_PREVIEW_SYSTEM = "preview.system";
    public static final String KEY_PREVIEW_REVOKE_SELF = "preview.revoke.self";
    public static final String KEY_PREVIEW_REVOKE_PEER = "preview.revoke.peer";
    public static final String KEY_PREVIEW_IMAGE = "preview.image";
    public static final String KEY_PREVIEW_VOICE = "preview.voice";
    public static final String KEY_PREVIEW_VIDEO = "preview.video";
    public static final String KEY_PREVIEW_FILE = "preview.file";
    public static final String KEY_PREVIEW_LOCATION = "preview.location";
    public static final String KEY_PUSH_TITLE_SYSTEM = "push.title.system";
    public static final String KEY_PUSH_TITLE_NEW_MESSAGE = "push.title.new_message";
    public static final String KEY_PUSH_TITLE_GROUP_MESSAGE = "push.title.group_message";
    public static final String KEY_PUSH_CONTENT_SYSTEM = "push.content.system";
    public static final String KEY_GATEWAY_CONNECTED = "gateway.connected";
    public static final String KEY_GATEWAY_KICKED_OTHER_DEVICE = "gateway.kicked.other_device";

    private static final String DEFAULT_RESOURCE_PATH = "i18n/display.properties";
    private static final DisplayMessageResolver DEFAULT_INSTANCE = new DisplayMessageResolver();

    private final Map<String, String> messages;

    public DisplayMessageResolver() {
        this(loadMessages(DEFAULT_RESOURCE_PATH));
    }

    public DisplayMessageResolver(Map<String, String> messages) {
        this.messages = messages == null ? Map.of() : Collections.unmodifiableMap(new HashMap<>(messages));
    }

    public static DisplayMessageResolver defaultResolver() {
        return DEFAULT_INSTANCE;
    }

    public String resolve(String key, String fallback) {
        if (key == null || key.isBlank()) {
            return fallback;
        }
        String value = messages.get(key);
        return value != null && !value.isBlank() ? value : fallback;
    }

    public boolean hasKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String value = messages.get(key);
        return value != null && !value.isBlank();
    }

    private static Map<String, String> loadMessages(String resourcePath) {
        ClassLoader classLoader = DisplayMessageResolver.class.getClassLoader();
        try (InputStream stream = classLoader != null
                ? classLoader.getResourceAsStream(resourcePath)
                : ClassLoader.getSystemResourceAsStream(resourcePath)) {
            if (stream == null) {
                return Map.of();
            }
            Properties properties = new Properties();
            try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            Map<String, String> loaded = new HashMap<>(properties.size());
            for (String key : properties.stringPropertyNames()) {
                String value = properties.getProperty(key);
                if (value != null) {
                    loaded.put(key, value.trim());
                }
            }
            return loaded;
        } catch (IOException ex) {
            return Map.of();
        }
    }
}

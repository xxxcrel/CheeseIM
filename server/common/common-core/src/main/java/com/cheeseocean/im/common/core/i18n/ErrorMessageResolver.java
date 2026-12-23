package com.cheeseocean.im.common.core.i18n;

import com.cheeseocean.im.common.api.enums.ErrorCode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 公共错误码英文默认文案解析器。
 *
 * <p>固定从 {@code i18n/errors.properties} 读取基础英文提示，不随 JVM 默认 Locale 变化；
 * 未知错误码或缺失配置项时回退为安全通用英文。</p>
 *
 * @author xxxcrel
 */
public class ErrorMessageResolver {

    /** 内部错误或空枚举时的通用安全兜底英文。 */
    public static final String DEFAULT_INTERNAL_MESSAGE = "Internal server error.";

    /** 未知业务码或缺失翻译键时的通用安全兜底英文。 */
    public static final String DEFAULT_REQUEST_FAILED_MESSAGE = "Request failed.";

    private static final String DEFAULT_RESOURCE_PATH = "i18n/errors.properties";

    private static final ErrorMessageResolver DEFAULT_INSTANCE = new ErrorMessageResolver();

    private final Map<String, String> messages;

    /**
     * 使用默认基础英文资源构造解析器。
     */
    public ErrorMessageResolver() {
        this(loadMessages(DEFAULT_RESOURCE_PATH));
    }

    /**
     * 使用指定键值映射构造解析器，供测试验证缺失键回退逻辑。
     */
    public ErrorMessageResolver(Map<String, String> messages) {
        this.messages = messages == null ? Map.of() : Collections.unmodifiableMap(new HashMap<>(messages));
    }

    /**
     * 返回共享默认解析器实例。
     */
    public static ErrorMessageResolver defaultResolver() {
        return DEFAULT_INSTANCE;
    }

    /**
     * 根据错误码枚举解析安全英文提示；传入 {@code null} 时返回内部错误通用提示。
     */
    public String resolve(ErrorCode errorCode) {
        if (errorCode == null) {
            return DEFAULT_INTERNAL_MESSAGE;
        }
        String message = messages.get(errorCode.name());
        if (message != null && !message.isBlank()) {
            return message;
        }
        return errorCode == ErrorCode.INTERNAL_ERROR
                ? DEFAULT_INTERNAL_MESSAGE
                : DEFAULT_REQUEST_FAILED_MESSAGE;
    }

    /**
     * 根据数字错误码解析安全英文提示；未知错误码返回通用安全提示。
     */
    public String resolve(int code) {
        return ErrorCode.findByCode(code)
                .map(this::resolve)
                .orElse(DEFAULT_REQUEST_FAILED_MESSAGE);
    }

    /**
     * 判断基础资源中是否包含指定错误码的非空英文提示。
     */
    public boolean hasMessage(ErrorCode errorCode) {
        if (errorCode == null) {
            return false;
        }
        String message = messages.get(errorCode.name());
        return message != null && !message.isBlank();
    }

    private static Map<String, String> loadMessages(String resourcePath) {
        ClassLoader classLoader = ErrorMessageResolver.class.getClassLoader();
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

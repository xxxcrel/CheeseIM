package com.cheeseocean.im.infra.ops.config;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.Logger;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link RuntimeTunable} 注解扫描、校验与运行时热更新注册表。
 *
 * <p>启动时扫描本进程所有 {@link ConfigurationProperties} Bean 及其嵌套配置对象，
 * 导出纯 JSON Schema 并在收到新配置快照时原子校验与生效。</p>
 *
 * @author xxxcrel
 */
public class RuntimeTunableRegistry {

    private static final Logger log = CommonLoggers.OPS;

    private final String moduleKey;
    private final Map<String, TunableEntry> entries = new LinkedHashMap<>();
    private final AtomicLong activeVersion = new AtomicLong(0L);

    public RuntimeTunableRegistry(
            ApplicationContext applicationContext,
            NodeIdentityProvider nodeIdentityProvider) {
        this.moduleKey = nodeIdentityProvider == null
                ? "unknown"
                : nodeIdentityProvider.getIdentity().module().getModuleKey();
        if (applicationContext != null) {
            scanApplicationContext(applicationContext);
        }
    }

    /**
     * 供单元测试直接注册目标配置对象。
     */
    RuntimeTunableRegistry(String moduleKey, Object... propertyBeans) {
        this.moduleKey = moduleKey;
        for (Object bean : propertyBeans) {
            scanBean(bean);
        }
    }

    private void scanApplicationContext(ApplicationContext applicationContext) {
        Map<String, Object> beans = applicationContext.getBeansWithAnnotation(ConfigurationProperties.class);
        for (Object bean : beans.values()) {
            scanBean(bean);
        }
        log.info("Scanned {} @RuntimeTunable config items for module={}", entries.size(), moduleKey);
    }

    private void scanBean(Object bean) {
        if (bean == null) {
            return;
        }
        // @Configuration 类会被 Spring CGLIB 增强为 $$SpringCGLIB$$ 子类，需同时剥离 AOP 代理与 CGLIB 子类
        Class<?> targetClass = ClassUtils.getUserClass(AopUtils.getTargetClass(bean));
        ConfigurationProperties cp = AnnotationUtils.findAnnotation(targetClass, ConfigurationProperties.class);
        if (cp == null) {
            return;
        }
        String prefix = !cp.prefix().isBlank() ? cp.prefix() : cp.value();
        if (prefix.isBlank()) {
            return;
        }
        scanObject(prefix, bean, targetClass, 0);
    }

    private void scanObject(String prefix, Object target, Class<?> clazz, int depth) {
        if (target == null || depth > 3) {
            return;
        }
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                String key = prefix + "." + toKebabCase(field.getName());
                RuntimeTunable tunable = field.getAnnotation(RuntimeTunable.class);
                if (tunable != null) {
                    if (!Modifier.isFinal(field.getModifiers())) {
                        registerField(key, target, field, tunable);
                    }
                    continue;
                }
                // 嵌套配置对象常以 private final 声明（如 PostOfficeProperties.connection），必须继续下钻扫描
                Class<?> fieldType = field.getType();
                if (isNestedPropertiesType(fieldType)) {
                    try {
                        Object nested = field.get(target);
                        if (nested != null) {
                            scanObject(key, nested, fieldType, depth + 1);
                        }
                    } catch (IllegalAccessException ex) {
                        log.warn("Failed to inspect nested properties field {}", key, ex);
                    }
                }
            }
        }
    }

    private void registerField(String key, Object target, Field field, RuntimeTunable tunable) {
        Object defaultValue = readFieldValue(target, field);
        Min minAnno = field.getAnnotation(Min.class);
        Max maxAnno = field.getAnnotation(Max.class);
        Long minVal = null;
        if (minAnno != null) {
            minVal = minAnno.value();
        } else if (tunable.min() != Long.MIN_VALUE) {
            minVal = tunable.min();
        }
        Long maxVal = null;
        if (maxAnno != null) {
            maxVal = maxAnno.value();
        } else if (tunable.max() != Long.MAX_VALUE) {
            maxVal = tunable.max();
        }
        List<String> allowed = resolveAllowedValues(field, tunable);
        entries.put(key, new TunableEntry(
                key,
                target,
                field,
                tunable,
                defaultValue,
                minVal,
                maxVal,
                allowed));
    }

    public List<OpsRuntimeConfigItemDTO> listItems() {
        List<OpsRuntimeConfigItemDTO> result = new ArrayList<>(entries.size());
        for (TunableEntry entry : entries.values()) {
            OpsRuntimeConfigItemDTO dto = new OpsRuntimeConfigItemDTO();
            dto.setKey(entry.key());
            dto.setModule(moduleKey);
            dto.setGroup(entry.tunable().group().name());
            dto.setGroupDesc(entry.tunable().group().getDesc());
            dto.setDescription(entry.tunable().description());
            dto.setValueType(resolveValueType(entry.field().getType()));
            dto.setCurrentValue(readFieldValue(entry.target(), entry.field()));
            dto.setDefaultValue(entry.defaultValue());
            dto.setConfirmRequired(entry.tunable().confirmRequired());
            dto.setMinValue(entry.minValue());
            dto.setMaxValue(entry.maxValue());
            dto.setAllowedValues(entry.allowedValues());
            result.add(dto);
        }
        return result;
    }

    /**
     * 先全量校验再批量应用配置变更，避免非法参数造成半生效状态。
     */
    public synchronized List<OpsRuntimeConfigItemDTO> apply(long version, Map<String, Object> updates) {
        if (updates == null || updates.isEmpty()) {
            if (version > activeVersion.get()) {
                activeVersion.set(version);
            }
            return listItems();
        }
        Map<TunableEntry, Object> validated = new LinkedHashMap<>();
        for (Map.Entry<String, Object> pair : updates.entrySet()) {
            TunableEntry entry = entries.get(pair.getKey());
            if (entry == null) {
                throw new IllegalArgumentException("Unknown @RuntimeTunable config key: " + pair.getKey());
            }
            Object converted = convertAndValidate(entry, pair.getValue());
            validated.put(entry, converted);
        }
        for (Map.Entry<TunableEntry, Object> pair : validated.entrySet()) {
            try {
                pair.getKey().field().set(pair.getKey().target(), pair.getValue());
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException("Failed to set config key: " + pair.getKey().key(), ex);
            }
        }
        if (version > activeVersion.get()) {
            activeVersion.set(version);
        }
        log.info("Applied {} runtime config updates: module={}, version={}",
                validated.size(), moduleKey, activeVersion.get());
        return listItems();
    }

    public long activeVersion() {
        return activeVersion.get();
    }

    private Object convertAndValidate(TunableEntry entry, Object rawValue) {
        if (rawValue == null) {
            throw new IllegalArgumentException("Config value must not be null: " + entry.key());
        }
        Class<?> type = entry.field().getType();
        if (type == boolean.class || type == Boolean.class) {
            if (rawValue instanceof Boolean b) {
                return b;
            }
            String s = String.valueOf(rawValue).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s) || "false".equals(s)) {
                return Boolean.parseBoolean(s);
            }
            throw new IllegalArgumentException("Invalid boolean for " + entry.key() + ": " + rawValue);
        }
        if (type == int.class || type == Integer.class) {
            long num = parseLongValue(entry.key(), rawValue);
            validateBounds(entry, num);
            return (int) num;
        }
        if (type == long.class || type == Long.class) {
            long num = parseLongValue(entry.key(), rawValue);
            validateBounds(entry, num);
            return num;
        }
        if (type == String.class) {
            String str = String.valueOf(rawValue).trim();
            if (!entry.allowedValues().isEmpty() && !entry.allowedValues().contains(str)) {
                throw new IllegalArgumentException(
                        "Invalid value for " + entry.key() + ": " + str + ", allowed=" + entry.allowedValues());
            }
            return str;
        }
        throw new IllegalArgumentException("Unsupported tunable type " + type.getSimpleName() + " for " + entry.key());
    }

    private static long parseLongValue(String key, Object rawValue) {
        if (rawValue instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(rawValue).trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid number for " + key + ": " + rawValue, ex);
        }
    }

    private static void validateBounds(TunableEntry entry, long num) {
        if (entry.minValue() != null && num < entry.minValue()) {
            throw new IllegalArgumentException(entry.key() + " must be >= " + entry.minValue() + ", got " + num);
        }
        if (entry.maxValue() != null && num > entry.maxValue()) {
            throw new IllegalArgumentException(entry.key() + " must be <= " + entry.maxValue() + ", got " + num);
        }
    }

    private static List<String> resolveAllowedValues(Field field, RuntimeTunable tunable) {
        if (tunable.allowedValues().length > 0) {
            return List.of(tunable.allowedValues());
        }
        if (field.getType().isEnum()) {
            return Arrays.stream(field.getType().getEnumConstants())
                    .map(Object::toString)
                    .toList();
        }
        return Collections.emptyList();
    }

    private static String resolveValueType(Class<?> type) {
        if (type == boolean.class || type == Boolean.class) {
            return "BOOLEAN";
        }
        if (type == int.class || type == Integer.class) {
            return "INTEGER";
        }
        if (type == long.class || type == Long.class) {
            return "LONG";
        }
        return "STRING";
    }

    private static boolean isNestedPropertiesType(Class<?> type) {
        if (type.isPrimitive() || type.isEnum() || type.isArray()) {
            return false;
        }
        String name = type.getName();
        return name.startsWith("com.cheeseocean.im.");
    }

    private static Object readFieldValue(Object target, Field field) {
        try {
            return field.get(target);
        } catch (IllegalAccessException ex) {
            return null;
        }
    }

    static String toKebabCase(String camelCase) {
        StringBuilder sb = new StringBuilder(camelCase.length() + 4);
        for (int i = 0; i < camelCase.length(); i++) {
            char ch = camelCase.charAt(i);
            if (Character.isUpperCase(ch)) {
                if (i > 0) {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private record TunableEntry(
            String key,
            Object target,
            Field field,
            RuntimeTunable tunable,
            Object defaultValue,
            Long minValue,
            Long maxValue,
            List<String> allowedValues) {
    }
}

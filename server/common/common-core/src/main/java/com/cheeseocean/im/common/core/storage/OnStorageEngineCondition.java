package com.cheeseocean.im.common.core.storage;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Map;

/**
 * {@link ConditionalOnStorageEngine} 的条件判定实现。
 *
 * @author xxxcrel
 */
public class OnStorageEngineCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Map<String, Object> attrs = metadata.getAnnotationAttributes(ConditionalOnStorageEngine.class.getName());
        if (attrs == null) {
            return false;
        }
        StorageDomain domain = (StorageDomain) attrs.get("domain");
        StorageEngineType expected = (StorageEngineType) attrs.get("engine");
        if (!StorageDomain.isEnabled(context.getEnvironment(), domain)) {
            return false;
        }
        StorageEngineType active = StorageEngineType.resolve(context.getEnvironment(), domain);
        return active == expected;
    }
}

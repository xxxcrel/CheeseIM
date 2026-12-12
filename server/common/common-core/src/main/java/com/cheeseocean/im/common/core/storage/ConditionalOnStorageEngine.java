package com.cheeseocean.im.common.core.storage;

import org.springframework.context.annotation.Conditional;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 按存储平面与存储引擎条件激活自动装配类。
 *
 * @author xxxcrel
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(OnStorageEngineCondition.class)
public @interface ConditionalOnStorageEngine {

    StorageDomain domain();

    StorageEngineType engine();
}

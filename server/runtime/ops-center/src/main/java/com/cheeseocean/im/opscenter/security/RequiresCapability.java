package com.cheeseocean.im.opscenter.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明运维管理接口所需的能力点标识，供后续无侵入接入 RBAC 鉴权实现。
 *
 * @author xxxcrel
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RequiresCapability {

    String value();
}

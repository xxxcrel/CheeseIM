package com.cheeseocean.im.common.core.queue.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明队列消费方法的注解，支持单条与批量监听配置。
 *
 * @author xxxcrel
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface QueueListener {

    String topic();

    String group();

    int concurrency() default 1;

    boolean batch() default false;

    int batchSize() default 100;

    long batchIntervalMs() default 500;

    /**
     * 批量消费时是否按消息 key 拆分成多组分别回调监听器；默认 true 兼容单 key 批次语义。
     * 内部已支持按规范会话分组合并的监听器（如 IngressEventListener）应设为 false，避免把整批拆碎。
     */
    boolean groupByKey() default true;
}

package com.cheeseocean.im.common.core.ops;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注在 {@code @ConfigurationProperties} 字段上的运行时动态配置声明。
 *
 * <p>{@code ops-agent} 启动时扫描带有该注解的字段并结合标准 {@code jakarta.validation}
 * 注解导出配置 Schema，作为控制面动态调参的单一事实源。</p>
 *
 * @author xxxcrel
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RuntimeTunable {

    /** 所属运维配置分组。 */
    RuntimeConfigGroupEnum group();

    /** 面向控制台展示的中文说明。 */
    String description();

    /** 是否属于高风险变更，true 时前端弹出二次确认框。 */
    boolean confirmRequired() default false;

    /** 可选枚举候选值，空数组表示非枚举或按字段枚举类型自动推导。 */
    String[] allowedValues() default {};

    /** 可选数值下限（Long.MIN_VALUE 表示不限，优先级低于 @Min）。 */
    long min() default Long.MIN_VALUE;

    /** 可选数值上限（Long.MAX_VALUE 表示不限，优先级低于 @Max）。 */
    long max() default Long.MAX_VALUE;
}

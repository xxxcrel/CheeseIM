package com.cheeseocean.im.infra.ops.filter;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 消息内容过滤引擎动态配置属性。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.ops.filter")
public class OpsFilterProperties {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.EMERGENCY_AND_OPS,
            description = "消息内容过滤引擎总开关",
            confirmRequired = true)
    private volatile boolean enabled = true;
}

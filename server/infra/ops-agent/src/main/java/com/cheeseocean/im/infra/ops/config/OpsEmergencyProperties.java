package com.cheeseocean.im.infra.ops.config;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 全站应急止血与只读维护动态配置属性。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.emergency")
public class OpsEmergencyProperties implements OpsEmergencyGuard {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.EMERGENCY_AND_OPS,
            description = "全站应急只读维护模式（开启后拦截写请求与上行发消息，保持历史只读）",
            confirmRequired = true)
    private volatile boolean maintenanceReadonly = false;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.EMERGENCY_AND_OPS,
            description = "群聊上行发消息总开关",
            confirmRequired = true)
    private volatile boolean groupChatSendEnabled = true;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.EMERGENCY_AND_OPS,
            description = "富媒体新上传会话准入总开关",
            confirmRequired = true)
    private volatile boolean mediaUploadEnabled = true;
}

package com.cheeseocean.im.postmaster.typing;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 输入中控制信号运行时配置（绑定 {@code cheeseim.typing.*}）。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.typing")
public class PostMasterTypingProperties {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
            description = "输入中状态默认有效时长（秒）",
            min = 3,
            max = 5)
    private volatile int defaultTtlSeconds = 4;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
            description = "允许广播输入中状态的普通群最大成员数",
            min = 1,
            max = 500)
    private volatile int maxNormalGroupMembers = 100;
}

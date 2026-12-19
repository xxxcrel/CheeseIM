package com.cheeseocean.im.postmaster.mutation;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 消息撤回与变更运行时配置（绑定 {@code cheeseim.message-mutation.*}）。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.message-mutation")
public class PostMasterMessageMutationProperties {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
            description = "普通用户发送消息后的允许撤回时间窗（秒）",
            min = 1,
            max = 86_400)
    private volatile long revokeWindowSeconds = 120L;
}

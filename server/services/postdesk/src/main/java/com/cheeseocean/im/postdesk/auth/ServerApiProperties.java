package com.cheeseocean.im.postdesk.auth;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 业务后端 Server-to-Server（{@code /api/server/**}）内网管理入口安全配置。
 *
 * <p>同端口隔离策略：强制校验 {@code X-IM-Server-Secret}（支持新旧双密钥平滑轮换），
 * 未配置密钥时默认 fail-closed 拒绝全部管理请求；可选配置 {@code allowedIps} 叠加内网 IP/CIDR 白名单。</p>
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.server-api")
public class ServerApiProperties {

    /** 当前生效的 S2S 管理密钥（建议至少 16 字节）；为空时拒绝所有 /api/server/** 请求。 */
    private String secret = "";
    /** 可选上一代 S2S 密钥，用于零停机密钥轮换。 */
    private String previousSecret = "";
    /** 可选允许调用的客户端 IP/CIDR 白名单（逗号分隔，如 127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
            description = "S2S 管理接口 /api/server/** 允许来源 IP/CIDR 白名单（逗号分隔）",
            confirmRequired = true)
    private volatile String allowedIps = "";
}

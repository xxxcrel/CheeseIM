package com.cheeseocean.im.infra.ops;

import org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/**
 * 挂载于 Spring Boot Servlet 管理上下文的 {@code /ops/**} 控制器装配，仅对 Web 服务生效并确保只暴露在管理端口。
 *
 * @author xxxcrel
 */
@ManagementContextConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(OpsAgentService.class)
@ConditionalOnProperty(prefix = "cheeseim.ops.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpsAgentManagementConfiguration {

    @Bean
    public OpsAgentEndpointController opsAgentEndpointController(OpsAgentService opsAgentService) {
        return new OpsAgentEndpointController(opsAgentService);
    }
}

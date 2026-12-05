package com.cheeseocean.im.apiserver.auth;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * api-server 边缘本地 JWT 验签配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.api-server.local-auth")
public class ApiLocalAuthProperties {

    private boolean enabled = false;
    private String jwtSecret = "";
}

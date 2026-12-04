package com.cheeseocean.im.apiserver.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * api-server 边缘本地 JWT 验签配置。
 */
@Component
@ConfigurationProperties(prefix = "cheeseim.api-server.local-auth")
public class ApiLocalAuthProperties {

    private boolean enabled = false;
    private String jwtSecret = "";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getJwtSecret() {
        return jwtSecret;
    }

    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret;
    }
}

package com.cheeseocean.im.opscenter.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册 {@link OpsCapabilityInterceptor} 至 {@code /ops-api/**} 路径。
 *
 * @author xxxcrel
 */
@Configuration
public class OpsCenterWebMvcConfigurer implements WebMvcConfigurer {

    private final OpsCapabilityInterceptor capabilityInterceptor;

    public OpsCenterWebMvcConfigurer(OpsCapabilityInterceptor capabilityInterceptor) {
        this.capabilityInterceptor = capabilityInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(capabilityInterceptor).addPathPatterns("/ops-api/**");
    }
}

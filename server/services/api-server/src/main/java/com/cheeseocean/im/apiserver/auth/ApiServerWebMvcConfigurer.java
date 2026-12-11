package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.apiserver.interceptor.ApiIdempotencyInterceptor;
import com.cheeseocean.im.apiserver.interceptor.ApiUserRateLimitInterceptor;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * 注册 API Server 侧的 MVC 参数解析器与鉴权/限流/幂等拦截器。
 *
 * @author xxxcrel
 */
@Configuration
public class ApiServerWebMvcConfigurer implements WebMvcConfigurer {

    private final CurrentPrincipalArgumentResolver currentPrincipalArgumentResolver;
    private final ApiAuthenticationInterceptor apiAuthenticationInterceptor;
    private final ServerApiAuthInterceptor serverApiAuthInterceptor;
    private final ApiUserRateLimitInterceptor apiUserRateLimitInterceptor;
    private final ApiIdempotencyInterceptor apiIdempotencyInterceptor;

    @Autowired
    public ApiServerWebMvcConfigurer(
            CurrentPrincipalArgumentResolver currentPrincipalArgumentResolver,
            ApiAuthenticationInterceptor apiAuthenticationInterceptor,
            ObjectProvider<ServerApiAuthInterceptor> serverApiAuthInterceptorProvider,
            ObjectProvider<ApiUserRateLimitInterceptor> apiUserRateLimitInterceptorProvider,
            ApiIdempotencyInterceptor apiIdempotencyInterceptor) {
        this.currentPrincipalArgumentResolver = currentPrincipalArgumentResolver;
        this.apiAuthenticationInterceptor = apiAuthenticationInterceptor;
        this.serverApiAuthInterceptor = serverApiAuthInterceptorProvider.getIfAvailable();
        this.apiUserRateLimitInterceptor = apiUserRateLimitInterceptorProvider.getIfAvailable();
        this.apiIdempotencyInterceptor = apiIdempotencyInterceptor;
    }

    public ApiServerWebMvcConfigurer(
            CurrentPrincipalArgumentResolver currentPrincipalArgumentResolver,
            ApiAuthenticationInterceptor apiAuthenticationInterceptor,
            ApiIdempotencyInterceptor apiIdempotencyInterceptor) {
        this.currentPrincipalArgumentResolver = currentPrincipalArgumentResolver;
        this.apiAuthenticationInterceptor = apiAuthenticationInterceptor;
        this.serverApiAuthInterceptor = null;
        this.apiUserRateLimitInterceptor = null;
        this.apiIdempotencyInterceptor = apiIdempotencyInterceptor;
    }

    @Override
    public void addArgumentResolvers(@NonNull List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(currentPrincipalArgumentResolver);
    }

    @Override
    public void addInterceptors(@NonNull InterceptorRegistry registry) {
        if (serverApiAuthInterceptor != null) {
            registry.addInterceptor(serverApiAuthInterceptor)
                    .addPathPatterns("/api/server/**")
                    .order(-110);
        }
        registry.addInterceptor(apiAuthenticationInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/server/**")
                .order(-100);
        if (apiUserRateLimitInterceptor != null) {
            registry.addInterceptor(apiUserRateLimitInterceptor)
                    .addPathPatterns("/api/**")
                    .excludePathPatterns("/api/server/**")
                    .order(-90);
        }
        registry.addInterceptor(apiIdempotencyInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/server/**");
    }
}

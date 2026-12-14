package com.shoppilot.gateway.config;

import com.shoppilot.gateway.web.OpsAuthorizationInterceptor;
import com.shoppilot.gateway.web.PlatformAuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC 级守卫注册。AuthFilter 先写 {@link com.shoppilot.gateway.identity.TenantContext}，
 * interceptor 后判角色/运维凭证，顺序由 Spring 的 filter → interceptor 保证。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final OpsAuthorizationInterceptor opsAuthorization;
    private final PlatformAuthInterceptor platformAuth;

    public WebMvcConfig(OpsAuthorizationInterceptor opsAuthorization, PlatformAuthInterceptor platformAuth) {
        this.opsAuthorization = opsAuthorization;
        this.platformAuth = platformAuth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(opsAuthorization).addPathPatterns("/api/v1/support/ops/**");
        // B15-SP：平台身份走独立守卫，与 /ops/** 规则完全分离，既有断言零改动。
        registry.addInterceptor(platformAuth).addPathPatterns("/api/v1/support/platform/**");
    }
}

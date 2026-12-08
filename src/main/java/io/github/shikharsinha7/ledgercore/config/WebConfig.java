package io.github.shikharsinha7.ledgercore.config;

import io.github.shikharsinha7.ledgercore.api.AdminTokenInterceptor;
import io.github.shikharsinha7.ledgercore.api.ApiKeyInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Every {@code /v1} request must carry a tenant's API key, which says which tenant it's for. Every {@code /admin}
 * request must carry the admin token instead: admin endpoints work across tenants. The actuator endpoints need
 * neither.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final ApiKeyInterceptor apiKeyInterceptor;
    private final AdminTokenInterceptor adminTokenInterceptor;

    public WebConfig(ApiKeyInterceptor apiKeyInterceptor, AdminTokenInterceptor adminTokenInterceptor) {
        this.apiKeyInterceptor = apiKeyInterceptor;
        this.adminTokenInterceptor = adminTokenInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(apiKeyInterceptor).addPathPatterns("/v1/**");
        registry.addInterceptor(adminTokenInterceptor).addPathPatterns("/admin/**");
    }
}

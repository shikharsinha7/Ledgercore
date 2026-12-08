package io.github.shikharsinha7.ledgercore.config;

import io.github.shikharsinha7.ledgercore.api.AdminTokenInterceptor;
import io.github.shikharsinha7.ledgercore.api.TenantInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Every {@code /v1} request must say which tenant it's for. Every {@code /admin} request must carry the admin token
 * instead: admin endpoints work across tenants. The actuator endpoints need neither.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final TenantInterceptor tenantInterceptor;
    private final AdminTokenInterceptor adminTokenInterceptor;

    public WebConfig(TenantInterceptor tenantInterceptor, AdminTokenInterceptor adminTokenInterceptor) {
        this.tenantInterceptor = tenantInterceptor;
        this.adminTokenInterceptor = adminTokenInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(tenantInterceptor).addPathPatterns("/v1/**");
        registry.addInterceptor(adminTokenInterceptor).addPathPatterns("/admin/**");
    }
}

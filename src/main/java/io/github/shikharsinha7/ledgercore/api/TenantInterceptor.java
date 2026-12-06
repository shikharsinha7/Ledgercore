package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * TEMPORARY, until API keys (week 5): says which tenant a {@code /v1} request is for, from an {@code X-Tenant-Id}
 * header holding the tenant's id. It's not authentication: anyone who knows a tenant id can act for that tenant, so
 * this must never run outside a local machine.
 *
 * <p>It puts the tenant id in the request attribute {@link #TENANT}, where controllers read it. The API-key check will
 * put it in the same attribute, so the controllers won't change when this class is replaced.
 *
 * <p>Why an MVC interceptor and not a servlet filter: Spring Boot creates filters while it starts the embedded web
 * server, before the other beans. A filter that needs the database would pull the connection pool and Flyway
 * forward into that moment. An interceptor is created with the other beans, and it runs inside Spring MVC, so the
 * {@link ApiException} it throws becomes the same problem+json as every other error.
 */
@Component
public class TenantInterceptor implements HandlerInterceptor {

    /** Request attribute holding the caller's tenant id ({@link UUID}). */
    public static final String TENANT = "ledgercore.tenant";
    public static final String HEADER = "X-Tenant-Id";

    private final JdbcClient jdbc;

    public TenantInterceptor(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        UUID tenant = knownTenant(request.getHeader(HEADER)).orElseThrow(() ->
                // The same answer for a missing, malformed or unknown id: nothing says which tenant ids exist.
                new ApiException(ErrorCode.UNAUTHENTICATED,
                        "send your tenant id in the " + HEADER + " header (temporary, until API keys)"));
        request.setAttribute(TENANT, tenant);
        return true;
    }

    private Optional<UUID> knownTenant(String header) {
        if (header == null) {
            return Optional.empty();
        }
        UUID id;
        try {
            id = UUID.fromString(header.strip());
        } catch (IllegalArgumentException notAUuid) {
            return Optional.empty();
        }
        boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM tenants WHERE id = :id)")
                .param("id", id).query(Boolean.class).single();
        return exists ? Optional.of(id) : Optional.empty();
    }
}

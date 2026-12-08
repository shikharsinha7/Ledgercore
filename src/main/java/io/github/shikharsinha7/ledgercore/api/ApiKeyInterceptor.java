package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Says which tenant a {@code /v1} request is for, from its API key: {@code Authorization: Bearer lc_...}.
 *
 * <p>The database never holds a key, only its SHA-256 ({@code api_keys.key_hash}, unique) and its first 8 characters
 * ({@code key_prefix}, safe to log, to tell keys apart). A request's key is hashed and looked up, and a revoked key
 * ({@code revoked_at} set) counts as unknown. A missing, malformed, unknown or revoked key gets the same
 * {@code 401 UNAUTHENTICATED}, so the answer says nothing about which keys exist.
 *
 * <p>SHA-256 and not a slow password hash (bcrypt): a slow hash protects secrets people choose, which can be guessed.
 * A key is 244 random bits, made by {@code ops/new-tenant.sql} or {@code ops/new-api-key.sql}; guessing one is hopeless
 * however fast the hash, and a slow hash would cost every request tens of milliseconds.
 *
 * <p>The tenant goes into the request attribute {@link #TENANT}, where controllers read it. Admin endpoints don't use
 * tenant keys: {@link AdminTokenInterceptor} guards them.
 *
 * <p>Why an MVC interceptor and not a servlet filter: Spring Boot creates filters while it starts the embedded web
 * server, before the other beans. A filter that needs the database would pull the connection pool and Flyway forward
 * into that moment. An interceptor is created with the other beans, and it runs inside Spring MVC, so the
 * {@link ApiException} it throws becomes the same problem+json as every other error.
 */
@Component
public class ApiKeyInterceptor implements HandlerInterceptor {

    /** Request attribute holding the caller's tenant id ({@link UUID}). */
    public static final String TENANT = "ledgercore.tenant";

    /** Longer than any key the scripts make; anything longer is refused without a lookup. */
    static final int MAX_KEY_LENGTH = 200;

    private final JdbcClient jdbc;

    public ApiKeyInterceptor(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        UUID tenant = tenantOf(request.getHeader("Authorization")).orElseThrow(() ->
                new ApiException(ErrorCode.UNAUTHENTICATED, "send a valid API key: Authorization: Bearer <key>"));
        request.setAttribute(TENANT, tenant);
        return true;
    }

    private Optional<UUID> tenantOf(String header) {
        if (header == null || !header.startsWith("Bearer ")) {
            return Optional.empty();
        }
        String key = header.substring("Bearer ".length()).strip();
        if (key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT tenant_id FROM api_keys WHERE key_hash = :hash AND revoked_at IS NULL")
                .param("hash", sha256(key)).query(UUID.class).optional();
    }

    /** The same digest the scripts store: {@code sha256(convert_to(key, 'UTF8'))}. */
    static byte[] sha256(String key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in the JDK", e);
        }
    }
}

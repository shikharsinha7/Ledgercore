package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Guards {@code /admin/**}: the request must carry {@code Authorization: Bearer <token>} with the token from
 * {@code ledger.admin-token} (environment variable {@code LEDGER_ADMIN_TOKEN}). Admin endpoints work across every
 * tenant, so a tenant's credentials never open them. With no token configured, every admin request is refused.
 *
 * <p>The comparison takes the same time however much of the token matches, so response times give nothing away.
 */
@Component
public class AdminTokenInterceptor implements HandlerInterceptor {

    private final byte[] token;

    public AdminTokenInterceptor(@Value("${ledger.admin-token:}") String token) {
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String header = request.getHeader("Authorization");
        String sent = header != null && header.startsWith("Bearer ") ? header.substring("Bearer ".length()) : "";
        if (token.length == 0 || !MessageDigest.isEqual(token, sent.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "admin endpoints need Authorization: Bearer <admin token>");
        }
        return true;
    }
}

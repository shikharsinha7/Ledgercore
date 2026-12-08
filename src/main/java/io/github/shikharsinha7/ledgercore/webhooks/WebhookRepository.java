package io.github.shikharsinha7.ledgercore.webhooks;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Webhook endpoints and the delivery log, as the API reads and writes them. Every query is scoped to one tenant. */
@Repository
public class WebhookRepository {

    public record Endpoint(UUID id, String url, String secret, boolean active, OffsetDateTime createdAt) {
    }

    public record Delivery(long id, UUID endpointId, UUID eventId, String eventType, String status, int attempts,
                           OffsetDateTime nextAttemptAt, Integer lastStatusCode, String lastError,
                           OffsetDateTime createdAt, OffsetDateTime deliveredAt) {
    }

    private final JdbcClient jdbc;

    public WebhookRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Registers the URL. Empty when the tenant already has an endpoint with this URL: {@code UNIQUE (tenant_id, url)}
     * decides, and {@code ON CONFLICT DO NOTHING} reports it as no row instead of an error.
     */
    public Optional<Endpoint> register(UUID tenantId, String url, String secret) {
        return jdbc.sql("""
                        INSERT INTO webhook_endpoints (id, tenant_id, url, secret)
                        VALUES (:id, :tenant_id, :url, :secret)
                        ON CONFLICT (tenant_id, url) DO NOTHING
                        RETURNING id, url, secret, active, created_at
                        """)
                .param("id", UUID.randomUUID()).param("tenant_id", tenantId).param("url", url).param("secret", secret)
                .query(Endpoint.class).optional();
    }

    public Optional<UUID> findIdByUrl(UUID tenantId, String url) {
        return jdbc.sql("SELECT id FROM webhook_endpoints WHERE tenant_id = :tenant_id AND url = :url")
                .param("tenant_id", tenantId).param("url", url).query(UUID.class).optional();
    }

    /** The tenant's newest deliveries, optionally only those with one status. */
    public List<Delivery> deliveries(UUID tenantId, String status, int limit) {
        return jdbc.sql("""
                        SELECT d.id, d.endpoint_id, d.event_id, d.payload ->> 'event_type' AS event_type, d.status,
                               d.attempts, d.next_attempt_at, d.last_status_code, d.last_error, d.created_at,
                               d.delivered_at
                        FROM webhook_deliveries d JOIN webhook_endpoints e ON e.id = d.endpoint_id
                        WHERE e.tenant_id = :tenant_id AND (CAST(:status AS text) IS NULL OR d.status = :status)
                        ORDER BY d.id DESC
                        LIMIT :limit
                        """)
                .param("tenant_id", tenantId).param("status", status, java.sql.Types.VARCHAR).param("limit", limit)
                .query(Delivery.class).list();
    }
}

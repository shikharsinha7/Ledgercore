package io.github.shikharsinha7.ledgercore.idempotency;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code idempotency_records}: whether a (tenant, key) has been used, and the answer it got. Its primary key is the
 * only thing that decides "have we seen this key": not a cache, not a map in memory. The statements are the verified
 * ones from {@code ledger_ops.sql}, and all three run inside the transaction that moves the money.
 */
@Repository
public class IdempotencyRepository {

    private final JdbcClient jdbc;

    public IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code claim_key}, the first statement of every money-moving transaction. Returns true when this transaction
     * inserted the row and so owns the key. Returns false when the row already exists.
     *
     * <p>If another transaction inserted the same key and hasn't finished, this INSERT can't know yet whether that
     * row will exist, so PostgreSQL makes it wait until the other transaction commits (then: false) or rolls back
     * (then: true). The wait is bounded by {@code lock_timeout}; past it, PostgreSQL raises SQLSTATE 55P03.
     */
    public boolean claim(UUID tenantId, String key, String endpoint, byte[] requestHash) {
        int inserted = jdbc.sql("""
                        INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash)
                        VALUES (:tenant_id, :idem_key, :endpoint, :request_hash)
                        ON CONFLICT (tenant_id, idem_key) DO NOTHING
                        """)
                .param("tenant_id", tenantId)
                .param("idem_key", key)
                .param("endpoint", endpoint)
                .param("request_hash", requestHash)
                .update();
        return inserted == 1;
    }

    /** {@code read_key}: what was stored for a key that {@link #claim} found taken. */
    public StoredKey read(UUID tenantId, String key) {
        return jdbc.sql("""
                        SELECT request_hash, response_status, response_body FROM idempotency_records
                        WHERE tenant_id = :tenant_id AND idem_key = :idem_key
                        """)
                .param("tenant_id", tenantId)
                .param("idem_key", key)
                .query((rs, row) -> new StoredKey(rs.getBytes("request_hash"),
                        (Integer) rs.getObject("response_status"), rs.getString("response_body")))
                .single();
    }

    /**
     * {@code finish_key}: stores the answer of a deterministic outcome (a success or a business rejection) with the
     * key, in the same transaction. Never called for a transient failure: that transaction rolls back, and the claim
     * goes with it.
     *
     * @param resourceId what was created (the transaction id), or null for a rejection
     */
    public void finish(UUID tenantId, String key, int status, String body, String resourceId) {
        jdbc.sql("""
                        UPDATE idempotency_records SET response_status = :status, response_body = :body::jsonb,
                                                       resource_id = :resource_id
                        WHERE tenant_id = :tenant_id AND idem_key = :idem_key
                        """)
                .param("status", status)
                .param("body", body)
                .param("resource_id", resourceId)
                .param("tenant_id", tenantId)
                .param("idem_key", key)
                .update();
    }

    /**
     * A used key.
     *
     * @param responseStatus null only if a transaction committed a claim without an answer, which no code path does
     * @param responseBody   the stored JSON as text. PostgreSQL keeps it as {@code jsonb}, in its own normal form,
     *                       so the text can differ from the original in key order and spacing, never in content
     */
    public record StoredKey(byte[] requestHash, Integer responseStatus, String responseBody) {
    }
}

package io.github.shikharsinha7.ledgercore.outbox;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Writes events to {@code outbox_events}, inside the same transaction as the change they describe, so the event
 * exists if and only if the change committed. A separate publisher sends them to Kafka later.
 */
@Repository
public class OutboxRepository {

    /** The event every posted transaction gets, exactly once (partial unique index outbox_one_posted_event_per_tx). */
    public static final String TRANSACTION_POSTED = "transaction.posted";
    /** A hold reserved money. Its payload is the hold, as the API answered it. */
    public static final String HOLD_AUTHORIZED = "hold.authorized";
    /** A hold was released without being charged. */
    public static final String HOLD_VOIDED = "hold.voided";
    /** A hold passed its deadline and the sweeper released it. */
    public static final String HOLD_EXPIRED = "hold.expired";

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code insert_outbox}, from {@code ledger_ops.sql}. {@code payloadJson} must be a JSON document. */
    public void insert(UUID tenantId, String aggregateType, String aggregateId, String eventType, String payloadJson) {
        jdbc.sql("""
                        INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                        VALUES (:tenant_id, :aggregate_type, :aggregate_id, :event_type, :payload::jsonb)
                        """)
                .param("tenant_id", tenantId)
                .param("aggregate_type", aggregateType)
                .param("aggregate_id", aggregateId)
                .param("event_type", eventType)
                .param("payload", payloadJson)
                .update();
    }
}

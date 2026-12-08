package io.github.shikharsinha7.ledgercore.support;

import java.util.UUID;

/** Event messages shaped like the ones the outbox publisher sends, for tests of what reads them. */
public final class Events {

    private Events() {
    }

    /** A {@code transaction.posted} message for this tenant, with a new event id. */
    public static String posted(UUID tenant) {
        return posted(UUID.randomUUID(), tenant);
    }

    public static String posted(UUID eventId, UUID tenant) {
        UUID transaction = UUID.randomUUID();
        return """
                {"event_id": "%s", "event_type": "transaction.posted", "tenant_id": "%s", "aggregate_type": \
                "transaction", "aggregate_id": "%s", "created_at": "2026-12-08T10:00:00+00:00", "payload": \
                {"transaction_id": "%s", "status": "POSTED"}}""".formatted(eventId, tenant, transaction, transaction);
    }

    public static UUID idOf(String message) {
        int start = message.indexOf("\"event_id\": \"") + "\"event_id\": \"".length();
        return UUID.fromString(message.substring(start, start + 36));
    }
}

package io.github.shikharsinha7.ledgercore.outbox;

import java.util.UUID;

/**
 * One row of {@code outbox_events}, claimed by the publisher, with the message that goes out for it.
 *
 * @param id          the outbox row's id: the order events are claimed and sent in
 * @param eventId     the event's own id. Consumers remember it ({@code processed_events}) to skip a second copy
 * @param aggregateId the transaction or hold the event is about; the Kafka message key
 * @param message     the JSON that is sent: {@code event_id}, {@code event_type}, {@code tenant_id},
 *                    {@code aggregate_type}, {@code aggregate_id}, {@code created_at} and the {@code payload} stored
 *                    with the event. Built by PostgreSQL from the row, in the claim query
 */
public record OutboxEvent(long id, UUID eventId, UUID tenantId, String aggregateType, String aggregateId,
                          String eventType, String message) {
}

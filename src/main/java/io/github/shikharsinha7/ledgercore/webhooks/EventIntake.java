package io.github.shikharsinha7.ledgercore.webhooks;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the webhook consumer does with the events it reads: for each event, remember its {@code event_id} and create
 * one delivery for every active webhook endpoint of its tenant. A batch is one database transaction, and the consumer
 * commits its Kafka offsets only after it.
 *
 * <p>Kafka delivers at least once, so the same event can arrive twice (a publisher that resent a batch, a consumer
 * that crashed before committing its offsets). {@code processed_events} turns the second copy into nothing: its primary
 * key {@code (consumer, event_id)} lets the first insert through, and {@code ON CONFLICT DO NOTHING} makes the second
 * insert 0 rows, after which this class creates no deliveries. {@code UNIQUE (endpoint_id, event_id)} on the deliveries
 * is a second guard. So delivery is at-least-once and the effect (deliveries created) happens once.
 */
@Component
public class EventIntake {

    /** This consumer's name in {@code processed_events}. Another consumer would remember its own events. */
    public static final String CONSUMER = "webhooks";

    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Transactions transactions;
    private final JdbcClient jdbc;
    private final LedgerMetrics metrics;

    public EventIntake(Transactions transactions, JdbcClient jdbc, LedgerMetrics metrics) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /** Records the messages in one transaction. Returns how many were events not seen before. */
    public int record(List<String> messages) {
        Counts counts = transactions.readCommitted().execute(transaction -> {
            int fresh = 0;
            int copies = 0;
            for (String message : messages) {
                switch (recordOne(message)) {
                    case NEW -> fresh++;
                    case COPY -> copies++;
                    case NOT_AN_EVENT -> { }
                }
            }
            return new Counts(fresh, copies);
        });
        // counted after COMMIT: a batch that rolled back comes again, and is counted then
        metrics.eventsConsumed(counts.fresh(), counts.copies());
        return counts.fresh();
    }

    private enum Seen { NEW, COPY, NOT_AN_EVENT }

    private record Counts(int fresh, int copies) {
    }

    private Seen recordOne(String message) {
        Event event = parse(message);
        if (event == null) {
            // Not something the outbox wrote: nothing to remember it by. Skipped, so it can't block the ones after it.
            log.error("webhook consumer skipped a message that isn't a LedgerCore event: {}",
                    message.length() > 200 ? message.substring(0, 200) + "..." : message);
            return Seen.NOT_AN_EVENT;
        }
        int firstTime = jdbc.sql("""
                        INSERT INTO processed_events (consumer, event_id) VALUES (:consumer, :event_id)
                        ON CONFLICT DO NOTHING
                        """)
                .param("consumer", CONSUMER).param("event_id", event.id()).update();
        if (firstTime == 0) {
            return Seen.COPY;   // a copy of an event already handled
        }
        jdbc.sql("""
                        INSERT INTO webhook_deliveries (endpoint_id, event_id, payload)
                        SELECT id, :event_id, :payload::jsonb FROM webhook_endpoints
                        WHERE tenant_id = :tenant_id AND active
                        ON CONFLICT (endpoint_id, event_id) DO NOTHING
                        """)
                .param("event_id", event.id()).param("payload", message).param("tenant_id", event.tenantId())
                .update();
        return Seen.NEW;
    }

    private static Event parse(String message) {
        try {
            JsonNode json = JSON.readTree(message);
            return new Event(UUID.fromString(json.get("event_id").stringValue()),
                    UUID.fromString(json.get("tenant_id").stringValue()));
        } catch (JacksonException | IllegalArgumentException | NullPointerException notAnEvent) {
            return null;
        }
    }

    private record Event(UUID id, UUID tenantId) {
    }
}

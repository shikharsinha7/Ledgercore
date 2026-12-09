package io.github.shikharsinha7.ledgercore.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * How far behind the outbox is: the events not yet published, and how long the oldest has waited. The two outbox
 * gauges read these when Prometheus scrapes (see {@link OutboxConfig}).
 *
 * <p>Both queries read only unpublished rows, which the partial index {@code outbox_unpublished_idx} covers, so they
 * stay cheap while the publisher keeps up, however big the table grows. During a long Kafka outage the backlog itself
 * is what they count.
 */
public class OutboxBacklog {

    private final JdbcClient jdbc;

    public OutboxBacklog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Outbox events not yet published. */
    public long unpublished() {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL").query(Long.class).single();
    }

    /**
     * Seconds the next event to publish has waited, by the database clock; 0 when nothing is waiting. The publisher
     * sends in id order, so the next one is the unpublished event with the lowest id, which the partial index finds
     * without reading the others.
     */
    public double oldestAgeSeconds() {
        return jdbc.sql("""
                        SELECT EXTRACT(EPOCH FROM clock_timestamp() - created_at)::float8 FROM outbox_events
                        WHERE published_at IS NULL ORDER BY id LIMIT 1
                        """)
                .query(Double.class).optional().orElse(0.0);
    }
}

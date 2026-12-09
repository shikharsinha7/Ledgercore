package io.github.shikharsinha7.ledgercore.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.Meters;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * L-F-15: what the two outbox gauges report, on a database of their own (the shared one has other tests' events), read
 * as {@code ledger_app}, the way the app reads them.
 */
class OutboxBacklogTest {

    static OwnDatabase db;

    private OutboxBacklog backlog;
    private UUID tenant;

    @BeforeAll
    static void start() {
        db = OwnDatabase.start();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @BeforeEach
    void emptyOutbox() {
        db.empty();
        backlog = new OutboxBacklog(JdbcClient.create(db.app()));
        tenant = new LedgerFixtures(db.owner()).newTenant();
    }

    @Test
    void anEmptyOutboxIsZeroEventsWaitingZeroSeconds() {
        assertThat(backlog.unpublished()).isZero();
        assertThat(backlog.oldestAgeSeconds()).isZero();
    }

    /** The age is the next event to publish: the lowest unpublished id, by the database clock. */
    @Test
    void theAgeIsHowLongTheNextEventToPublishHasWaited() {
        long oldest = event(90);
        event(30);

        assertThat(backlog.unpublished()).isEqualTo(2);
        assertThat(backlog.oldestAgeSeconds()).isCloseTo(90, within(5.0));

        markPublished(oldest);

        assertThat(backlog.unpublished()).isEqualTo(1);
        assertThat(backlog.oldestAgeSeconds()).isCloseTo(30, within(5.0));
    }

    @Test
    void publishedEventsAreNotBacklog() {
        markPublished(event(120));

        assertThat(backlog.unpublished()).isZero();
        assertThat(backlog.oldestAgeSeconds()).isZero();
    }

    /** The gauges call the backlog when they're read: each read is the database now, never a stored value. */
    @Test
    void theGaugesReadTheBacklogWhenRead() {
        LedgerMetrics metrics = LedgerMetrics.unregistered();
        metrics.watchOutbox(backlog::unpublished, backlog::oldestAgeSeconds);
        assertThat(Meters.gauge(metrics.registry(), "ledger.outbox.unpublished")).isZero();

        event(75);

        assertThat(Meters.gauge(metrics.registry(), "ledger.outbox.unpublished")).isEqualTo(1);
        assertThat(Meters.gauge(metrics.registry(), "ledger.outbox.oldest.age")).isCloseTo(75, within(5.0));
    }

    /** An event written {@code secondsAgo} seconds ago, unpublished. Returns its id. */
    private long event(int secondsAgo) {
        return db.owner().jdbc().sql("""
                        INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload, created_at)
                        VALUES (:tenant, 'transaction', :aggregate, 'transaction.posted', '{}',
                                clock_timestamp() - make_interval(secs => :ago))
                        RETURNING id
                        """)
                .param("tenant", tenant).param("aggregate", UUID.randomUUID().toString()).param("ago", secondsAgo)
                .query(Long.class).single();
    }

    private void markPublished(long id) {
        db.owner().jdbc().sql("UPDATE outbox_events SET published_at = now() WHERE id = :id").param("id", id).update();
    }
}

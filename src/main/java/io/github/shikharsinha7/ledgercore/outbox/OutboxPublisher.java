package io.github.shikharsinha7.ledgercore.outbox;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Sends committed outbox events to an {@link EventSink} and marks them published. Every posting writes its event in
 * its own transaction ({@link OutboxRepository}); this class is the other half of the transactional outbox.
 *
 * <p><b>One publisher at a time.</b> Every running app has a publisher, but only the one holding a PostgreSQL advisory
 * lock ({@link #LEADER_LOCK}) sends. The lock is session-level: it belongs to one database connection and lasts until
 * that connection closes, however many transactions run on it. So the publisher keeps a connection of its own, outside
 * the pool (a pooled connection would go back to the pool with the lock still on it). The others keep trying the lock
 * on their own connections; when the leader's connection closes, because its app stopped or died, PostgreSQL releases
 * the lock and the next try elsewhere takes it over.
 *
 * <p><b>One batch</b>, in one transaction on that connection: claim up to {@code batchSize} unpublished events,
 * oldest first, with {@code FOR UPDATE SKIP LOCKED}; send them; mark them published; commit. A crash after the sink
 * has the events but before the commit leaves them unpublished, and they are sent again: delivery is at-least-once,
 * and consumers skip copies by {@code event_id}. {@code SKIP LOCKED} is for the case the lock should rule out: if a
 * second publisher ever ran, it would skip the rows the first has claimed instead of sending them too or waiting.
 *
 * <p><b>Failures.</b> A failed round (the sink refused, or the database did) rolls back and marks nothing, and the
 * next round waits: {@code firstRetry}, doubling with each failed round up to {@code maxRetry}. Postings never wait
 * for this class: with the sink down, the outbox just grows.
 */
public class OutboxPublisher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    /**
     * The advisory lock whose holder is the publisher. Any number works as long as nothing else in the database locks
     * it; these eight bytes spell "LedgerOB" in ASCII.
     */
    public static final long LEADER_LOCK = 0x4c65646765724f42L;

    /**
     * {@code outbox_claim} from {@code ledger_ops.sql}, plus the message: PostgreSQL builds the JSON that goes out from
     * the row, so the stored payload is sent exactly as it was written.
     */
    static final String CLAIM = """
            SELECT id, event_id, tenant_id, aggregate_type, aggregate_id, event_type,
                   jsonb_build_object('event_id', event_id, 'event_type', event_type, 'tenant_id', tenant_id,
                                      'aggregate_type', aggregate_type, 'aggregate_id', aggregate_id,
                                      'created_at', created_at, 'payload', payload)::text AS message
            FROM outbox_events
            WHERE published_at IS NULL
            ORDER BY id
            LIMIT :batch
            FOR UPDATE SKIP LOCKED
            """;

    /** {@code outbox_mark}. */
    static final String MARK = "UPDATE outbox_events SET published_at = now() WHERE id = ANY(:ids)";

    /** Opens the publisher's own connection. */
    @FunctionalInterface
    public interface ConnectionSource {
        Connection open() throws SQLException;
    }

    private final ConnectionSource connections;
    private final EventSink sink;
    private final int batchSize;
    private final Duration firstRetry;
    private final Duration maxRetry;

    private Connection connection;
    private boolean leader;
    private int failedRounds;
    private long nextRoundNanos = System.nanoTime();

    public OutboxPublisher(ConnectionSource connections, EventSink sink, int batchSize, Duration firstRetry,
                           Duration maxRetry) {
        this.connections = connections;
        this.sink = sink;
        this.batchSize = batchSize;
        this.firstRetry = firstRetry;
        this.maxRetry = maxRetry;
    }

    /**
     * One round: become (or stay) the publisher, then send batches until a batch comes back smaller than
     * {@code batchSize}. Returns how many events were published; 0 when this instance isn't the publisher, when the
     * outbox is empty, while waiting after a failed round, and when the round fails.
     */
    public synchronized int publishPending() {
        if (System.nanoTime() - nextRoundNanos < 0) {
            return 0;   // still waiting after a failed round
        }
        try {
            if (!lead()) {
                return 0;
            }
            int published = 0;
            int sent;
            do {
                sent = publishBatch();
                published += sent;
            } while (sent == batchSize);
            if (failedRounds > 0) {
                log.info("outbox publisher is sending again, after {} failed round(s)", failedRounds);
                failedRounds = 0;
            }
            return published;
        } catch (SQLException | DataAccessException databaseFailed) {
            // The connection may be gone, and the lock with it. Start again from a new connection next round.
            closeConnection();
            failed(databaseFailed);
            return 0;
        } catch (RuntimeException sinkFailed) {
            failed(sinkFailed);
            return 0;
        }
    }

    /** True while this instance is the publisher. */
    public synchronized boolean isLeader() {
        return leader;
    }

    /**
     * Gives up the lock, if this instance holds it, and closes the connection. The unlock is explicit on purpose:
     * closing a connection only tells PostgreSQL to end the session, and the session, lock included, can outlive the
     * call by a moment, so another instance trying right then could still find the lock taken (in the sandbox, 85 of
     * 2,000 tries; one of them failed a CI run). Unlocking first makes the handover immediate. If the unlock fails
     * (the connection is already broken), closing still releases the lock, only a little later.
     */
    @Override
    public synchronized void close() {
        if (leader && connection != null) {
            try {
                jdbc().sql("SELECT pg_advisory_unlock(:key)").param("key", LEADER_LOCK).query(Boolean.class).single();
                connection.commit();
            } catch (SQLException | RuntimeException unlockFailed) {
                log.debug("outbox publisher: unlock before close failed; closing the session releases it", unlockFailed);
            }
        }
        closeConnection();
    }

    private boolean lead() throws SQLException {
        if (connection == null) {
            connection = connections.open();
            connection.setAutoCommit(false);
            // statement_timeout: no statement of the publisher should take seconds. idle_session_timeout: if this
            // app vanished without closing the connection (a network cut, not a crash, whose socket the OS closes),
            // PostgreSQL ends the session after a minute of silence, and the lock goes with it. A live publisher
            // talks at least every maxRetry (30 s by default), so it is never idle that long.
            jdbc().sql("SET statement_timeout = '5s'").update();
            jdbc().sql("SET idle_session_timeout = '60s'").update();
            connection.commit();
        }
        if (!leader) {
            leader = jdbc().sql("SELECT pg_try_advisory_lock(:key)").param("key", LEADER_LOCK)
                    .query(Boolean.class).single();
            connection.commit();   // the lock is the session's, so it outlives this commit
            if (leader) {
                log.info("this instance is now the outbox publisher");
            }
        }
        return leader;
    }

    private int publishBatch() throws SQLException {
        try {
            List<OutboxEvent> events = jdbc().sql(CLAIM).param("batch", batchSize).query(OutboxEvent.class).list();
            if (events.isEmpty()) {
                connection.commit();
                return 0;
            }
            sink.send(events);   // returns only once every event is acknowledged
            jdbc().sql(MARK).param("ids", events.stream().map(OutboxEvent::id).toArray(Long[]::new)).update();
            connection.commit();
            return events.size();
        } catch (SQLException | RuntimeException failed) {
            rollbackQuietly();
            throw failed;
        }
    }

    private void failed(Exception cause) {
        failedRounds++;
        long waitMillis = Math.min(maxRetry.toMillis(),
                firstRetry.toMillis() << Math.min(failedRounds - 1, 20));
        nextRoundNanos = System.nanoTime() + Duration.ofMillis(waitMillis).toNanos();
        log.warn("outbox publisher: round failed ({}); next try in {} ms", cause.toString(), waitMillis);
    }

    private JdbcClient jdbc() {
        return JdbcClient.create(new SingleConnectionDataSource(connection, true));
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // the connection is probably gone; the next round opens a new one
        }
    }

    private void closeConnection() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // closing a broken connection can fail; it is dropped either way
            }
        }
        connection = null;
        if (leader) {
            log.info("this instance is no longer the outbox publisher");
        }
        leader = false;
    }
}

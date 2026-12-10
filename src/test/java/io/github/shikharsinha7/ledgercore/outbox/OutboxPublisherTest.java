package io.github.shikharsinha7.ledgercore.outbox;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Concurrently;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox publisher on a database of its own ({@link OwnDatabase}): it sends every tenant's events, so "every event
 * was sent once" can only be checked where no other test writes. Events come from real postings (PESSIMISTIC
 * {@link TransferService}); the publishers connect as {@code ledger_app}.
 */
class OutboxPublisherTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration FIRST_RETRY = Duration.ofMillis(200);

    static OwnDatabase db;
    static TransferService transfers;

    private final List<OutboxPublisher> publishers = new ArrayList<>();
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;

    @BeforeAll
    static void start() {
        db = OwnDatabase.start();
        transfers = db.transfers();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @BeforeEach
    void anEmptyOutbox() {
        db.empty();
        LedgerFixtures ledger = new LedgerFixtures(db.owner());
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
    }

    @AfterEach
    void closePublishers() {
        publishers.forEach(OutboxPublisher::close);
    }

    @Test
    void everyCommittedEventIsSentOnceInOrderThenMarkedPublished() {
        List<UUID> posted = postTransfers(5);
        RecordingSink sink = new RecordingSink();
        OutboxPublisher publisher = publisher(sink, 2);   // three batches: 2, 2, 1

        assertThat(publisher.publishPending()).isEqualTo(5);

        assertThat(sink.aggregateIds()).containsExactlyElementsOf(posted.stream().map(UUID::toString).toList());
        assertThat(sink.batchSizes).containsExactly(2, 2, 1);
        assertThat(unpublished()).isZero();
        assertThat(publisher.publishPending()).isZero();
        assertThat(sink.events).hasSize(5);
    }

    @Test
    void theMessageCarriesTheEventAsItWasStored() {
        UUID transactionId = postTransfers(1).getFirst();
        RecordingSink sink = new RecordingSink();

        publisher(sink, 100).publishPending();

        OutboxEvent event = sink.events.getFirst();
        JsonNode message = JSON.readTree(event.message());
        assertThat(message.get("event_id").stringValue()).isEqualTo(event.eventId().toString());
        assertThat(message.get("event_type").stringValue()).isEqualTo(OutboxRepository.TRANSACTION_POSTED);
        assertThat(message.get("tenant_id").stringValue()).isEqualTo(tenant.toString());
        assertThat(message.get("aggregate_type").stringValue()).isEqualTo("transaction");
        assertThat(message.get("aggregate_id").stringValue()).isEqualTo(transactionId.toString());
        assertThat(message.get("created_at").isString()).isTrue();
        JsonNode payload = message.get("payload");
        assertThat(payload.get("transaction_id").stringValue()).isEqualTo(transactionId.toString());
        assertThat(payload.get("entries")).hasSize(2);
        assertThat(event.aggregateId()).isEqualTo(transactionId.toString());
        assertThat(event.eventId()).isEqualTo(db.owner().jdbc()
                .sql("SELECT event_id FROM outbox_events WHERE aggregate_id = :id")
                .param("id", transactionId.toString()).query(UUID.class).single());
    }

    @Test
    void aBatchTheSinkRefusesStaysUnpublishedAndIsSentLater() throws InterruptedException {
        postTransfers(3);
        RecordingSink sink = new RecordingSink();
        sink.failNext.set(1);
        OutboxPublisher publisher = publisher(sink, 100);

        assertThat(publisher.publishPending()).isZero();
        assertThat(sink.events).isEmpty();
        assertThat(unpublished()).isEqualTo(3);

        Thread.sleep(FIRST_RETRY.toMillis() + 50);
        assertThat(publisher.publishPending()).isEqualTo(3);
        assertThat(sink.events).hasSize(3);
        assertThat(unpublished()).isZero();
    }

    /**
     * Failure L-F-16: the sink has the events (Kafka acknowledged them) but the publisher never marks them, as if it
     * died in between. They are sent again: at-least-once, which is why consumers skip copies by event_id.
     */
    @Test
    void eventsTheSinkHadButThatWereNeverMarkedAreSentAgain() throws InterruptedException {
        postTransfers(2);
        RecordingSink sink = new RecordingSink();
        sink.acceptThenFailNext.set(1);
        OutboxPublisher publisher = publisher(sink, 100);

        assertThat(publisher.publishPending()).isZero();
        assertThat(unpublished()).isEqualTo(2);

        Thread.sleep(FIRST_RETRY.toMillis() + 50);
        assertThat(publisher.publishPending()).isEqualTo(2);
        List<UUID> sent = sink.events.stream().map(OutboxEvent::eventId).toList();
        assertThat(sent).hasSize(4);
        assertThat(sent.stream().distinct()).hasSize(2);
        assertThat(sent.subList(2, 4)).containsExactlyElementsOf(sent.subList(0, 2));
        assertThat(unpublished()).isZero();
    }

    @Test
    void onlyTheInstanceHoldingTheLockPublishesAndAnotherTakesOverWhenItCloses() {
        postTransfers(2);
        RecordingSink first = new RecordingSink();
        RecordingSink second = new RecordingSink();
        OutboxPublisher a = publisher(first, 100);
        OutboxPublisher b = publisher(second, 100);

        assertThat(a.publishPending()).isEqualTo(2);
        assertThat(a.isLeader()).isTrue();
        postTransfers(1);
        assertThat(b.publishPending()).isZero();
        assertThat(b.isLeader()).isFalse();
        assertThat(second.events).isEmpty();
        assertThat(unpublished()).isEqualTo(1);

        a.close();
        assertThat(b.publishPending()).isEqualTo(1);
        assertThat(b.isLeader()).isTrue();
        assertThat(first.events).hasSize(2);
        assertThat(second.events).hasSize(1);
    }

    /**
     * Closing hands the lock over at once, even if the old session hasn't ended yet. Here the old leader's connection
     * ignores close(), so its session stays alive: only the explicit unlock in close() can free the lock. Without it,
     * another instance trying right after a close found the lock still held in 85 of 2,000 sandbox tries, and the test
     * above once failed on GitHub for that reason.
     */
    @Test
    void closingGivesUpTheLockAtOnceEvenIfTheOldSessionLingers() throws SQLException {
        postTransfers(1);
        List<Connection> lingering = new ArrayList<>();
        OutboxPublisher a = new OutboxPublisher(() -> ignoringClose(db.openAppConnection(), lingering),
                new RecordingSink(), 100, FIRST_RETRY, Duration.ofSeconds(5));
        publishers.add(a);
        OutboxPublisher b = publisher(new RecordingSink(), 100);
        try {
            assertThat(a.publishPending()).isEqualTo(1);
            assertThat(a.isLeader()).isTrue();
            postTransfers(1);

            a.close();

            assertThat(b.publishPending()).isEqualTo(1);
            assertThat(b.isLeader()).isTrue();
        } finally {
            for (Connection connection : lingering) {
                connection.close();
            }
        }
    }

    /** The lock lives and dies with the leader's database session, whatever the leader itself believes. */
    @Test
    void whenTheLeadersSessionDiesTheLockGoesWithItAndAnotherInstanceTakesOver() throws InterruptedException {
        OutboxPublisher a = publisher(new RecordingSink(), 100);
        OutboxPublisher b = publisher(new RecordingSink(), 100);
        a.publishPending();
        assertThat(a.isLeader()).isTrue();

        int killed = db.owner().jdbc().sql("""
                        SELECT count(pg_terminate_backend(pid)) FROM pg_locks
                        WHERE locktype = 'advisory' AND granted AND pid <> pg_backend_pid()
                        """).query(Integer.class).single();
        assertThat(killed).isEqualTo(1);

        postTransfers(1);
        assertThat(b.publishPending()).isEqualTo(1);
        assertThat(b.isLeader()).isTrue();

        assertThat(a.publishPending()).isZero();   // its next statement fails: it drops the connection
        assertThat(a.isLeader()).isFalse();
        Thread.sleep(FIRST_RETRY.toMillis() + 50);
        assertThat(a.publishPending()).isZero();   // a new connection, and the lock is taken
        assertThat(a.isLeader()).isFalse();
    }

    /**
     * What {@code SKIP LOCKED} is for: if a second publisher ever ran (the lock should prevent it), its claim skips the
     * rows the first one holds instead of waiting for them or sending them too.
     */
    @Test
    void aSecondClaimSkipsTheRowsAnOpenClaimHolds() throws Exception {
        postTransfers(5);
        try (Connection one = db.openAppConnection(); Connection two = db.openAppConnection()) {
            one.setAutoCommit(false);
            two.setAutoCommit(false);
            two.createStatement().execute("SET lock_timeout = '2s'");   // a claim that waited would fail, not hang
            List<Long> first = claim(one, 2);
            List<Long> second = claim(two, 10);

            assertThat(first).hasSize(2);
            assertThat(second).hasSize(3).doesNotContainAnyElementsOf(first);
            one.rollback();
            two.rollback();
        }
    }

    @Test
    void afterAFailedRoundItWaitsLongerEachTimeBeforeTryingAgain() throws InterruptedException {
        postTransfers(1);
        RecordingSink sink = new RecordingSink();
        sink.failNext.set(2);
        OutboxPublisher publisher = publisher(sink, 100);

        publisher.publishPending();                          // fails: wait 200 ms
        publisher.publishPending();                          // too soon: the sink isn't asked
        assertThat(sink.attempts.get()).isEqualTo(1);

        Thread.sleep(FIRST_RETRY.toMillis() + 50);
        publisher.publishPending();                          // fails again: wait 400 ms
        assertThat(sink.attempts.get()).isEqualTo(2);
        Thread.sleep(FIRST_RETRY.toMillis() + 50);
        publisher.publishPending();                          // 250 ms later: still too soon
        assertThat(sink.attempts.get()).isEqualTo(2);

        Thread.sleep(FIRST_RETRY.toMillis());
        assertThat(publisher.publishPending()).isEqualTo(1);
        assertThat(sink.attempts.get()).isEqualTo(3);
    }

    /**
     * Per-account order (Q7.5): a posting holds its accounts' rows locked from before its outbox insert until it
     * commits, so the events of one account are claimed, and sent, in the order of its {@code account_seq}.
     */
    @Test
    void theEventsOfOneAccountAreSentInTheOrderItsPostingsCommitted() {
        transfers.transfer(transfer(tenant, funding, alice, 1_000_000));
        transfers.transfer(transfer(tenant, funding, bob, 1_000_000));
        Concurrently.run(8, thread -> {
            for (int i = 0; i < 25; i++) {
                long amount = 1 + (thread * 25 + i) % 7;
                PostingResult result = thread % 2 == 0
                        ? transfers.transfer(transfer(tenant, alice, bob, amount))
                        : transfers.transfer(transfer(tenant, bob, alice, amount));
                assertThat(result).isInstanceOf(Posted.class);
            }
            return null;
        });
        RecordingSink sink = new RecordingSink();

        assertThat(publisher(sink, 50).publishPending()).isEqualTo(202);

        List<Long> aliceSeqs = new ArrayList<>();
        for (OutboxEvent event : sink.events) {
            for (JsonNode entry : JSON.readTree(event.message()).get("payload").get("entries")) {
                if (entry.get("account_id").longValue() == alice) {
                    aliceSeqs.add(entry.get("account_seq").longValue());
                }
            }
        }
        assertThat(aliceSeqs).hasSize(201).isSorted().doesNotHaveDuplicates();
    }

    // ----- helpers -----

    /** The real connection, behind a stand-in whose close() does nothing; the real one is kept for closing later. */
    private static Connection ignoringClose(Connection real, List<Connection> keep) {
        keep.add(real);
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private OutboxPublisher publisher(EventSink sink, int batchSize) {
        OutboxPublisher publisher = new OutboxPublisher(db::openAppConnection, sink, batchSize, FIRST_RETRY,
                Duration.ofSeconds(5));
        publishers.add(publisher);
        return publisher;
    }

    /** Fund Alice, then {@code count - 1} transfers to Bob. Returns the transaction ids in posting order. */
    private List<UUID> postTransfers(int count) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PostingResult result = i == 0 && balance(alice) == 0
                    ? transfers.transfer(transfer(tenant, funding, alice, 1_000))
                    : transfers.transfer(transfer(tenant, funding, bob, 10 + i));
            ids.add(((Posted) result).transactionId());
        }
        return ids;
    }

    private long balance(long account) {
        return db.owner().jdbc().sql("SELECT balance_minor FROM accounts WHERE id = :id").param("id", account)
                .query(Long.class).single();
    }

    private long unpublished() {
        return db.owner().jdbc().sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL")
                .query(Long.class).single();
    }

    private static List<Long> claim(Connection connection, int batch) {
        return JdbcClient.create(new SingleConnectionDataSource(connection, true)).sql(OutboxPublisher.CLAIM)
                .param("batch", batch).query(OutboxEvent.class).list().stream().map(OutboxEvent::id).toList();
    }

    /** Records what it's sent. It can refuse the next calls, or take a batch and then fail (an ack never recorded). */
    static final class RecordingSink implements EventSink {

        final List<OutboxEvent> events = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> batchSizes = new ArrayList<>();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger failNext = new AtomicInteger();
        final AtomicInteger acceptThenFailNext = new AtomicInteger();

        @Override
        public void send(List<OutboxEvent> batch) {
            attempts.incrementAndGet();
            if (failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new SendFailed("the sink is down", null);
            }
            events.addAll(batch);
            batchSizes.add(batch.size());
            if (acceptThenFailNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new SendFailed("the sink took the batch, then the connection broke", null);
            }
        }

        List<String> aggregateIds() {
            return events.stream().map(OutboxEvent::aggregateId).toList();
        }
    }
}

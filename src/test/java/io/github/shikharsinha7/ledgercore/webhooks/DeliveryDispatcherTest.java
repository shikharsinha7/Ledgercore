package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.support.Events;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.Meters;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import io.github.shikharsinha7.ledgercore.support.WebhookReceiver;
import io.github.shikharsinha7.ledgercore.support.WebhookReceiver.Received;
import io.github.shikharsinha7.ledgercore.webhooks.DeliveryDispatcher.Attempt;
import io.github.shikharsinha7.ledgercore.webhooks.DeliveryDispatcher.Due;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * Deliveries against a real HTTP receiver on 127.0.0.1 ({@link WebhookReceiver}), on a database of their own. The
 * dispatcher here allows loopback addresses, because that's where the receiver is.
 */
class DeliveryDispatcherTest {

    private static final String SECRET = "whsec_dispatcher_test";
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    static OwnDatabase db;

    private WebhookReceiver receiver;
    private LedgerMetrics metrics;
    private DeliveryDispatcher dispatcher;
    private UUID endpoint;
    private UUID eventId;
    private String event;

    @BeforeAll
    static void start() {
        db = OwnDatabase.start();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @BeforeEach
    void oneDeliveryDue() {
        db.empty();
        receiver = WebhookReceiver.start();
        metrics = LedgerMetrics.unregistered();
        dispatcher = dispatcher();
        UUID tenant = new LedgerFixtures(db.owner()).newTenant();
        endpoint = UUID.randomUUID();
        db.owner().jdbc().sql("INSERT INTO webhook_endpoints (id, tenant_id, url, secret) VALUES (:id, :t, :url, :s)")
                .param("id", endpoint).param("t", tenant).param("url", receiver.url("/hook")).param("s", SECRET)
                .update();
        event = Events.posted(tenant);
        eventId = Events.idOf(event);
        new EventIntake(new Transactions(new DataSourceTransactionManager(db.app())), JdbcClient.create(db.app()),
                LedgerMetrics.unregistered()).record(List.of(event));
    }

    @AfterEach
    void stopReceiver() {
        receiver.close();
    }

    @Test
    void aDeliveryTheEndpointAcceptsIsSignedCarriesTheEventAndIsMarkedDelivered() {
        assertThat(dispatcher.dispatchDue()).isEqualTo(1);

        Received request = receiver.received.getFirst();
        assertThat(receiver.received).hasSize(1);
        assertThat(request.headers()).containsEntry("x-ledger-event-id", eventId.toString())
                .containsEntry("content-type", "application/json");
        assertThat(Signer.verify(request.headers().get("x-ledger-signature"), SECRET, request.body(),
                Instant.now().getEpochSecond(), 300)).isTrue();
        assertThat(request.body()).contains("\"event_id\": \"" + eventId + "\"").contains("transaction.posted");
        Map<String, Object> row = row();
        assertThat(row).containsEntry("status", "DELIVERED").containsEntry("attempts", 1)
                .containsEntry("last_status_code", 200);
        assertThat(row.get("delivered_at")).isNotNull();
        assertThat(dispatcher.dispatchDue()).isZero();
        assertThat(attempts("delivered")).isEqualTo(1);
    }

    @Test
    void aFailedAttemptIsTriedAgainAfterTheFirstWait() {
        receiver.status = 500;

        dispatcher.dispatchDue();

        Map<String, Object> row = row();
        assertThat(row).containsEntry("status", "PENDING").containsEntry("attempts", 1)
                .containsEntry("last_status_code", 500).containsEntry("last_error", "HTTP 500");
        assertThat(secondsUntilNextAttempt()).isBetween(0.5, 1.5);   // the first wait is 1 s
        assertThat(dispatcher.dispatchDue()).isZero();   // not due yet
        assertThat(attempts("failed")).isEqualTo(1);
        assertThat(attempts("dead")).isZero();
    }

    @Test
    void theTenthFailureMakesItDead() {
        db.owner().jdbc().sql("UPDATE webhook_deliveries SET attempts = 9").update();
        receiver.status = 503;

        dispatcher.dispatchDue();

        assertThat(row()).containsEntry("status", "DEAD").containsEntry("attempts", 10);
        assertThat(attempts("dead")).isEqualTo(1);
        assertThat(attempts("failed")).isZero();
        db.owner().jdbc().sql("UPDATE webhook_deliveries SET next_attempt_at = now() - interval '1 hour'").update();
        assertThat(dispatcher.dispatchDue()).isZero();   // never tried again
    }

    /** The lease: while one dispatcher is waiting on the endpoint, another one doesn't pick the same delivery. */
    @Test
    void aDeliveryBeingSentIsNotPickedUpByAnotherDispatcher() throws Exception {
        receiver.delay = Duration.ofMillis(1_500);
        DeliveryDispatcher patient = dispatcher(Duration.ofSeconds(10));   // waits out the slow receiver
        // A thread of its own, not CompletableFuture's default pool: on a 2-CPU machine that pool has one worker, and
        // with it blocked here the HTTP client's answer never completed (A26).
        ExecutorService own = Executors.newSingleThreadExecutor();
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(patient::dispatchDue, own);
        Instant giveUp = Instant.now().plusSeconds(5);
        while (receiver.received.isEmpty() && Instant.now().isBefore(giveUp)) {
            Thread.sleep(10);
        }

        assertThat(dispatcher().dispatchDue()).isZero();

        assertThat(first.get()).isEqualTo(1);
        own.shutdown();
        assertThat(receiver.received).hasSize(1);
        assertThat(row()).containsEntry("status", "DELIVERED");
    }

    /** A result that comes back after another dispatcher already recorded an attempt for it is dropped. */
    @Test
    void aLateResultForAnAttemptAlreadyCountedChangesNothing() {
        Due due = db.owner().jdbc().sql("""
                        SELECT d.id, d.event_id, d.payload::text AS payload, d.attempts, e.url, e.secret
                        FROM webhook_deliveries d JOIN webhook_endpoints e ON e.id = d.endpoint_id
                        """).query(Due.class).single();
        db.owner().jdbc().sql("UPDATE webhook_deliveries SET attempts = attempts + 1").update();   // someone else's

        assertThat(dispatcher.record(due, new Attempt(true, 200, null))).isFalse();

        assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        assertThat(attempts("delivered")).isZero();   // dropped, so not counted either
    }

    @Test
    void aRedirectIsNotFollowed() {
        receiver.redirectTo = receiver.url("/elsewhere");

        dispatcher.dispatchDue();

        assertThat(receiver.at("/elsewhere")).isEmpty();
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("last_status_code", 302);
    }

    @Test
    void anEndpointThatTakesTooLongCountsAsAFailure() {
        receiver.delay = TIMEOUT.plusSeconds(1);
        long started = System.nanoTime();

        dispatcher.dispatchDue();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(TIMEOUT.plusSeconds(1));
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempts", 1)
                .containsEntry("last_error", "no complete answer within 2000 ms");
    }

    /** The URL is checked again before every attempt: what it resolves to may have changed since it was registered. */
    @Test
    void aUrlThatNowPointsInsideTheNetworkIsNotCalled() {
        db.owner().jdbc().sql("UPDATE webhook_endpoints SET url = 'http://10.0.0.5/hook'").update();

        dispatcher.dispatchDue();

        assertThat(row()).containsEntry("attempts", 1).containsEntry("last_error",
                "not sent: the URL resolves to 10.0.0.5, which is not a public address");
        assertThat(receiver.received).isEmpty();
    }

    @Test
    void anEndpointNobodyListensOnCountsAsAFailure() {
        db.owner().jdbc().sql("UPDATE webhook_endpoints SET url = 'http://127.0.0.1:1/hook'").update();

        dispatcher.dispatchDue();

        assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        assertThat((String) row().get("last_error")).contains("ConnectException");
    }

    private DeliveryDispatcher dispatcher() {
        return dispatcher(TIMEOUT);
    }

    private DeliveryDispatcher dispatcher(Duration timeout) {
        return new DeliveryDispatcher(JdbcClient.create(db.app()), new WebhookUrls(true), 10, timeout,
                Duration.ofSeconds(30), metrics);
    }

    private double attempts(String result) {
        return Meters.count(metrics.registry(), "ledger.webhook.attempts", "result", result);
    }

    private Map<String, Object> row() {
        return db.owner().jdbc().sql("""
                        SELECT status, attempts, last_status_code, last_error, delivered_at FROM webhook_deliveries
                        WHERE endpoint_id = :e AND event_id = :id
                        """).param("e", endpoint).param("id", eventId).query().singleRow();
    }

    private double secondsUntilNextAttempt() {
        return db.owner().jdbc().sql("SELECT EXTRACT(EPOCH FROM next_attempt_at - clock_timestamp()) FROM webhook_deliveries")
                .query(Double.class).single();
    }

}

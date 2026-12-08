package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.support.Events;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** What the consumer does with a batch, on a database of its own, as {@code ledger_app}. */
class EventIntakeTest {

    static OwnDatabase db;

    private EventIntake intake;
    private UUID tenant;
    private UUID other;
    private UUID first;
    private UUID second;

    @BeforeAll
    static void start() {
        db = OwnDatabase.start();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @BeforeEach
    void twoEndpointsForOneTenantAndOneForAnother() {
        db.empty();
        intake = new EventIntake(new Transactions(new DataSourceTransactionManager(db.app())),
                JdbcClient.create(db.app()));
        LedgerFixtures ledger = new LedgerFixtures(db.owner());
        tenant = ledger.newTenant();
        other = ledger.newTenant();
        first = endpoint(tenant, "https://a.example/hook");
        second = endpoint(tenant, "https://b.example/hook");
        endpoint(other, "https://c.example/hook");
    }

    @Test
    void aNewEventGetsOneDeliveryForEachActiveEndpointOfItsTenant() {
        String event = Events.posted(tenant);

        assertThat(intake.record(List.of(event))).isEqualTo(1);

        assertThat(deliveryEndpoints(Events.idOf(event))).containsExactlyInAnyOrder(first, second);
        assertThat(processed()).isEqualTo(1);
    }

    /** L-INV-12: however many copies Kafka delivers, in one batch or in several, an event is handled once. */
    @Test
    void copiesOfAnEventChangeNothing() {
        String event = Events.posted(tenant);

        assertThat(intake.record(List.of(event, event))).isEqualTo(1);
        assertThat(intake.record(List.of(event))).isZero();

        assertThat(deliveryEndpoints(Events.idOf(event))).hasSize(2);
        assertThat(processed()).isEqualTo(1);
    }

    @Test
    void anInactiveEndpointGetsNothing() {
        db.owner().jdbc().sql("UPDATE webhook_endpoints SET active = false WHERE id = :id").param("id", second).update();
        String event = Events.posted(tenant);

        intake.record(List.of(event));

        assertThat(deliveryEndpoints(Events.idOf(event))).containsExactly(first);
    }

    @Test
    void anEventOfATenantWithoutEndpointsIsRememberedAndCreatesNothing() {
        UUID lonely = new LedgerFixtures(db.owner()).newTenant();
        String event = Events.posted(lonely);

        assertThat(intake.record(List.of(event))).isEqualTo(1);

        assertThat(deliveryEndpoints(Events.idOf(event))).isEmpty();
        assertThat(processed()).isEqualTo(1);
    }

    @Test
    void aMessageThatIsNotAnEventIsSkippedAndTheRestOfTheBatchIsRecorded() {
        String event = Events.posted(tenant);

        assertThat(intake.record(List.of("not json", "{\"event_id\": \"nope\"}", event))).isEqualTo(1);

        assertThat(deliveryEndpoints(Events.idOf(event))).hasSize(2);
    }

    /** One transaction per batch: an event is never remembered without its deliveries. */
    @Test
    void whenTheBatchFailsNothingOfItIsKept() {
        db.owner().jdbc().sql("REVOKE INSERT ON webhook_deliveries FROM ledger_app").update();
        try {
            assertThatThrownBy(() -> intake.record(List.of(Events.posted(tenant), Events.posted(tenant))))
                    .rootCause().hasMessageContaining("permission denied");
        } finally {
            db.owner().jdbc().sql("GRANT INSERT ON webhook_deliveries TO ledger_app").update();
        }
        assertThat(processed()).isZero();
    }

    private UUID endpoint(UUID owner, String url) {
        UUID id = UUID.randomUUID();
        db.owner().jdbc().sql("INSERT INTO webhook_endpoints (id, tenant_id, url, secret) VALUES (:id, :t, :url, 's')")
                .param("id", id).param("t", owner).param("url", url).update();
        return id;
    }

    private List<UUID> deliveryEndpoints(UUID eventId) {
        return db.owner().jdbc().sql("SELECT endpoint_id FROM webhook_deliveries WHERE event_id = :e")
                .param("e", eventId).query(UUID.class).list();
    }

    private long processed() {
        return db.owner().jdbc().sql("SELECT count(*) FROM processed_events WHERE consumer = 'webhooks'")
                .query(Long.class).single();
    }
}

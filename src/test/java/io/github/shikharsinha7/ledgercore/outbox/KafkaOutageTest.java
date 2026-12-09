package io.github.shikharsinha7.ledgercore.outbox;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Kafka;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import io.github.shikharsinha7.ledgercore.webhooks.EventIntake;
import io.github.shikharsinha7.ledgercore.webhooks.WebhookConsumer;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Failure L-F-15, end to end with real parts: postings from the real transfer code, the publisher, the Kafka sink, a
 * broker, and the webhook consumer. While the broker doesn't answer, postings carry on and their events wait in the
 * outbox; once it answers again, every one of them reaches the topic, and the consumer handles each exactly once.
 */
class KafkaOutageTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static OwnDatabase db;

    @BeforeAll
    static void start() {
        db = OwnDatabase.start();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    @Test
    void eventsPostedWhileKafkaIsDownReachTheTopicAndTheConsumerExactlyOnceOnceItIsBack() throws InterruptedException {
        TransferService transfers = db.transfers();
        LedgerFixtures ledger = new LedgerFixtures(db.owner());
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        List<Long> customers = ledger.newCustomers(tenant, 20);
        UUID endpoint = UUID.randomUUID();
        db.owner().jdbc().sql("INSERT INTO webhook_endpoints (id, tenant_id, url, secret) VALUES (:id, :t, 'https://a.example/h', 's')")
                .param("id", endpoint).param("t", tenant).update();
        String topic = "outage-test-" + UUID.randomUUID();
        KafkaTopic eventsTopic = new KafkaTopic(Kafka.bootstrapServers(), topic, 3, (short) 1);
        KafkaEventSink sink = new KafkaEventSink(eventsTopic);
        try (OutboxPublisher publisher = new OutboxPublisher(db::openAppConnection, sink, 100, Duration.ofMillis(200),
                Duration.ofSeconds(2))) {
            transfers.transfer(transfer(tenant, funding, customers.getFirst(), 100));
            assertThat(publisher.publishPending()).isEqualTo(1);   // the producer and the topic exist

            Kafka.pause();
            try {
                for (int i = 0; i < 1_000; i++) {
                    assertThat(transfers.transfer(transfer(tenant, funding, customers.get(i % 20), 1 + i % 50)))
                            .isInstanceOf(Posted.class);   // postings don't wait for Kafka
                }
                assertThat(publisher.publishPending()).isZero();   // the round fails: nothing marked
                assertThat(unpublished()).isEqualTo(1_000);
            } finally {
                Kafka.unpause();
            }

            Instant giveUp = Instant.now().plus(Duration.ofSeconds(90));
            while (unpublished() > 0 && Instant.now().isBefore(giveUp)) {
                publisher.publishPending();
                Thread.sleep(100);
            }
            assertThat(unpublished()).isZero();
        } finally {
            sink.close();
        }

        Set<UUID> stored = new HashSet<>(db.owner().jdbc().sql("SELECT event_id FROM outbox_events")
                .query(UUID.class).list());
        // Read until every stored event has been seen: a count alone could be reached with copies standing in for
        // events not read yet.
        List<ConsumerRecord<String, String>> records = Kafka.readUntil(topic, 3,
                read -> read.stream().map(r -> eventId(r.value())).collect(Collectors.toSet()).containsAll(stored),
                Duration.ofSeconds(60));
        Map<UUID, List<String>> byEvent = records.stream().collect(Collectors.groupingBy(
                r -> eventId(r.value()),
                Collectors.mapping(ConsumerRecord::value, Collectors.toList())));

        assertThat(byEvent.keySet()).isEqualTo(stored);   // every event arrived, and nothing else did
        // At-least-once: a batch Kafka took while it hung can arrive as well as its resend. A copy is the same event,
        // byte for byte, so a consumer can skip it by event_id.
        assertThat(byEvent.values()).allSatisfy(copies -> assertThat(new HashSet<>(copies)).hasSize(1));
        System.out.printf("Kafka outage: %d events, %d records on the topic (%d copies)%n", stored.size(),
                records.size(), records.size() - stored.size());

        // The plan's acceptance: every event arrives exactly once at the consumer, copies and all.
        EventIntake intake = new EventIntake(new Transactions(new DataSourceTransactionManager(db.app())),
                JdbcClient.create(db.app()), LedgerMetrics.unregistered());
        try (WebhookConsumer consumer = new WebhookConsumer(Kafka.bootstrapServers(), "outage-" + UUID.randomUUID(),
                eventsTopic, intake, Duration.ofMillis(200), Duration.ofSeconds(1))) {
            Instant until = Instant.now().plus(Duration.ofSeconds(60));
            while (count("SELECT count(*) FROM processed_events") < stored.size() && Instant.now().isBefore(until)) {
                consumer.pollOnce(Duration.ofMillis(500));
            }
        }
        assertThat(new HashSet<>(db.owner().jdbc().sql("SELECT event_id FROM processed_events")
                .query(UUID.class).list())).isEqualTo(stored);
        assertThat(count("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = '" + endpoint + "'"))
                .isEqualTo(stored.size());
        assertThat(count("SELECT count(*) FROM (SELECT event_id FROM webhook_deliveries GROUP BY event_id "
                + "HAVING count(*) > 1) copies")).isZero();
    }

    private static long count(String sql) {
        return db.owner().jdbc().sql(sql).query(Long.class).single();
    }

    private static UUID eventId(String message) {
        return UUID.fromString(JSON.readTree(message).get("event_id").stringValue());
    }

    private static long unpublished() {
        return db.owner().jdbc().sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL")
                .query(Long.class).single();
    }
}

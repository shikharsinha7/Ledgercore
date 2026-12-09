package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.outbox.KafkaTopic;
import io.github.shikharsinha7.ledgercore.support.Events;
import io.github.shikharsinha7.ledgercore.support.Kafka;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** The consumer against a real broker ({@link Kafka}) and a database of its own. Each test has its own topic and group. */
class WebhookConsumerTest {

    static OwnDatabase db;

    private final String topicName = "consumer-test-" + UUID.randomUUID();
    private final String group = "group-" + UUID.randomUUID();
    private KafkaTopic topic;
    private EventIntake intake;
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
    void anEndpointAndATopic() {
        db.empty();
        topic = new KafkaTopic(Kafka.bootstrapServers(), topicName, 3, (short) 1);
        intake = new EventIntake(new Transactions(new DataSourceTransactionManager(db.app())),
                JdbcClient.create(db.app()), LedgerMetrics.unregistered());
        tenant = new LedgerFixtures(db.owner()).newTenant();
        db.owner().jdbc().sql("INSERT INTO webhook_endpoints (id, tenant_id, url, secret) VALUES (:id, :t, 'https://a.example/h', 's')")
                .param("id", UUID.randomUUID()).param("t", tenant).update();
    }

    /** At-least-once in, once out: copies on the topic still give one processed event and one delivery each. */
    @Test
    void everyEventIsRecordedOnceThoughTheTopicHoldsCopies() {
        List<String> events = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            events.add(Events.posted(tenant));
        }
        List<String> withCopies = new ArrayList<>(events);
        withCopies.addAll(events.subList(0, 10));
        produce(withCopies);

        try (WebhookConsumer consumer = consumer(intake)) {
            pollUntil(consumer, () -> count("processed_events") == 50 && count("webhook_deliveries") == 50);
        }

        assertThat(count("processed_events")).isEqualTo(50);
        assertThat(count("webhook_deliveries")).isEqualTo(50);
    }

    /**
     * The database commits first, the offsets second. When the database part fails, nothing is committed to Kafka, so
     * the same records come again and are recorded then.
     */
    @Test
    void whenTheDatabaseFailsTheOffsetsStayAndTheSameRecordsComeAgain() {
        List<String> events = List.of(Events.posted(tenant), Events.posted(tenant), Events.posted(tenant));
        produce(events);
        List<String> offered = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger calls = new AtomicInteger();
        EventIntake failsOnce = new EventIntake(null, null, null) {
            @Override
            public int record(List<String> messages) {
                offered.addAll(messages);
                if (calls.getAndIncrement() == 0) {
                    throw new IllegalStateException("the database is down");
                }
                return intake.record(messages);
            }
        };

        try (WebhookConsumer consumer = consumer(failsOnce)) {
            pollUntil(consumer, () -> count("processed_events") == 3);
        }

        assertThat(count("processed_events")).isEqualTo(3);
        assertThat(calls.get()).isGreaterThanOrEqualTo(2);
        // everything offered the first time was offered again
        assertThat(offered.stream().filter(events::contains).count()).isGreaterThanOrEqualTo(6);
    }

    /** Committed offsets are where the group continues: a consumer that starts later reads only what's new. */
    @Test
    void aConsumerThatStartsLaterContinuesFromTheCommittedOffsets() {
        produce(List.of(Events.posted(tenant), Events.posted(tenant)));
        try (WebhookConsumer first = consumer(intake)) {
            pollUntil(first, () -> count("processed_events") == 2);
        }
        String later = Events.posted(tenant);
        produce(List.of(later));
        List<String> offered = Collections.synchronizedList(new ArrayList<>());
        EventIntake recording = new EventIntake(null, null, null) {
            @Override
            public int record(List<String> messages) {
                offered.addAll(messages);
                return intake.record(messages);
            }
        };

        try (WebhookConsumer second = consumer(recording)) {
            pollUntil(second, () -> count("processed_events") == 3);
        }

        assertThat(offered).containsExactly(later);
    }

    private WebhookConsumer consumer(EventIntake withIntake) {
        return new WebhookConsumer(Kafka.bootstrapServers(), group, topic, withIntake, Duration.ofMillis(200),
                Duration.ofSeconds(1));
    }

    private void produce(List<String> messages) {
        topic.ensureExists();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, Kafka.bootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            for (String message : messages) {
                producer.send(new ProducerRecord<>(topicName, Events.idOf(message).toString(), message));
            }
            producer.flush();
        }
    }

    private static void pollUntil(WebhookConsumer consumer, BooleanSupplier done) {
        Instant giveUp = Instant.now().plus(Duration.ofSeconds(60));
        while (!done.getAsBoolean() && Instant.now().isBefore(giveUp)) {
            consumer.pollOnce(Duration.ofMillis(200));
        }
    }

    private long count(String table) {
        return db.owner().jdbc().sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }
}

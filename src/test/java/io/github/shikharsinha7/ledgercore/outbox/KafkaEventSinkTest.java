package io.github.shikharsinha7.ledgercore.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shikharsinha7.ledgercore.support.Kafka;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The Kafka sink against a real broker ({@link Kafka}); each test sends to a topic of its own. */
class KafkaEventSinkTest {

    private final String topic = "sink-test-" + UUID.randomUUID();
    private final KafkaEventSink sink = new KafkaEventSink(new KafkaTopic(Kafka.bootstrapServers(), topic, 3, (short) 1));

    @AfterEach
    void close() {
        sink.close();
    }

    @Test
    void everyEventLandsOnTheTopicKeyedByItsAggregateInTheOrderSent() {
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        List<OutboxEvent> events = List.of(event(1, first), event(2, second), event(3, first), event(4, first));

        sink.send(events);

        List<ConsumerRecord<String, String>> records = Kafka.readAll(topic, 3, 4, Duration.ofSeconds(20));
        assertThat(records).extracting(ConsumerRecord::key).containsExactlyInAnyOrder(first, second, first, first);
        assertThat(records).extracting(ConsumerRecord::value).containsExactlyInAnyOrderElementsOf(
                events.stream().map(OutboxEvent::message).toList());
        // one key, one partition, in the order sent
        assertThat(records.stream().filter(r -> r.key().equals(first)).map(ConsumerRecord::value).toList())
                .containsExactly(events.get(0).message(), events.get(2).message(), events.get(3).message());
        assertThat(records.stream().filter(r -> r.key().equals(first)).map(ConsumerRecord::partition).distinct())
                .hasSize(1);
    }

    @Test
    void theTopicIsCreatedWithItsPartitionsBeforeTheFirstSend() throws Exception {
        sink.send(List.of(event(1, UUID.randomUUID().toString())));

        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, Kafka.bootstrapServers()))) {
            TopicDescription description = admin.describeTopics(List.of(topic)).allTopicNames().get().get(topic);
            assertThat(description.partitions()).hasSize(3);
        }
    }

    @Test
    void theProducerWaitsForEveryInSyncReplicaAndIsIdempotent() {
        Map<String, Object> config = KafkaEventSink.producerConfig("broker:9092");

        assertThat(config).containsEntry(ProducerConfig.ACKS_CONFIG, "all")
                .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)
                .containsEntry(ProducerConfig.LINGER_MS_CONFIG, 5)
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10_000);
    }

    /**
     * Kafka refuses one record of the batch (here: bigger than the topic allows). The whole batch must fail, so the
     * publisher marks none of it; returning normally would mark an event published that Kafka never stored.
     */
    @Test
    void aRecordKafkaRefusesFailsTheWholeBatch() throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, Kafka.bootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1)
                    .configs(Map.of("max.message.bytes", "1000")))).all().get();
        }
        OutboxEvent small = event(1, "small");
        OutboxEvent big = new OutboxEvent(2, UUID.randomUUID(), UUID.randomUUID(), "transaction", "big",
                "transaction.posted", "{\"padding\":\"" + "x".repeat(5_000) + "\"}");

        assertThatThrownBy(() -> sink.send(List.of(small, big))).isInstanceOf(EventSink.SendFailed.class)
                .hasMessageContaining("RecordTooLarge");
    }

    /** No broker at that name: the batch fails at once, and the app (which made the sink) wasn't stopped by it. */
    @Test
    void aBrokerNameThatDoesntResolveFailsTheBatchNotTheApp() {
        KafkaEventSink nowhere = new KafkaEventSink(new KafkaTopic("kafka.invalid:9092", topic, 3, (short) 1));

        assertThatThrownBy(() -> nowhere.send(List.of(event(1, "x")))).isInstanceOf(EventSink.SendFailed.class);
        nowhere.close();
    }

    /**
     * A broker that hangs: each batch fails within the send timeout, not minutes later, and once it answers again the
     * next batch works. The second batch matters most: it gets a new producer (the failed one was thrown away), which
     * has never heard where the topic's partitions are, and each send would wait max.block.ms for that, 50 times over,
     * if the sink kept going after the first send failed.
     */
    @Test
    void aBrokerThatDoesntAnswerFailsEachBatchWithinTheTimeoutAndTheNextBatchWorksOnceItsBack() {
        sink.send(List.of(event(1, "before")));   // the producer and the topic exist
        Kafka.pause();
        try {
            assertFailsQuickly(batch(2, 50));   // the producer that knew the broker
            assertFailsQuickly(batch(100, 50));   // a new producer that never reached it
        } finally {
            Kafka.unpause();
        }

        sink.send(List.of(event(3, "after")));

        // The paused broker may still write the batch it had already received (see KafkaOutageTest), so read until
        // both records are seen, not until any two are.
        List<String> keys = Kafka.readUntil(topic, 3, records -> records.stream().map(ConsumerRecord::key).toList()
                .containsAll(List.of("before", "after")), Duration.ofSeconds(30)).stream().map(ConsumerRecord::key).toList();
        assertThat(keys).contains("before", "after");
    }

    private void assertFailsQuickly(List<OutboxEvent> batch) {
        long started = System.nanoTime();
        assertThatThrownBy(() -> sink.send(batch)).isInstanceOf(EventSink.SendFailed.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(20));
    }

    private static List<OutboxEvent> batch(long firstId, int size) {
        return java.util.stream.LongStream.range(firstId, firstId + size).mapToObj(id -> event(id, "during-" + id))
                .toList();
    }

    private static OutboxEvent event(long id, String aggregateId) {
        UUID eventId = UUID.randomUUID();
        return new OutboxEvent(id, eventId, UUID.randomUUID(), "transaction", aggregateId, "transaction.posted",
                "{\"event_id\":\"" + eventId + "\",\"n\":" + id + "}");
    }
}

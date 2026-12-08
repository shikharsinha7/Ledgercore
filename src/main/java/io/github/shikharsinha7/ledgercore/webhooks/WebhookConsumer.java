package io.github.shikharsinha7.ledgercore.webhooks;

import io.github.shikharsinha7.ledgercore.outbox.KafkaTopic;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the event topic and hands each batch to {@link EventIntake}. The order of the two commits is the point:
 *
 * <ol>
 *   <li>the database transaction that records the batch commits;</li>
 *   <li>then the Kafka offsets, which tell Kafka the batch is done.</li>
 * </ol>
 *
 * A crash between the two means Kafka sends the batch again, and the intake skips every event it already has. The
 * other order would lose events: offsets committed, then a crash before the database commit, and Kafka would never
 * send them again. Offsets are never committed automatically ({@code enable.auto.commit=false}).
 *
 * <p>Any failure (the database, the broker) closes the consumer; the next poll makes a new one, which starts again
 * from the last committed offsets. Polls after a failure wait, as the outbox publisher's rounds do.
 */
public class WebhookConsumer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WebhookConsumer.class);

    private final String bootstrapServers;
    private final String groupId;
    private final KafkaTopic topic;
    private final EventIntake intake;
    private final Duration firstRetry;
    private final Duration maxRetry;

    private KafkaConsumer<String, String> consumer;
    private int failedPolls;
    private long nextPollNanos = System.nanoTime();

    public WebhookConsumer(String bootstrapServers, String groupId, KafkaTopic topic, EventIntake intake,
                           Duration firstRetry, Duration maxRetry) {
        this.bootstrapServers = bootstrapServers;
        this.groupId = groupId;
        this.topic = topic;
        this.intake = intake;
        this.firstRetry = firstRetry;
        this.maxRetry = maxRetry;
    }

    static Map<String, Object> consumerConfig(String bootstrapServers, String groupId) {
        return Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, groupId,
                ConsumerConfig.CLIENT_ID_CONFIG, "ledgercore-webhooks",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,       // offsets only after the database commit
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",   // a new group starts from the first event
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false, // the topic is made with its partitions, not by accident
                ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    }

    /**
     * One poll: wait up to {@code wait} for records, record them in one database transaction, then commit their
     * offsets. Returns how many records it read; 0 when there were none, while waiting after a failure, and when it
     * fails.
     */
    public synchronized int pollOnce(Duration wait) {
        if (System.nanoTime() - nextPollNanos < 0) {
            return 0;
        }
        try {
            if (consumer == null) {
                topic.ensureExists();
                consumer = new KafkaConsumer<>(consumerConfig(bootstrapServers, groupId));
                consumer.subscribe(List.of(topic.name()));
            }
            ConsumerRecords<String, String> records = consumer.poll(wait);
            if (records.isEmpty()) {
                return 0;
            }
            List<String> messages = new ArrayList<>(records.count());
            for (ConsumerRecord<String, String> record : records) {
                messages.add(record.value());
            }
            intake.record(messages);   // 1. the database commits
            consumer.commitSync();     // 2. only then: Kafka marks these records done for our group
            if (failedPolls > 0) {
                log.info("webhook consumer is reading again, after {} failed poll(s)", failedPolls);
                failedPolls = 0;
            }
            return records.count();
        } catch (RuntimeException failed) {
            closeConsumer();   // the next poll starts again from the last committed offsets
            failedPolls++;
            long waitMillis = Math.min(maxRetry.toMillis(), firstRetry.toMillis() << Math.min(failedPolls - 1, 20));
            nextPollNanos = System.nanoTime() + Duration.ofMillis(waitMillis).toNanos();
            log.warn("webhook consumer: poll failed ({}); next try in {} ms", failed.toString(), waitMillis);
            return 0;
        }
    }

    @Override
    public synchronized void close() {
        closeConsumer();
    }

    private void closeConsumer() {
        if (consumer != null) {
            try {
                consumer.close(Duration.ofSeconds(2));
            } catch (RuntimeException ignored) {
                // closing a consumer whose broker is gone can fail; it's dropped either way
            }
            consumer = null;
        }
    }
}

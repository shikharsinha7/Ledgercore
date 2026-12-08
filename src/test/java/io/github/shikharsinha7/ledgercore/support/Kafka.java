package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.TestcontainersConfiguration;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One Kafka broker for every test that needs one, started on first use and stopped when the test JVM ends (by
 * Testcontainers' Ryuk). Each test class uses topics of its own, so they don't see each other's records.
 */
public final class Kafka {

    private static KafkaContainer broker;

    private Kafka() {
    }

    public static synchronized KafkaContainer broker() {
        if (broker == null) {
            broker = new KafkaContainer(DockerImageName.parse(TestcontainersConfiguration.KAFKA_IMAGE));
            broker.start();
        }
        return broker;
    }

    public static String bootstrapServers() {
        return broker().getBootstrapServers();
    }

    /** Freezes the broker's processes: connections stay open, but nothing answers. Like a hung or unreachable broker. */
    public static void pause() {
        broker().getDockerClient().pauseContainerCmd(broker().getContainerId()).exec();
    }

    public static void unpause() {
        broker().getDockerClient().unpauseContainerCmd(broker().getContainerId()).exec();
    }

    /**
     * Every record on the topic, read from the beginning of each partition: waits until at least {@code atLeast} have
     * arrived (or {@code timeout} passes), then reads a little longer so late copies are counted too. Records of one
     * partition come in their order; partitions follow one another.
     */
    public static List<ConsumerRecord<String, String>> readAll(String topic, int partitions, int atLeast,
                                                               Duration timeout) {
        return readUntil(topic, partitions, records -> records.size() >= atLeast, timeout);
    }

    /**
     * Every record on the topic, read from the beginning of each partition, until {@code done} holds for what has
     * arrived (or {@code timeout} passes), then a little longer so late copies are counted too.
     */
    public static List<ConsumerRecord<String, String>> readUntil(String topic, int partitions,
                                                                 Predicate<List<ConsumerRecord<String, String>>> done,
                                                                 Duration timeout) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            List<TopicPartition> all = new ArrayList<>();
            for (int p = 0; p < partitions; p++) {
                all.add(new TopicPartition(topic, p));
            }
            consumer.assign(all);
            consumer.seekToBeginning(all);
            List<ConsumerRecord<String, String>> records = new ArrayList<>();
            Instant giveUp = Instant.now().plus(timeout);
            while (!done.test(records) && Instant.now().isBefore(giveUp)) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            consumer.poll(Duration.ofMillis(500)).forEach(records::add);
            return records;
        }
    }
}

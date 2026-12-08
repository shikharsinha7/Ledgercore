package io.github.shikharsinha7.ledgercore.outbox;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.TopicExistsException;

/**
 * The events topic, created with its partitions by whichever side reaches Kafka first: the publisher's sink before its
 * first send, the webhook consumer before it subscribes. Created here rather than by the broker on first use, so the
 * partition count doesn't depend on the broker's settings.
 */
public final class KafkaTopic {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String bootstrapServers;
    private final String name;
    private final int partitions;
    private final short replicationFactor;
    private volatile boolean exists;

    public KafkaTopic(String bootstrapServers, String name, int partitions, short replicationFactor) {
        this.bootstrapServers = bootstrapServers;
        this.name = name;
        this.partitions = partitions;
        this.replicationFactor = replicationFactor;
    }

    public String name() {
        return name;
    }

    public String bootstrapServers() {
        return bootstrapServers;
    }

    /** Creates the topic unless it exists ("already exists" is fine). Throws if Kafka can't be reached in 10 s. */
    public void ensureExists() {
        if (exists) {
            return;
        }
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) TIMEOUT.toMillis()))) {
            admin.createTopics(List.of(new NewTopic(name, partitions, replicationFactor))).all()
                    .get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new KafkaException("could not create topic " + name, e.getCause());
            }
        } catch (TimeoutException e) {
            throw new KafkaException("could not create topic " + name + " within " + TIMEOUT.toSeconds() + " s", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KafkaException("interrupted while creating topic " + name, e);
        }
        exists = true;
    }
}

package io.github.shikharsinha7.ledgercore.outbox;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import java.sql.DriverManager;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The outbox publisher, the sink it sends to, and the backlog the outbox gauges read. The publisher connects with the
 * app's own database settings ({@code spring.datasource.*}, as {@code ledger_app}), but on a connection of its own,
 * outside the pool: see {@link OutboxPublisher} for why.
 */
@Configuration(proxyBeanMethods = false)
public class OutboxConfig {

    /** After a failed round the publisher waits this long at most before trying again. */
    static final Duration MAX_RETRY = Duration.ofSeconds(30);

    /**
     * {@code ledger.events.sink}: {@code kafka} sends each event to the {@code ledger.events.kafka.topic} topic;
     * {@code log} writes it to the app's log instead, for running without a broker.
     */
    @Bean(destroyMethod = "close")
    EventSink eventSink(@Value("${ledger.events.sink:kafka}") String sink, KafkaTopic eventsTopic) {
        return switch (sink) {
            case "kafka" -> new KafkaEventSink(eventsTopic);
            case "log" -> new LogEventSink();
            default -> throw new IllegalStateException("ledger.events.sink must be kafka or log, not \"" + sink + "\"");
        };
    }

    /** The events topic: the sink sends to it, the webhook consumer reads it. Nothing connects until first use. */
    @Bean
    KafkaTopic eventsTopic(@Value("${ledger.events.kafka.bootstrap-servers:localhost:29092}") String bootstrapServers,
                           @Value("${ledger.events.kafka.topic:ledger.events}") String topic,
                           @Value("${ledger.events.kafka.partitions:3}") int partitions,
                           @Value("${ledger.events.kafka.replication-factor:1}") short replicationFactor) {
        return new KafkaTopic(bootstrapServers, topic, partitions, replicationFactor);
    }

    /** The backlog, behind the two outbox gauges. Every instance reports it, publisher or not: it's one table. */
    @Bean
    OutboxBacklog outboxBacklog(JdbcClient jdbc, LedgerMetrics metrics) {
        OutboxBacklog backlog = new OutboxBacklog(jdbc);
        metrics.watchOutbox(backlog::unpublished, backlog::oldestAgeSeconds);
        return backlog;
    }

    @Bean(destroyMethod = "close")
    OutboxPublisher outboxPublisher(@Value("${spring.datasource.url}") String url,
                                    @Value("${spring.datasource.username}") String username,
                                    @Value("${spring.datasource.password}") String password,
                                    EventSink sink,
                                    @Value("${ledger.events.batch-size:100}") int batchSize,
                                    @Value("${ledger.events.poll-interval:500ms}") Duration pollInterval) {
        return new OutboxPublisher(() -> DriverManager.getConnection(url, username, password), sink, batchSize,
                pollInterval, MAX_RETRY);
    }
}

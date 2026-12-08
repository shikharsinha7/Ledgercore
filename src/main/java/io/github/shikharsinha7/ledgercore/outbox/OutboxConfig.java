package io.github.shikharsinha7.ledgercore.outbox;

import java.sql.DriverManager;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The outbox publisher and the sink it sends to. The publisher connects with the app's own database settings
 * ({@code spring.datasource.*}, as {@code ledger_app}), but on a connection of its own, outside the pool: see
 * {@link OutboxPublisher} for why.
 */
@Configuration(proxyBeanMethods = false)
public class OutboxConfig {

    /** After a failed round the publisher waits this long at most before trying again. */
    static final Duration MAX_RETRY = Duration.ofSeconds(30);

    /** {@code ledger.events.sink}: {@code log} writes each event to the app's log. */
    @Bean
    EventSink eventSink(@Value("${ledger.events.sink:log}") String sink) {
        return switch (sink) {
            case "log" -> new LogEventSink();
            default -> throw new IllegalStateException("ledger.events.sink must be log, not \"" + sink + "\"");
        };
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

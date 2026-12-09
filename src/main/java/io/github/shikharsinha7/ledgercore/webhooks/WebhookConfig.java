package io.github.shikharsinha7.ledgercore.webhooks;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.outbox.KafkaTopic;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The webhook consumer, the delivery dispatcher, and the URL check both they and the API use. */
@Configuration(proxyBeanMethods = false)
public class WebhookConfig {

    @Bean
    WebhookUrls webhookUrls(@Value("${ledger.webhooks.allow-loopback:false}") boolean allowLoopback) {
        return new WebhookUrls(allowLoopback);
    }

    @Bean
    DeliveryDispatcher deliveryDispatcher(JdbcClient jdbc, WebhookUrls urls,
                                          @Value("${ledger.webhooks.batch-size:10}") int batchSize,
                                          @Value("${ledger.webhooks.request-timeout:10s}") Duration requestTimeout,
                                          @Value("${ledger.webhooks.lease:30s}") Duration lease,
                                          LedgerMetrics metrics) {
        return new DeliveryDispatcher(jdbc, urls, batchSize, requestTimeout, lease, metrics);
    }

    @Bean(destroyMethod = "close")
    WebhookConsumer webhookConsumer(KafkaTopic eventsTopic, EventIntake intake) {
        return new WebhookConsumer(eventsTopic.bootstrapServers(), "ledgercore-webhooks", eventsTopic, intake,
                Duration.ofMillis(500), Duration.ofSeconds(30));
    }
}

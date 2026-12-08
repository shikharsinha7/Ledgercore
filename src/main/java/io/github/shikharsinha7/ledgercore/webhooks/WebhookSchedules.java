package io.github.shikharsinha7.ledgercore.webhooks;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The two background jobs of webhooks, each with its own switch (the integration tests turn both off and drive them
 * directly): the consumer polls the events topic, and the dispatcher sends due deliveries every second.
 */
public final class WebhookSchedules {

    private static final Logger log = LoggerFactory.getLogger(WebhookSchedules.class);

    private WebhookSchedules() {
    }

    /** {@code ledger.webhooks.consume}: read events from Kafka and create deliveries. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "ledger.webhooks.consume", havingValue = "true", matchIfMissing = true)
    public static class Consume {

        private final WebhookConsumer consumer;

        public Consume(WebhookConsumer consumer) {
            this.consumer = consumer;
        }

        @Scheduled(fixedDelayString = "${ledger.webhooks.poll-interval:100ms}")
        void poll() {
            consumer.pollOnce(Duration.ofMillis(500));   // never throws: a failed poll is logged and retried later
        }
    }

    /** {@code ledger.webhooks.dispatch}: send due deliveries. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "ledger.webhooks.dispatch", havingValue = "true", matchIfMissing = true)
    public static class Dispatch {

        private final DeliveryDispatcher dispatcher;

        public Dispatch(DeliveryDispatcher dispatcher) {
            this.dispatcher = dispatcher;
        }

        /**
         * Spring keeps a repeating schedule going after an exception anyway; catching it here turns a stack trace a
         * second, while the database is down, into one warning line a second.
         */
        @Scheduled(fixedDelayString = "${ledger.webhooks.dispatch-interval:1s}")
        void dispatch() {
            try {
                dispatcher.dispatchDue();
            } catch (RuntimeException failed) {
                log.warn("webhook dispatcher: round failed ({}); trying again next round", failed.toString());
            }
        }
    }
}

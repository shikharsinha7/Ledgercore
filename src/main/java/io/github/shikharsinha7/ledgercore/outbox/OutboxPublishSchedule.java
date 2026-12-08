package io.github.shikharsinha7.ledgercore.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link OutboxPublisher#publishPending} every {@code ledger.events.poll-interval} (default 500 ms), each round
 * starting that long after the previous one finished. Every running app does this; only the one holding the
 * publisher's lock actually sends. {@code ledger.events.publish=false} switches it off: the integration tests do, and
 * drive publishers of their own.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.events.publish", havingValue = "true", matchIfMissing = true)
public class OutboxPublishSchedule {

    private final OutboxPublisher publisher;

    public OutboxPublishSchedule(OutboxPublisher publisher) {
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${ledger.events.poll-interval:500ms}",
               initialDelayString = "${ledger.events.poll-interval:500ms}")
    void publish() {
        publisher.publishPending();   // never throws: a failed round is logged and retried later
    }
}

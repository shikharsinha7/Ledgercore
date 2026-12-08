package io.github.shikharsinha7.ledgercore.outbox;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A sink that writes one log line per event, for running without a broker ({@code ledger.events.sink=log}). The log
 * line is the event's only destination: once logged, the event counts as published.
 */
public class LogEventSink implements EventSink {

    private static final Logger log = LoggerFactory.getLogger(LogEventSink.class);

    @Override
    public void send(List<OutboxEvent> events) {
        for (OutboxEvent event : events) {
            log.info("event {} {} {} {} (outbox row {}, tenant {})", event.eventId(), event.eventType(),
                    event.aggregateType(), event.aggregateId(), event.id(), event.tenantId());
        }
    }
}

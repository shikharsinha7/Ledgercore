package io.github.shikharsinha7.ledgercore.outbox;

import java.util.List;

/**
 * Where the outbox publisher sends events. The publisher marks a batch published only after {@link #send} has
 * returned, so the contract is strict: return only once every event in the batch is safely stored at the other end;
 * otherwise throw, and the whole batch stays unpublished and is sent again later.
 */
public interface EventSink extends AutoCloseable {

    /** Sends the events in this order. Returns only when every one is acknowledged; throws otherwise. */
    void send(List<OutboxEvent> events);

    /** Releases whatever the sink holds open (a Kafka producer). Nothing by default. */
    @Override
    default void close() {
    }

    /** A sink that couldn't confirm a batch. The publisher logs it, backs off and tries the batch again. */
    class SendFailed extends RuntimeException {
        public SendFailed(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

package io.github.shikharsinha7.ledgercore.outbox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Sends outbox events to a Kafka topic, one record per event: the key is the event's aggregate id (the transaction or
 * hold it is about), the value its JSON message. {@link #send} returns only once Kafka has acknowledged every record of
 * the batch, which is what lets the publisher mark them published.
 *
 * <p>The producer is the safe kind: {@code acks=all} (the broker answers once every in-sync replica has the record)
 * and idempotent (the broker drops a record the producer resends after a network error, so a retry inside the client
 * can't write it twice). Neither stops the duplicates the outbox itself can make, when a batch is acknowledged but
 * never marked: those carry the same {@code event_id}, and consumers skip them.
 *
 * <p>The producer and the topic ({@link KafkaTopic}) are made on first use, so the app starts whether or not Kafka
 * is up. If a send fails the producer is thrown away, and the next round makes a new one: a broker that was
 * unreachable, or a name that didn't resolve, gets a clean start instead of a client retrying in the background
 * between rounds.
 */
public class KafkaEventSink implements EventSink {

    /** How long one batch may wait for Kafka before the round fails: metadata, the send and the acknowledgements. */
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

    private final KafkaTopic topic;

    private KafkaProducer<String, String> producer;

    public KafkaEventSink(KafkaTopic topic) {
        this.topic = topic;
    }

    /** The producer settings. */
    static Map<String, Object> producerConfig(String bootstrapServers) {
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ProducerConfig.CLIENT_ID_CONFIG, "ledgercore-outbox",
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.LINGER_MS_CONFIG, 5,
                // bounds on every wait, so a round with Kafka gone fails in seconds instead of minutes
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) SEND_TIMEOUT.toMillis(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    }

    @Override
    public synchronized void send(List<OutboxEvent> events) {
        long deadline = System.nanoTime() + SEND_TIMEOUT.toNanos();
        try {
            KafkaProducer<String, String> kafka = producer();
            List<Future<RecordMetadata>> acks = new ArrayList<>(events.size());
            for (OutboxEvent event : events) {
                Future<RecordMetadata> ack = kafka.send(new ProducerRecord<>(topic.name(), event.aggregateId(), event.message()));
                if (ack.isDone()) {
                    // Failed before it was even queued, usually because no partition information arrived within
                    // max.block.ms. Stop here: every further send would wait max.block.ms again (100 sends, 500 s).
                    ack.get();
                }
                acks.add(ack);
            }
            for (Future<RecordMetadata> ack : acks) {
                ack.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            discardProducer();
            throw new SendFailed("interrupted while waiting for Kafka", interrupted);
        } catch (ExecutionException | TimeoutException | KafkaException failed) {
            discardProducer();
            Throwable cause = failed instanceof ExecutionException ? failed.getCause() : failed;
            throw new SendFailed("Kafka did not acknowledge the batch: " + cause, cause);
        }
    }

    @Override
    public synchronized void close() {
        discardProducer();
    }

    private KafkaProducer<String, String> producer() {
        topic.ensureExists();
        if (producer == null) {
            producer = new KafkaProducer<>(producerConfig(topic.bootstrapServers()));
        }
        return producer;
    }

    private void discardProducer() {
        if (producer != null) {
            producer.close(Duration.ZERO);   // don't wait: whatever it still held is sent again with the batch
            producer = null;
        }
    }
}

package io.github.shikharsinha7.ledgercore.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The schedule's wiring, without a database: a publisher that only counts its rounds stands in for the real one. The
 * integration tests switch the schedule off, so this is where it's seen running.
 */
class OutboxPublishScheduleTest {

    private final AtomicInteger rounds = new AtomicInteger();

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(OutboxPublishSchedule.class)
            .withBean(OutboxPublisher.class, () -> new OutboxPublisher(null, null, 1, Duration.ZERO, Duration.ZERO) {
                @Override
                public int publishPending() {
                    rounds.incrementAndGet();
                    return 0;
                }
            });

    @Test
    void itPublishesAgainAndAgainAtTheConfiguredInterval() {
        context.withPropertyValues("ledger.events.poll-interval=50ms").run(app -> {
            assertThat(app).hasSingleBean(OutboxPublishSchedule.class);
            Instant giveUp = Instant.now().plus(Duration.ofSeconds(5));
            while (rounds.get() < 3 && Instant.now().isBefore(giveUp)) {
                Thread.sleep(10);
            }
            assertThat(rounds.get()).isGreaterThanOrEqualTo(3);
        });
    }

    @Test
    void itIsOnUnlessSwitchedOff() {
        context.run(app -> assertThat(app).hasSingleBean(OutboxPublishSchedule.class));
        context.withPropertyValues("ledger.events.publish=false")
                .run(app -> assertThat(app).doesNotHaveBean(OutboxPublishSchedule.class));
    }

    @Test
    void theSinkIsChosenBySettingAndAnUnknownOneStopsTheApp() {
        OutboxConfig config = new OutboxConfig();
        KafkaTopic topic = new KafkaTopic("localhost:29092", "ledger.events", 3, (short) 1);
        assertThat(config.eventSink("kafka", topic))
                .isInstanceOf(KafkaEventSink.class);
        assertThat(config.eventSink("log", topic))
                .isInstanceOf(LogEventSink.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> config.eventSink("kafak", topic))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("kafak");
    }
}

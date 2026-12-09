package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The two webhook schedules' wiring, with stand-ins that count their rounds. The integration tests switch both off. */
class WebhookSchedulesTest {

    private final AtomicInteger polls = new AtomicInteger();
    private final AtomicInteger dispatches = new AtomicInteger();

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(WebhookSchedules.Consume.class, WebhookSchedules.Dispatch.class)
            .withBean(WebhookConsumer.class, () -> new WebhookConsumer(null, null, null, null, Duration.ZERO,
                    Duration.ZERO) {
                @Override
                public int pollOnce(Duration wait) {
                    polls.incrementAndGet();
                    return 0;
                }
            })
            .withBean(DeliveryDispatcher.class, () -> new DeliveryDispatcher(null, null, 1, Duration.ZERO,
                    Duration.ZERO, null) {
                @Override
                public int dispatchDue() {
                    dispatches.incrementAndGet();
                    throw new IllegalStateException("a failed round must not stop the schedule");
                }
            });

    @Test
    void bothRunAgainAndAgainEvenWhenARoundFails() {
        context.withPropertyValues("ledger.webhooks.poll-interval=20ms", "ledger.webhooks.dispatch-interval=20ms")
                .run(app -> {
                    Instant giveUp = Instant.now().plus(Duration.ofSeconds(5));
                    while ((polls.get() < 3 || dispatches.get() < 3) && Instant.now().isBefore(giveUp)) {
                        Thread.sleep(10);
                    }
                    assertThat(polls.get()).isGreaterThanOrEqualTo(3);
                    assertThat(dispatches.get()).isGreaterThanOrEqualTo(3);
                });
    }

    @Test
    void eachIsOnUnlessSwitchedOff() {
        context.run(app -> {
            assertThat(app).hasSingleBean(WebhookSchedules.Consume.class);
            assertThat(app).hasSingleBean(WebhookSchedules.Dispatch.class);
        });
        context.withPropertyValues("ledger.webhooks.consume=false", "ledger.webhooks.dispatch=false").run(app -> {
            assertThat(app).doesNotHaveBean(WebhookSchedules.Consume.class);
            assertThat(app).doesNotHaveBean(WebhookSchedules.Dispatch.class);
        });
    }
}

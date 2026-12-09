package io.github.shikharsinha7.ledgercore.holds;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The schedule's wiring, without a database: a sweeper that only counts its passes stands in for the real one. The
 * other tests switch the schedule off, so this is where it's seen running.
 */
class ExpirySweepScheduleTest {

    private final AtomicInteger passes = new AtomicInteger();

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ExpirySweepSchedule.class)
            .withBean(ExpirySweeper.class, () -> new ExpirySweeper(null, null, null, null, null, null, null, 1) {
                @Override
                public int sweep() {
                    passes.incrementAndGet();
                    return 0;
                }
            });

    @Test
    void itSweepsAgainAndAgainAtTheConfiguredInterval() {
        context.withPropertyValues("ledger.holds.sweep-interval=50ms").run(app -> {
            assertThat(app).hasSingleBean(ExpirySweepSchedule.class);
            Instant giveUp = Instant.now().plus(Duration.ofSeconds(5));
            while (passes.get() < 3 && Instant.now().isBefore(giveUp)) {
                Thread.sleep(10);
            }
            assertThat(passes.get()).isGreaterThanOrEqualTo(3);
        });
    }

    @Test
    void itIsOnUnlessSwitchedOff() {
        context.run(app -> assertThat(app).hasSingleBean(ExpirySweepSchedule.class));
        context.withPropertyValues("ledger.holds.sweep=false")
                .run(app -> assertThat(app).doesNotHaveBean(ExpirySweepSchedule.class));
    }
}

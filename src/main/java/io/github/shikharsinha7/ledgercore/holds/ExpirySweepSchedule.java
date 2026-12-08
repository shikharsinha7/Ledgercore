package io.github.shikharsinha7.ledgercore.holds;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link ExpirySweeper#sweep} every {@code ledger.holds.sweep-interval} (default 5 s), each pass starting that
 * long after the previous one finished. {@code ledger.holds.sweep=false} switches it off: the tests do, so a hold a
 * test has moved past its deadline stays ACTIVE until the test itself expires it.
 *
 * <p>Every running app sweeps. Two sweepers racing for one hold are safe, for the same reason a capture racing a void
 * is: only one conditional update finds the hold ACTIVE.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.holds.sweep", havingValue = "true", matchIfMissing = true)
public class ExpirySweepSchedule {

    private final ExpirySweeper sweeper;

    public ExpirySweepSchedule(ExpirySweeper sweeper) {
        this.sweeper = sweeper;
    }

    @Scheduled(fixedDelayString = "${ledger.holds.sweep-interval:5s}",
               initialDelayString = "${ledger.holds.sweep-interval:5s}")
    void sweep() {
        sweeper.sweep();
    }
}

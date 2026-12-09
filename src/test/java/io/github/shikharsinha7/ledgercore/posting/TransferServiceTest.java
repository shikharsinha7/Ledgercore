package io.github.shikharsinha7.ledgercore.posting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Which strategy the service runs: the one {@code ledger.strategy} names, or none at all. No database needed. */
class TransferServiceTest {

    /** A strategy that only counts its calls. */
    private record Fake(Strategy kind, AtomicInteger calls) implements PostingStrategy {

        Fake(Strategy kind) {
            this(kind, new AtomicInteger());
        }

        @Override
        public PostingResult postOnce(TransferCommand command) {
            calls.incrementAndGet();
            return new PostingResult.Busy();
        }
    }

    @Test
    void runsTheConfiguredStrategy() {
        Fake pessimistic = new Fake(Strategy.PESSIMISTIC);
        Fake optimistic = new Fake(Strategy.OPTIMISTIC);

        TransferService service = new TransferService(List.of(pessimistic, optimistic), new RetryPolicy(),
                LedgerMetrics.unregistered(), Strategy.OPTIMISTIC);
        service.transfer(null);

        assertThat(optimistic.calls()).hasValue(1);
        assertThat(pessimistic.calls()).hasValue(0);
    }

    @Test
    void refusesToStartWithoutTheConfiguredStrategy() {
        assertThatThrownBy(() -> new TransferService(List.of(new Fake(Strategy.PESSIMISTIC)), new RetryPolicy(),
                LedgerMetrics.unregistered(), Strategy.OPTIMISTIC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("no posting strategy OPTIMISTIC");
    }
}

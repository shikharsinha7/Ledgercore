package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The entry point for moving money. The API and the tests call this, never a strategy directly.
 *
 * <p>It runs the strategy's attempt in a {@link RetryLoop}: when an attempt fails for a transient reason, a whole new
 * attempt runs, in a new transaction. {@link RetryPolicy} decides which failures to retry and how long to wait.
 *
 * <p>The strategy is chosen once, at startup, from {@code ledger.strategy} (default PESSIMISTIC).
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final PostingStrategy strategy;
    private final RetryLoop retries;

    /** The service the app runs: every strategy is a bean, and {@code ledger.strategy} says which one to use. */
    @Autowired
    public TransferService(List<PostingStrategy> strategies, RetryPolicy retryPolicy, LedgerMetrics metrics,
                           @Value("${ledger.strategy:PESSIMISTIC}") Strategy configured) {
        this(strategies.stream().filter(s -> s.kind() == configured).findFirst()
                .orElseThrow(() -> new IllegalStateException("no posting strategy " + configured)), retryPolicy,
                metrics);
        log.info("posting strategy: {}", configured);
    }

    /** A service on one given strategy: for tests, which run every strategy in one application. */
    public TransferService(PostingStrategy strategy, RetryPolicy retryPolicy, LedgerMetrics metrics) {
        this.strategy = strategy;
        this.retries = new RetryLoop(retryPolicy, metrics);
    }

    /** The same, with metrics nobody scrapes: for tests that don't look at them. */
    public TransferService(PostingStrategy strategy, RetryPolicy retryPolicy) {
        this(strategy, retryPolicy, LedgerMetrics.unregistered());
    }

    public PostingResult transfer(TransferCommand command) {
        return retries.run(RequestKind.TRANSFER, () -> strategy.postOnce(command));
    }
}

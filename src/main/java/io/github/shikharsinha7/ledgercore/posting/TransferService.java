package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy.Decision;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The entry point for moving money. The API and the tests call this, never a strategy directly.
 *
 * <p>It runs the strategy's attempt and, when the attempt fails for a transient reason, runs a whole new attempt.
 * The retry loop is here, outside the transaction, on purpose: a failed transaction in PostgreSQL can't continue (every
 * statement after an error fails until ROLLBACK), so the only correct retry is a fresh transaction from the top, key
 * claim included. {@link RetryPolicy} decides which failures to retry and how long to wait.
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final PostingStrategy strategy;
    private final RetryPolicy retryPolicy;

    public TransferService(PostingStrategy strategy, RetryPolicy retryPolicy) {
        this.strategy = strategy;
        this.retryPolicy = retryPolicy;
    }

    public PostingResult transfer(TransferCommand command) {
        long started = System.nanoTime();
        for (int attempt = 1; ; attempt++) {
            try {
                return strategy.postOnce(command);
            } catch (KeyInFlightException duplicateStillRunning) {
                return new Busy();
            } catch (RuntimeException failure) {
                Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
                Decision decision = retryPolicy.afterFailure(failure, attempt, elapsed);
                String sqlState = SqlState.of(failure).orElse("none");
                switch (decision) {
                    case RETRY -> sleep(retryPolicy.backoff(attempt, ThreadLocalRandom.current()));
                    case TRY_AGAIN_LATER -> {
                        log.warn("transfer gave up after {} attempt(s) in {} ms, last SQLSTATE {}", attempt,
                                elapsed.toMillis(), sqlState);
                        return new TryAgain("gave up after " + attempt + " attempt(s), SQLSTATE " + sqlState);
                    }
                    case FAIL -> throw failure;
                }
            }
        }
    }

    private static void sleep(Duration backoff) {
        try {
            Thread.sleep(backoff);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry", e);
        }
    }
}

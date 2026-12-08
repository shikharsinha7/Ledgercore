package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy.Decision;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one money-moving request: an attempt, and when the attempt fails for a transient reason, a whole new attempt.
 * Transfers, holds and reversals all go through it.
 *
 * <p>The loop sits outside the transaction on purpose. A failed transaction in PostgreSQL can't continue (every
 * statement after an error fails until ROLLBACK), so the only correct retry is a fresh transaction from the top, key
 * claim included. {@link RetryPolicy} decides which failures to retry and how long to wait.
 */
public final class RetryLoop {

    private static final Logger log = LoggerFactory.getLogger(RetryLoop.class);

    private final RetryPolicy retryPolicy;

    public RetryLoop(RetryPolicy retryPolicy) {
        this.retryPolicy = retryPolicy;
    }

    /**
     * @param what    names the request in the log ("transfer", "hold capture")
     * @param attempt one attempt, in one transaction that has rolled back completely if it throws
     */
    public PostingResult run(String what, Supplier<PostingResult> attempt) {
        long started = System.nanoTime();
        for (int attempts = 1; ; attempts++) {
            try {
                return attempt.get();
            } catch (KeyInFlightException duplicateStillRunning) {
                return new Busy();
            } catch (RuntimeException failure) {
                Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
                Decision decision = retryPolicy.afterFailure(failure, attempts, elapsed);
                String sqlState = SqlState.of(failure).orElse("none");
                switch (decision) {
                    case RETRY -> sleep(retryPolicy.backoff(attempts, ThreadLocalRandom.current()));
                    case TRY_AGAIN_LATER -> {
                        log.warn("{} gave up after {} attempt(s) in {} ms, last SQLSTATE {}", what, attempts,
                                elapsed.toMillis(), sqlState);
                        return new TryAgain("gave up after " + attempts + " attempt(s), SQLSTATE " + sqlState);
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

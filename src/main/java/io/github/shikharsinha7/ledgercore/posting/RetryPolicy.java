package io.github.shikharsinha7.ledgercore.posting;

import java.time.Duration;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Decides what to do when an attempt fails with an exception, and how long to wait before the next one.
 *
 * <p>Three answers:
 * <ul>
 *   <li><b>RETRY</b>: a serialization failure (40001), a deadlock (40P01), a lock wait that timed out (55P03), or an
 *       OPTIMISTIC update that found the account changed ({@link OptimisticConflictException}). They say nothing
 *       about the request, only about other transactions at that moment, and their transaction has rolled back
 *       completely, so a brand-new attempt may well succeed. At most 8 attempts, and no new attempt
 *       starts once 3 seconds have passed since the first one began.</li>
 *   <li><b>TRY_AGAIN_LATER</b>: the retries ran out, a statement passed {@code statement_timeout} (57014), or no
 *       connection could be had (class 08, or the pool had none free). The client gets {@code 503} and should retry
 *       later with the same key.</li>
 *   <li><b>FAIL</b>: anything else, including a CHECK violation. That's a bug, not bad luck, and retrying would only
 *       repeat it.</li>
 * </ul>
 *
 * <p><b>Why the 3-second budget.</b> A lock wait costs up to {@code lock_timeout} (2 s) before it fails. Eight of
 * them in a row would keep a client waiting over 16 seconds, long after it gave up. With the budget, a lock timeout
 * gets one retry (about 4 s in total), while the cheap failures (40001, 40P01, which fail in milliseconds) still get
 * up to 8 attempts.
 *
 * <p><b>Backoff: exponential with full jitter.</b> Before attempt n+1 wait a random time between 0 and
 * min(200 ms, 5 ms × 2^(n−1)). Random, so requests that collided once don't collide again in lockstep.
 */
@Component
public class RetryPolicy {

    public enum Decision { RETRY, TRY_AGAIN_LATER, FAIL }

    private static final Set<String> RETRYABLE = Set.of(SqlState.SERIALIZATION_FAILURE, SqlState.DEADLOCK_DETECTED,
            SqlState.LOCK_NOT_AVAILABLE);

    private final int maxAttempts;
    private final Duration budget;
    private final Duration baseBackoff;
    private final Duration maxBackoff;

    public RetryPolicy() {
        this(8, Duration.ofSeconds(3), Duration.ofMillis(5), Duration.ofMillis(200));
    }

    public RetryPolicy(int maxAttempts, Duration budget, Duration baseBackoff, Duration maxBackoff) {
        this.maxAttempts = maxAttempts;
        this.budget = budget;
        this.baseBackoff = baseBackoff;
        this.maxBackoff = maxBackoff;
    }

    /**
     * @param attemptsMade attempts so far, including the one that just failed (1 after the first)
     * @param elapsed      time since the first attempt began
     */
    public Decision afterFailure(Throwable failure, int attemptsMade, Duration elapsed) {
        if (retryable(failure)) {
            boolean mayStartAnother = attemptsMade < maxAttempts && elapsed.compareTo(budget) < 0;
            return mayStartAnother ? Decision.RETRY : Decision.TRY_AGAIN_LATER;
        }
        String sqlState = SqlState.of(failure).orElse("");
        if (sqlState.equals(SqlState.QUERY_CANCELED) || sqlState.startsWith(SqlState.CONNECTION_EXCEPTION_CLASS)
                || failure instanceof CannotCreateTransactionException) {
            return Decision.TRY_AGAIN_LATER;
        }
        return Decision.FAIL;
    }

    /** A failure about other transactions at that moment, not about the request: worth a brand-new attempt. */
    public boolean retryable(Throwable failure) {
        return RETRYABLE.contains(SqlState.of(failure).orElse("")) || failure instanceof OptimisticConflictException;
    }

    /** How long to wait before the next attempt, after {@code attemptsMade} attempts. */
    public Duration backoff(int attemptsMade, RandomGenerator random) {
        // 5, 10, 20, 40, 80, 160 ms, then 200 from the 7th on (the shift is capped only so it can never overflow)
        Duration exponential = baseBackoff.multipliedBy(1L << Math.min(attemptsMade - 1, 20));
        Duration ceiling = exponential.compareTo(maxBackoff) < 0 ? exponential : maxBackoff;
        return Duration.ofNanos(random.nextLong(ceiling.toNanos() + 1));
    }

    public int maxAttempts() {
        return maxAttempts;
    }
}

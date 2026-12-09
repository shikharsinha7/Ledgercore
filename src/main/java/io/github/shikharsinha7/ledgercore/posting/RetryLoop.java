package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.LedgerMetrics.LockStage;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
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
 *
 * <p>Every request passes through here, so this is where the metrics are counted ({@link LedgerMetrics}): each failed
 * attempt by its reason, and each request by how it ended.
 */
public final class RetryLoop {

    private static final Logger log = LoggerFactory.getLogger(RetryLoop.class);

    private final RetryPolicy retryPolicy;
    private final LedgerMetrics metrics;

    public RetryLoop(RetryPolicy retryPolicy, LedgerMetrics metrics) {
        this.retryPolicy = retryPolicy;
        this.metrics = metrics;
    }

    /**
     * @param request which kind of request this is, for the log and the metrics
     * @param attempt one attempt, in one transaction that has rolled back completely if it throws
     */
    public PostingResult run(RequestKind request, Supplier<PostingResult> attempt) {
        long started = System.nanoTime();
        for (int attempts = 1; ; attempts++) {
            try {
                return ended(request, attempt.get());
            } catch (KeyInFlightException duplicateStillRunning) {
                metrics.lockTimeout(LockStage.KEY);
                return ended(request, new Busy());
            } catch (RuntimeException failure) {
                countFailedAttempt(request, failure);
                Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
                Decision decision = retryPolicy.afterFailure(failure, attempts, elapsed);
                String sqlState = SqlState.of(failure).orElse("none");
                switch (decision) {
                    case RETRY -> sleep(retryPolicy.backoff(attempts, ThreadLocalRandom.current()));
                    case TRY_AGAIN_LATER -> {
                        if (retryPolicy.retryable(failure)) {
                            metrics.retryExhausted(request);
                        }
                        log.warn("{} gave up after {} attempt(s) in {} ms, last SQLSTATE {}", request.label(),
                                attempts, elapsed.toMillis(), sqlState);
                        return ended(request,
                                new TryAgain("gave up after " + attempts + " attempt(s), SQLSTATE " + sqlState));
                    }
                    case FAIL -> {
                        metrics.requestEnded(request, ErrorCode.INTERNAL.name());
                        throw failure;
                    }
                }
            }
        }
    }

    /** Counts an attempt that failed, by why. Only the reasons the metrics name; anything else shows in the outcome. */
    private void countFailedAttempt(RequestKind request, RuntimeException failure) {
        if (failure instanceof OptimisticConflictException) {
            metrics.optimisticConflict(request);
            return;
        }
        switch (SqlState.of(failure).orElse("")) {
            case SqlState.SERIALIZATION_FAILURE -> metrics.serializationFailure(request);
            case SqlState.DEADLOCK_DETECTED -> metrics.deadlock(request);
            case SqlState.LOCK_NOT_AVAILABLE -> metrics.lockTimeout(LockStage.ACCOUNT);
            case SqlState.CHECK_VIOLATION -> metrics.checkViolation();
            default -> { }
        }
    }

    /** Counts how the request ended and passes the result on. */
    private PostingResult ended(RequestKind request, PostingResult result) {
        metrics.requestEnded(request, outcome(result));
        return result;
    }

    /** The outcome label: the API's code where the answer has one. */
    static String outcome(PostingResult result) {
        return switch (result) {
            case Posted posted -> "POSTED";
            case Succeeded succeeded -> "SUCCEEDED";
            case Replayed replayed -> "REPLAYED";
            case Rejected rejected -> rejected.code().name();
            case KeyReused keyReused -> ErrorCode.IDEMPOTENCY_KEY_REUSED.name();
            case Busy busy -> ErrorCode.REQUEST_IN_PROGRESS.name();
            case TryAgain tryAgain -> ErrorCode.TRY_AGAIN.name();
        };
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

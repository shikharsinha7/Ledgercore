package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.posting.KeyInFlightException;
import io.github.shikharsinha7.ledgercore.posting.OptimisticConflictException;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.SqlState;
import io.github.shikharsinha7.ledgercore.posting.Strategy;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wraps a strategy and counts what happens to its attempts, without changing them: every call and every exception
 * passes straight through. Build a {@code TransferService} on it to see how many attempts a workload took and why the
 * failed ones failed. (The production metrics for the same numbers arrive in week 6.)
 */
public final class CountingStrategy implements PostingStrategy {

    private final PostingStrategy delegate;

    /** Every call to {@link #postOnce}, so attempts minus requests is the number of retries. */
    public final AtomicInteger attempts = new AtomicInteger();
    public final AtomicInteger serializationFailures = new AtomicInteger();
    public final AtomicInteger deadlocks = new AtomicInteger();
    /** Lock timeouts after the key claim (on an account). */
    public final AtomicInteger lockTimeouts = new AtomicInteger();
    /** OPTIMISTIC updates that found the account changed since it was read. */
    public final AtomicInteger optimisticConflicts = new AtomicInteger();
    /** Lock timeouts on the key claim itself: a duplicate was still running. */
    public final AtomicInteger keyInFlight = new AtomicInteger();
    /** Any other exception: in a correct strategy this stays at zero. */
    public final AtomicInteger otherErrors = new AtomicInteger();

    public CountingStrategy(PostingStrategy delegate) {
        this.delegate = delegate;
    }

    @Override
    public Strategy kind() {
        return delegate.kind();
    }

    @Override
    public PostingResult postOnce(TransferCommand command) {
        attempts.incrementAndGet();
        try {
            return delegate.postOnce(command);
        } catch (KeyInFlightException e) {
            keyInFlight.incrementAndGet();
            throw e;
        } catch (OptimisticConflictException e) {
            optimisticConflicts.incrementAndGet();
            throw e;
        } catch (RuntimeException e) {
            String sqlState = SqlState.of(e).orElse("");
            switch (sqlState) {
                case SqlState.SERIALIZATION_FAILURE -> serializationFailures.incrementAndGet();
                case SqlState.DEADLOCK_DETECTED -> deadlocks.incrementAndGet();
                case SqlState.LOCK_NOT_AVAILABLE -> lockTimeouts.incrementAndGet();
                default -> otherErrors.incrementAndGet();
            }
            throw e;
        }
    }

    @Override
    public String toString() {
        return kind() + ": attempts=" + attempts + " optimisticConflicts=" + optimisticConflicts
                + " serializationFailures=" + serializationFailures + " deadlocks=" + deadlocks
                + " lockTimeouts=" + lockTimeouts + " keyInFlight=" + keyInFlight + " otherErrors=" + otherErrors;
    }
}

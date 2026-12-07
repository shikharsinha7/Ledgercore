package io.github.shikharsinha7.ledgercore.posting;

/**
 * An OPTIMISTIC update matched 0 rows: since the account was read, another transaction changed it (its
 * {@code version} moved), froze it, or spent the money. Thrown inside the transaction, so it rolls back everything the
 * attempt wrote. {@link RetryPolicy} treats it like a serialization failure: retry with a fresh read.
 */
public class OptimisticConflictException extends RuntimeException {

    public OptimisticConflictException(long accountId) {
        super("account " + accountId + " changed between the read and the write");
    }
}

package io.github.shikharsinha7.ledgercore.posting;

/**
 * The key claim waited {@code lock_timeout} for another transaction holding the same key, and gave up. That other
 * transaction is this same request still running (a duplicate), so retrying here would only wait again: the answer
 * is {@code 409 REQUEST_IN_PROGRESS}, and the client retries later with the same key.
 *
 * <p>It exists because PostgreSQL reports this wait and a wait for an account lock with the same SQLSTATE (55P03),
 * and the two need opposite treatment. The strategy converts the error where the claim runs, so it can't be confused
 * with a lock timeout later in the transaction (which is retried).
 */
public class KeyInFlightException extends RuntimeException {

    public KeyInFlightException(Throwable lockTimeout) {
        super("another request with this idempotency key is still running", lockTimeout);
    }
}

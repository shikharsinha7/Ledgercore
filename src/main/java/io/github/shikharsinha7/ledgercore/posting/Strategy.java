package io.github.shikharsinha7.ledgercore.posting;

/**
 * The ways of posting a transfer safely under concurrency. The service runs one, chosen with {@code ledger.strategy}
 * (environment variable {@code LEDGER_STRATEGY}); the tests run all of them.
 */
public enum Strategy {

    /** Lock both accounts ({@code SELECT ... FOR UPDATE}, lowest id first), then check and write. Conflicts wait. */
    PESSIMISTIC,

    /**
     * Read without locking, then write only if each account's {@code version} is still the one read. A conflict
     * updates 0 rows, and the whole attempt is retried with a fresh read.
     */
    OPTIMISTIC,

    /**
     * Read and write plainly at SERIALIZABLE isolation, and let PostgreSQL detect any conflict: it aborts one of the
     * transactions with SQLSTATE 40001, and the whole attempt is retried.
     */
    SERIALIZABLE
}

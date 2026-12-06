package io.github.shikharsinha7.ledgercore.posting;

/**
 * One way of posting a transfer safely under concurrency. PESSIMISTIC (row locks) is the one that exists; the plan
 * adds OPTIMISTIC and SERIALIZABLE, which differ only in how they read and update the two accounts.
 */
public interface PostingStrategy {

    /**
     * Makes one attempt, in one database transaction that starts by claiming the idempotency key. Every outcome that
     * should be stored (a success, a business rejection) is stored with the key and committed. A database error (a
     * lock timeout, a deadlock) is thrown after the transaction has rolled back, claim included; the caller decides
     * whether to try again. A claim that timed out waiting for a duplicate throws {@link KeyInFlightException}.
     */
    PostingResult postOnce(TransferCommand command);
}

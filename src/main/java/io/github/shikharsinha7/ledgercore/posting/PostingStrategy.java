package io.github.shikharsinha7.ledgercore.posting;

/**
 * One way of posting a transfer safely under concurrency. PESSIMISTIC (row locks) is the one that exists; the plan
 * adds OPTIMISTIC and SERIALIZABLE, which differ only in how they read and update the two accounts.
 */
public interface PostingStrategy {

    /**
     * Makes one attempt, in one database transaction. Business rejections are returned as a result. Database errors
     * (a lock timeout, a deadlock) are thrown, after the transaction has rolled back, for the caller to deal with.
     */
    PostingResult postOnce(TransferCommand command);
}

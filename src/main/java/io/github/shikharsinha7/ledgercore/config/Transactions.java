package io.github.shikharsinha7.ledgercore.config;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The transaction templates the service runs its database work through, one per isolation level.
 *
 * <p>Every money-moving request is exactly one database transaction, started explicitly with one of these templates,
 * never with {@code @Transactional}. Two reasons: the isolation level is visible where the transaction starts, and a
 * retry has to start a brand-new transaction from outside, which a method calling itself on a {@code @Transactional}
 * bean can't do (the call skips Spring's proxy, so no new transaction starts).
 */
@Component
public class Transactions {

    private final TransactionTemplate readCommitted;

    public Transactions(PlatformTransactionManager transactionManager) {
        readCommitted = new TransactionTemplate(transactionManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * READ COMMITTED, the level the PESSIMISTIC strategy runs at. It is also PostgreSQL's default; it is set
     * explicitly so the code says what it relies on and doesn't depend on the server's configuration.
     */
    public TransactionTemplate readCommitted() {
        return readCommitted;
    }
}

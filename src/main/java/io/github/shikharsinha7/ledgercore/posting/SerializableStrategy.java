package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * SERIALIZABLE: plain reads and plain relative updates, at SERIALIZABLE isolation.
 *
 * <p>The code takes no locks and checks no versions. PostgreSQL's serializable snapshot isolation watches what each
 * transaction read and wrote, and when two of them couldn't have run one after the other with the same result, it
 * aborts one with SQLSTATE 40001: for example, updating a row another transaction changed after this one's snapshot
 * was taken. {@link TransferService} retries the whole attempt with a fresh snapshot.
 *
 * <p>It's the simplest strategy to reason about: write the code as if it ran alone. The cost lands on the busy
 * accounts, where most attempts are aborted and retried. It also changes one detail of the key claim: a duplicate
 * that overlaps the original gets 40001 from {@code INSERT ... ON CONFLICT DO NOTHING} instead of 0 rows, and becomes a
 * replay on the retry.
 */
@Component
public class SerializableStrategy extends AbstractPostingStrategy {

    public SerializableStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                                AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                                JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
    }

    @Override
    public Strategy kind() {
        return Strategy.SERIALIZABLE;
    }

    @Override
    protected TransactionTemplate transaction() {
        return transactions.serializable();
    }

    /** {@code read_accounts}: no lock. SERIALIZABLE notices if what was read changes before COMMIT. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        return accounts.read(command.tenantId(), List.of(command.fromAccountId(), command.toAccountId()));
    }

    /** {@code post_line}: a plain relative update. A conflict surfaces as 40001, here or at COMMIT. */
    @Override
    protected BalanceChange applyLine(AccountRow account, long delta) {
        return accounts.postLine(account.id(), delta);
    }
}

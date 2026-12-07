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
 * OPTIMISTIC: read without locking, and write only if nothing changed in between. READ COMMITTED.
 *
 * <p>The accounts are read with a plain {@code SELECT}. Each balance change is a guarded {@code UPDATE}: it applies
 * only if the account's {@code version} is still the one read, the account is still ACTIVE, and the funds still cover
 * a debit. If anything changed, the update matches 0 rows, the attempt throws {@link OptimisticConflictException}, the
 * transaction rolls back (the key claim and any line already written with it), and {@link TransferService} retries
 * the whole attempt, which reads fresh values and so gets the right answer.
 *
 * <p>No transaction waits for another to finish its checks, which is cheap when accounts are rarely touched at the
 * same time. On a busy account most attempts lose the race and are thrown away: the work is wasted and the retries
 * add up.
 */
@Component
public class OptimisticStrategy extends AbstractPostingStrategy {

    public OptimisticStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                              AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                              JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
    }

    @Override
    public Strategy kind() {
        return Strategy.OPTIMISTIC;
    }

    @Override
    protected TransactionTemplate transaction() {
        return transactions.readCommitted();
    }

    /** {@code read_accounts}: no lock. Both rows come from one statement, so they're consistent with each other. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        return accounts.read(command.tenantId(), List.of(command.fromAccountId(), command.toAccountId()));
    }

    /** {@code post_line_optimistic}: applies only if the account is exactly as read. 0 rows means a conflict. */
    @Override
    protected BalanceChange applyLine(AccountRow account, long delta) {
        return accounts.postLineIfUnchanged(account.id(), delta, account.version())
                .orElseThrow(() -> new OptimisticConflictException(account.id()));
    }
}

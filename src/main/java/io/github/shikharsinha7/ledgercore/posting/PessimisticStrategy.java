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
 * PESSIMISTIC: lock both accounts, then check and write. READ COMMITTED.
 *
 * <p>{@code SELECT ... FOR UPDATE}, lowest id first, makes every other transaction that wants either account wait
 * until this one commits. So the rules are checked on rows nothing can change, nothing conflicts at write time, and
 * there's nothing to retry. The cost is waiting: on a busy account, transactions queue behind each other.
 */
@Component
public class PessimisticStrategy extends AbstractPostingStrategy {

    public PessimisticStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                               AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                               JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
    }

    @Override
    public Strategy kind() {
        return Strategy.PESSIMISTIC;
    }

    @Override
    protected TransactionTemplate transaction() {
        return transactions.readCommitted();
    }

    /** {@code lock_accounts}: locks both rows, lowest id first, so transfers in opposite directions can't deadlock. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        return accounts.lockInIdOrder(command.tenantId(), List.of(command.fromAccountId(), command.toAccountId()));
    }

    /** {@code post_line}: the row is locked, so a plain relative update is safe. */
    @Override
    protected BalanceChange applyLine(AccountRow account, long delta) {
        return accounts.postLine(account.id(), delta);
    }
}

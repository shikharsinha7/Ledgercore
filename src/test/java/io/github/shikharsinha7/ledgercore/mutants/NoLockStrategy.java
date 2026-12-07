package io.github.shikharsinha7.ledgercore.mutants;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mutant: PESSIMISTIC without its row lock. Balances are still changed relative to themselves, so no update is lost;
 * what breaks is the funds check, which now decides on a balance another transfer may be changing. The CHECK
 * constraint then refuses the overdraft, and the request ends in a database error instead of a clean refusal.
 */
public class NoLockStrategy extends PessimisticStrategy {

    public NoLockStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                          AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                          JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
    }

    /** The same rows, read without {@code FOR UPDATE}. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        return accounts.read(command.tenantId(), List.of(command.fromAccountId(), command.toAccountId()));
    }
}

package io.github.shikharsinha7.ledgercore.mutants;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mutant: PESSIMISTIC locking in the order the request names the accounts (from, then to) instead of by id. A→B and
 * B→A at the same time can now each hold one lock and wait for the other: a deadlock. PostgreSQL breaks it by aborting
 * one of them, which is retried, so money stays right; only the deadlock count shows the bug.
 */
public class UnorderedLockStrategy extends PessimisticStrategy {

    public UnorderedLockStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                                 AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                                 JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
    }

    /** Locks the source, then the destination, one statement each; returns them in id order, as the flow expects. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        List<AccountRow> rows = new ArrayList<>();
        rows.addAll(accounts.lockInIdOrder(command.tenantId(), List.of(command.fromAccountId())));
        rows.addAll(accounts.lockInIdOrder(command.tenantId(), List.of(command.toAccountId())));
        rows.sort(Comparator.comparingLong(AccountRow::id));
        return rows;
    }
}

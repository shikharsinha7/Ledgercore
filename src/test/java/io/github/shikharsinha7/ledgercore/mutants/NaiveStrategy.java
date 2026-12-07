package io.github.shikharsinha7.ledgercore.mutants;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * MUTANT: test code only, never in {@code src/main}. The classic wallet bug, kept as a control to prove the tests can
 * see it.
 *
 * <p>Everything is the real PESSIMISTIC strategy except two steps:
 * <ul>
 *   <li>the accounts are read <b>without</b> {@code FOR UPDATE}, so the funds check looks at values another
 *       transaction may be changing at that moment;</li>
 *   <li>the new balance is computed in Java from that read and written back as an <b>absolute</b> value
 *       ({@code balance_minor = :new_balance}) instead of relative to the current one.</li>
 * </ul>
 * Two transfers that read the same balance both write "their" new value, and one change is lost. Every request still
 * gets 201, the entries still balance, and nothing raises an error: only reconciliation notices.
 *
 * <p>({@code version = version + 1} stays relative, so the entry sequence keeps working and the damage shows up where
 * it would in a real system: in the balances, not as a crash.)
 */
public class NaiveStrategy extends PessimisticStrategy {

    private final JdbcClient jdbc;

    public NaiveStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                         AccountRepository accounts, JournalRepository journal, OutboxRepository outbox, JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, outbox, json);
        this.jdbc = jdbc;
    }

    /** Reads the accounts with no lock: the same query as lock_accounts, minus {@code FOR UPDATE}. */
    @Override
    protected List<AccountRow> loadAccounts(TransferCommand command) {
        return jdbc.sql("""
                        SELECT id, currency, allow_negative, balance_minor, held_minor, version, status
                        FROM accounts WHERE id = ANY(:ids) AND tenant_id = :tenant_id
                        ORDER BY id
                        """)
                .param("ids", new Long[] {command.fromAccountId(), command.toAccountId()})
                .param("tenant_id", command.tenantId())
                .query(AccountRow.class)
                .list();
    }

    /** Writes back the balance computed in Java from the (possibly stale) read: a read-modify-write. */
    @Override
    protected BalanceChange applyLine(AccountRow account, long delta) {
        return jdbc.sql("""
                        UPDATE accounts SET balance_minor = :new_balance, version = version + 1
                        WHERE id = :account_id
                        RETURNING balance_minor, version
                        """)
                .param("new_balance", account.balanceMinor() + delta)
                .param("account_id", account.id())
                .query(BalanceChange.class)
                .single();
    }
}

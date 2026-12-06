package io.github.shikharsinha7.ledgercore.posting;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL on {@code accounts} for posting. The statements are the verified ones from the reference's
 * {@code ledger_ops.sql}; each method names the statement it runs. Called inside a transaction, so every statement
 * runs on that transaction's connection.
 */
@Repository
public class AccountRepository {

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code lock_accounts}: locks the tenant's accounts with these ids, lowest id first, and returns them in that
     * order. PostgreSQL sorts the rows before it locks them, so the locks are taken in id order too. Every code path
     * that locks accounts goes through here, so two transfers in opposite directions can't each hold the account the
     * other one needs: no deadlock.
     *
     * <p>An id that doesn't exist, or belongs to another tenant, is simply missing from the result.
     */
    public List<AccountRow> lockInIdOrder(UUID tenantId, Collection<Long> ids) {
        return jdbc.sql("""
                        SELECT id, currency, allow_negative, balance_minor, held_minor, version, status
                        FROM accounts WHERE id = ANY(:ids) AND tenant_id = :tenant_id
                        ORDER BY id FOR UPDATE
                        """)
                .param("ids", ids.toArray(Long[]::new))
                .param("tenant_id", tenantId)
                .query(AccountRow.class)
                .list();
    }

    /**
     * {@code post_line}: adds {@code delta} to the balance and bumps {@code version}, which is also the account's entry
     * sequence. Relative ({@code balance_minor + :delta}), never a value computed in Java, so the database applies the
     * change to whatever the balance is at that moment. The no-overdraft CHECK is the backstop if the funds check in
     * code ever has a bug. The account must already be locked.
     */
    public BalanceChange postLine(long accountId, long delta) {
        return jdbc.sql("""
                        UPDATE accounts SET balance_minor = balance_minor + :delta, version = version + 1
                        WHERE id = :account_id
                        RETURNING balance_minor, version
                        """)
                .param("delta", delta)
                .param("account_id", accountId)
                .query(BalanceChange.class)
                .single();
    }

    /** The account's balance and version right after a posting: the new entry's balance_after and account_seq. */
    public record BalanceChange(long balanceMinor, long version) {
    }
}

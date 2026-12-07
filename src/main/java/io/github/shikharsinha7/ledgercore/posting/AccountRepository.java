package io.github.shikharsinha7.ledgercore.posting;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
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
     * {@code read_accounts}: the same rows as {@link #lockInIdOrder}, read without locking them (OPTIMISTIC). One
     * statement, so the two rows are a consistent picture of one moment, but nothing stops them changing right after.
     */
    public List<AccountRow> read(UUID tenantId, Collection<Long> ids) {
        return jdbc.sql("""
                        SELECT id, currency, allow_negative, balance_minor, held_minor, version, status
                        FROM accounts WHERE id = ANY(:ids) AND tenant_id = :tenant_id
                        ORDER BY id
                        """)
                .param("ids", ids.toArray(Long[]::new))
                .param("tenant_id", tenantId)
                .query(AccountRow.class)
                .list();
    }

    /**
     * {@code post_line_optimistic}: {@link #postLine}, but only if the account is exactly as it was read: the same
     * {@code version}, still ACTIVE, and (for a debit) still enough available money. Empty when any of that changed.
     *
     * <p>{@code status} is guarded here because a freeze must not bump {@code version}: version is the entry sequence,
     * and a bump without an entry would leave a gap. The funds condition is a second guard, like the CHECK constraint:
     * with the version unchanged the balance is the one the rules already checked.
     */
    public Optional<BalanceChange> postLineIfUnchanged(long accountId, long delta, long expectedVersion) {
        return jdbc.sql("""
                        UPDATE accounts SET balance_minor = balance_minor + :delta, version = version + 1
                        WHERE id = :account_id AND version = :expected_version AND status = 'ACTIVE'
                          AND (:delta >= 0 OR allow_negative OR balance_minor - held_minor >= -:delta)
                        RETURNING balance_minor, version
                        """)
                .param("delta", delta)
                .param("account_id", accountId)
                .param("expected_version", expectedVersion)
                .query(BalanceChange.class)
                .optional();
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

    // ----- account administration through the API: create and read (not part of ledger_ops.sql) -----

    /**
     * Creates a customer account (never a system account: {@code allow_negative} keeps its default, false). Empty
     * when the tenant already has an account with this {@code external_ref}: {@code ON CONFLICT DO NOTHING} reports
     * that as "no row" rather than as an error.
     */
    public Optional<Account> create(UUID tenantId, String externalRef, String currency) {
        return jdbc.sql("""
                        INSERT INTO accounts (tenant_id, external_ref, currency) VALUES (:tenant_id, :external_ref, :currency)
                        ON CONFLICT (tenant_id, external_ref) DO NOTHING
                        RETURNING id, external_ref, currency, allow_negative, balance_minor, held_minor, version, status
                        """)
                .param("tenant_id", tenantId)
                .param("external_ref", externalRef)
                .param("currency", currency)
                .query(Account.class)
                .optional();
    }

    /** The tenant's account with this id. Another tenant's account is not found, exactly like a missing one. */
    public Optional<Account> find(UUID tenantId, long accountId) {
        return jdbc.sql("""
                        SELECT id, external_ref, currency, allow_negative, balance_minor, held_minor, version, status
                        FROM accounts WHERE id = :id AND tenant_id = :tenant_id
                        """)
                .param("id", accountId)
                .param("tenant_id", tenantId)
                .query(Account.class)
                .optional();
    }

    public Optional<Long> findIdByExternalRef(UUID tenantId, String externalRef) {
        return jdbc.sql("SELECT id FROM accounts WHERE tenant_id = :tenant_id AND external_ref = :external_ref")
                .param("tenant_id", tenantId)
                .param("external_ref", externalRef)
                .query(Long.class)
                .optional();
    }

    /** A whole {@code accounts} row, for reading through the API. */
    public record Account(long id, String externalRef, String currency, boolean allowNegative, long balanceMinor,
                          long heldMinor, long version, String status) {
    }
}

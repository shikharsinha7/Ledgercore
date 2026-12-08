package io.github.shikharsinha7.ledgercore.holds;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for holds: the {@code hold_*} statements from the reference's {@code ledger_ops.sql}, each method naming the one
 * it runs. Some of them change {@code accounts} ({@code held_minor}), because a hold is two facts that must move
 * together: the hold row, and the money it reserves on its account.
 *
 * <p>Every method runs inside the caller's transaction. The lock order is the one every path follows: the account
 * first (the caller locks it with {@code lock_accounts}), the hold row second (the conditional updates here). No
 * statement here locks a hold before its account is locked.
 */
@Repository
public class HoldRepository {

    private static final String COLUMNS = "id, account_id, currency, amount_minor, status, captured_minor, expires_at";

    private static final RowMapper<HoldRow> HOLD = HoldRepository::hold;

    private final JdbcClient jdbc;

    public HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * {@code hold_authorize_bump}: reserves {@code amount} on the account by raising {@code held_minor}. The balance
     * and {@code version} don't change: no money moved, and version is the entry sequence. The caller checked the
     * funds on the locked row; the no-overdraft CHECK ({@code balance − held >= 0}) is the backstop.
     */
    public void reserve(long accountId, long amount) {
        jdbc.sql("UPDATE accounts SET held_minor = held_minor + :amount WHERE id = :account_id")
                .param("amount", amount)
                .param("account_id", accountId)
                .update();
    }

    /**
     * {@code hold_insert}: an ACTIVE hold that expires {@code ttlSeconds} from now by the database clock.
     * {@code clock_timestamp()}, not {@code now()}: now() is when the transaction started, which can be seconds ago
     * if it waited for a lock.
     */
    public HoldRow insert(UUID id, UUID tenantId, long accountId, String currency, long amount, long ttlSeconds) {
        return jdbc.sql("""
                        INSERT INTO holds (id, tenant_id, account_id, currency, amount_minor, expires_at)
                        VALUES (:id, :tenant_id, :account_id, :currency, :amount_minor,
                                clock_timestamp() + make_interval(secs => :ttl_seconds))
                        RETURNING\s""" + COLUMNS)
                .param("id", id)
                .param("tenant_id", tenantId)
                .param("account_id", accountId)
                .param("currency", currency)
                .param("amount_minor", amount)
                .param("ttl_seconds", ttlSeconds)
                .query(HOLD)
                .single();
    }

    /**
     * {@code hold_read}: the tenant's hold, read without a lock. A request reads it first only to learn which account
     * to lock; that's safe because a hold's account never changes. Its status can, so anything decided on the status
     * is decided again by a conditional update once the account is locked. Another tenant's hold is not found, like a
     * missing one.
     */
    public Optional<HoldRow> find(UUID tenantId, UUID holdId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE id = :id AND tenant_id = :tenant_id")
                .param("id", holdId)
                .param("tenant_id", tenantId)
                .query(HOLD)
                .optional();
    }

    /**
     * {@code hold_resolve_flip} for a void: ACTIVE becomes VOIDED, only if it is still ACTIVE. Of capture, void and
     * expiry racing for one hold, exactly one finds it ACTIVE; the others get empty and change nothing. A void has no
     * time condition: a hold past its deadline that the sweeper hasn't reached yet can still be voided, with the same
     * result as expiring it.
     */
    public Optional<HoldRow> voidIfActive(UUID holdId) {
        return jdbc.sql("""
                        UPDATE holds SET status = 'VOIDED', resolved_at = clock_timestamp()
                        WHERE id = :id AND status = 'ACTIVE'
                        RETURNING\s""" + COLUMNS)
                .param("id", holdId)
                .query(HOLD)
                .optional();
    }

    /**
     * {@code hold_release}: gives the reserved amount back to the account. Called only after a flip returned the
     * hold, so a hold is released at most once.
     */
    public void release(long accountId, long amount) {
        jdbc.sql("UPDATE accounts SET held_minor = held_minor - :amount WHERE id = :account_id")
                .param("amount", amount)
                .param("account_id", accountId)
                .update();
    }

    private static HoldRow hold(ResultSet rs, int row) throws SQLException {
        return new HoldRow(rs.getObject("id", UUID.class), rs.getLong("account_id"), rs.getString("currency"),
                rs.getLong("amount_minor"), rs.getString("status"), (Long) rs.getObject("captured_minor"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant());
    }
}

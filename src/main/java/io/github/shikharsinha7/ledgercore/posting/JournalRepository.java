package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The journal ({@code transactions} and {@code entries}), with the verified statements from {@code ledger_ops.sql}.
 * Inserts and reads only: the journal is append-only, and the app's role has no UPDATE or DELETE on it.
 */
@Repository
public class JournalRepository {

    private final JdbcClient jdbc;

    public JournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code insert_transaction}: the journal header. Its entries must follow before COMMIT. */
    public void insertTransaction(UUID id, UUID tenantId, TransactionKind kind, String description) {
        jdbc.sql("INSERT INTO transactions (id, tenant_id, kind, description) VALUES (:id, :tenant_id, :kind, :description)")
                .param("id", id)
                .param("tenant_id", tenantId)
                .param("kind", kind.name())
                .param("description", description)
                .update();
    }

    /**
     * {@code insert_capture_transaction}: the header of a capture, linked to its hold. {@code UNIQUE (hold_id)} means a
     * hold can be charged at most once even if every status check before this had a bug.
     */
    public void insertCaptureTransaction(UUID id, UUID tenantId, UUID holdId) {
        jdbc.sql("""
                        INSERT INTO transactions (id, tenant_id, kind, hold_id)
                        VALUES (:id, :tenant_id, 'HOLD_CAPTURE', :hold_id)
                        """)
                .param("id", id)
                .param("tenant_id", tenantId)
                .param("hold_id", holdId)
                .update();
    }

    /**
     * {@code insert_entry}: one signed line (credit +, debit −). {@code accountSeq} and {@code balanceAfterMinor} come
     * from the {@code post_line} that just changed the account, so they're exact.
     */
    public void insertEntry(UUID transactionId, long accountId, String currency, long accountSeq, long amountMinor,
                            long balanceAfterMinor) {
        jdbc.sql("""
                        INSERT INTO entries (transaction_id, account_id, currency, account_seq, amount_minor, balance_after_minor)
                        VALUES (:transaction_id, :account_id, :currency, :account_seq, :amount_minor, :balance_after_minor)
                        """)
                .param("transaction_id", transactionId)
                .param("account_id", accountId)
                .param("currency", currency)
                .param("account_seq", accountSeq)
                .param("amount_minor", amountMinor)
                .param("balance_after_minor", balanceAfterMinor)
                .update();
    }

    // ----- reading the journal: reversals and GET /v1/transactions/{id} -----

    /**
     * {@code reversal_check}, widened: the tenant's transaction header, whatever its kind (the caller decides what a
     * REVERSAL means for it). Another tenant's transaction is not found, like a missing one.
     */
    public Optional<Header> findHeader(UUID tenantId, UUID transactionId) {
        return jdbc.sql("""
                        SELECT id, kind, description, hold_id, reverses_transaction_id, created_at
                        FROM transactions WHERE id = :id AND tenant_id = :tenant_id
                        """)
                .param("id", transactionId)
                .param("tenant_id", tenantId)
                .query((rs, row) -> new Header(rs.getObject("id", UUID.class),
                        TransactionKind.valueOf(rs.getString("kind")), rs.getString("description"),
                        rs.getObject("hold_id", UUID.class), rs.getObject("reverses_transaction_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    /** {@code reversal_load}, with the sequence and balance too: a transaction's entries, in account id order. */
    public List<Line> lines(UUID transactionId) {
        return jdbc.sql("""
                        SELECT account_id, currency, account_seq, amount_minor, balance_after_minor
                        FROM entries WHERE transaction_id = :id ORDER BY account_id
                        """)
                .param("id", transactionId)
                .query(Line.class)
                .list();
    }

    /** The reversal of this transaction, if it has one. */
    public Optional<UUID> reversalOf(UUID transactionId) {
        return jdbc.sql("SELECT id FROM transactions WHERE reverses_transaction_id = :id")
                .param("id", transactionId)
                .query(UUID.class)
                .optional();
    }

    /**
     * {@code reversal_insert_tx}: the header of a reversal. Empty when the original already has one:
     * {@code ON CONFLICT (reverses_transaction_id) DO NOTHING} turns the unique constraint's refusal into "no row"
     * instead of SQLSTATE 23505, because an error would abort the transaction and the answer couldn't be stored
     * after it (the reference's v1.2 fix).
     */
    public Optional<UUID> insertReversal(UUID id, UUID tenantId, UUID originalId, String description) {
        return jdbc.sql("""
                        INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id, description)
                        VALUES (:id, :tenant_id, 'REVERSAL', :original_id, :description)
                        ON CONFLICT (reverses_transaction_id) DO NOTHING
                        RETURNING id
                        """)
                .param("id", id)
                .param("tenant_id", tenantId)
                .param("original_id", originalId)
                .param("description", description)
                .query(UUID.class)
                .optional();
    }

    /** A journal header. {@code holdId} only on a capture, {@code reversesTransactionId} only on a reversal. */
    public record Header(UUID id, TransactionKind kind, String description, UUID holdId, UUID reversesTransactionId,
                         Instant createdAt) {
    }

    /** One entry. */
    public record Line(long accountId, String currency, long accountSeq, long amountMinor, long balanceAfterMinor) {
    }
}

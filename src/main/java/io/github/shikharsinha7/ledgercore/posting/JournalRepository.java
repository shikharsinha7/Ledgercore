package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Inserts into the journal ({@code transactions} and {@code entries}), with the verified statements from
 * {@code ledger_ops.sql}. Inserts only: the journal is append-only, and the app's role has no UPDATE or DELETE on it.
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
}

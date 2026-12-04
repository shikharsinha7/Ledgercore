package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedAtCommit;
import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.LedgerFixtures.INR;
import static io.github.shikharsinha7.ledgercore.support.LedgerFixtures.insertTransaction;
import static io.github.shikharsinha7.ledgercore.support.LedgerFixtures.postLines;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.CHECK_VIOLATION;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.FOREIGN_KEY_VIOLATION;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.UNIQUE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The journal's own rules (L-INV-1, L-INV-8, L-INV-14): every transaction balances to zero per currency and has at
 * least two entries, checked at COMMIT; one entry per account per transaction; a gapless, unique sequence per account;
 * an entry's currency is its account's. Everything here runs as ledger_app, the role the service uses.
 */
@LedgerIntegrationTest
class JournalConstraintsTest {

    @Autowired
    DataSource appDataSource;

    @Autowired
    PostgreSQLContainer postgres;

    private Db app;
    private LedgerFixtures ledger;
    private UUID tenant;
    private long funding;
    private long customer;

    @BeforeEach
    void freshTenant() {
        app = Db.asApp(appDataSource);
        ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        customer = ledger.newCustomer(tenant);
    }

    @Test
    void balancedTransactionCommits() {
        UUID id = UUID.randomUUID();

        app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "DEPOSIT");
            postLines(tx, id, INR, Map.of(funding, -1_000L, customer, 1_000L));
        });

        assertThat(ledger.balance(funding)).isEqualTo(-1_000);
        assertThat(ledger.balance(customer)).isEqualTo(1_000);
        assertThat(app.jdbc().sql("SELECT SUM(amount_minor) FROM entries WHERE transaction_id = :id")
                .param("id", id).query(Long.class).single()).isZero();
    }

    @Test
    void unbalancedTransactionIsRefusedAtCommit() {
        UUID id = UUID.randomUUID();

        assertRefusedAtCommit(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, funding, INR, 1, -500);
            entry(tx, id, customer, INR, 1, 400);
        }), CHECK_VIOLATION).contains("is unbalanced in INR: sum=-100");

        assertNothingKept(id);
    }

    @Test
    void transactionWithOneEntryIsRefusedAtCommit() {
        UUID id = UUID.randomUUID();

        // It breaks both commit-time rules. The two-line rule reports it: deferred triggers run in the order their
        // rows were inserted, and the transaction row comes before its entry.
        assertRefusedAtCommit(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, funding, INR, 1, -500);
        }), CHECK_VIOLATION).contains("must have at least two entries");

        assertNothingKept(id);
    }

    @Test
    void transactionWithNoEntriesIsRefusedAtCommit() {
        UUID id = UUID.randomUUID();

        // The zero-sum rule never runs here (it fires per inserted entry), so only the two-line rule catches it.
        assertRefusedAtCommit(() -> app.transaction(tx -> insertTransaction(tx, id, tenant, "TRANSFER")),
                CHECK_VIOLATION).contains("must have at least two entries");

        assertNothingKept(id);
    }

    @Test
    void zeroAmountEntryIsRefused() {
        UUID id = UUID.randomUUID();

        assertRefusedByStatement(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, funding, INR, 1, 0);
        }), CHECK_VIOLATION).contains("entries_amount_minor_check");
    }

    @Test
    void secondEntryForTheSameAccountInOneTransactionIsRefused() {
        UUID id = UUID.randomUUID();

        // +1 and -1 on one account would "balance", but it's a no-op that would still use up two sequence numbers.
        assertRefusedByStatement(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, customer, INR, 1, -1);
            entry(tx, id, customer, INR, 2, 1);
        }), UNIQUE_VIOLATION).contains("entries_one_per_account");
    }

    @Test
    void reusedAccountSequenceNumberIsRefused() {
        ledger.deposit(tenant, funding, customer, 1_000); // the customer's entry #1
        UUID id = UUID.randomUUID();

        // A posting that skipped the account lock could read the same version and reuse its number.
        assertRefusedByStatement(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, customer, INR, 1, -5);
        }), UNIQUE_VIOLATION).contains("entries_account_seq_uq");
    }

    @Test
    void entryInAnotherCurrencyThanItsAccountIsRefused() {
        UUID id = UUID.randomUUID();

        // The customer's account is INR. The composite key (account_id, currency) has no row (customer, USD).
        assertRefusedByStatement(() -> app.transaction(tx -> {
            insertTransaction(tx, id, tenant, "TRANSFER");
            entry(tx, id, customer, "USD", 1, -5);
        }), FOREIGN_KEY_VIOLATION).contains("entries_account_fk");
    }

    /** Writes one entry exactly as given, with no balance update: for building transactions the schema must refuse. */
    private static void entry(JdbcClient tx, UUID transactionId, long account, String currency, long seq, long amount) {
        tx.sql("""
                        INSERT INTO entries (transaction_id, account_id, currency, account_seq, amount_minor, balance_after_minor)
                        VALUES (:tx, :account, :currency, :seq, :amount, :amount)
                        """)
                .param("tx", transactionId).param("account", account).param("currency", currency)
                .param("seq", seq).param("amount", amount)
                .update();
    }

    private void assertNothingKept(UUID transactionId) {
        assertThat(app.jdbc().sql("SELECT count(*) FROM transactions WHERE id = :id")
                .param("id", transactionId).query(Long.class).single()).isZero();
    }
}

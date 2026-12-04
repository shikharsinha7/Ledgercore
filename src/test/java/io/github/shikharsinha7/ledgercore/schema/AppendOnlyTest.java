package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.INTEGRITY_CONSTRAINT_VIOLATION;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * L-INV-7, first lock: the append-only triggers refuse every change to the journal, even for the owner, who isn't
 * stopped by privileges. (The second lock, privileges, is in {@link LedgerAppRoleTest}.)
 *
 * <p>Each attempt runs in a transaction that is always rolled back. If a trigger were missing, the statement would
 * succeed, the test would fail, and the rollback would still put the journal back.
 */
@LedgerIntegrationTest
class AppendOnlyTest {

    @Autowired
    PostgreSQLContainer postgres;

    private Db owner;
    private UUID deposit;

    @BeforeEach
    void journalWithOneTransaction() {
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        // Row-level triggers only fire for rows the statement touches, so each statement targets this deposit.
        deposit = ledger.deposit(tenant, ledger.newFunding(tenant), ledger.newCustomer(tenant), 1_000);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            UPDATE entries SET amount_minor = amount_minor WHERE transaction_id = :tx  | UPDATE on entries is not allowed
            DELETE FROM entries WHERE transaction_id = :tx                             | DELETE on entries is not allowed
            UPDATE transactions SET description = 'edited' WHERE id = :tx              | UPDATE on transactions is not allowed
            DELETE FROM transactions WHERE id = :tx                                    | DELETE on transactions is not allowed
            """)
    void rowChangesToTheJournalAreRefused(String statement, String expectedMessage) {
        assertRefusedByStatement(() -> owner.rolledBack(tx -> tx.sql(statement).param("tx", deposit).update()),
                INTEGRITY_CONSTRAINT_VIOLATION).contains(expectedMessage);
    }

    // TRUNCATE skips row-level triggers, so each table has a separate statement-level trigger for it.
    // A plain "TRUNCATE transactions" never reaches that trigger: PostgreSQL refuses it first, because entries has a
    // foreign key to transactions. CASCADE gets past that check, so it's the case the trigger must stop.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            TRUNCATE entries               | TRUNCATE on entries is not allowed
            TRUNCATE transactions CASCADE  | TRUNCATE on transactions is not allowed
            """)
    void truncatingTheJournalIsRefused(String statement, String expectedMessage) {
        assertRefusedByStatement(() -> owner.rolledBack(tx -> tx.sql(statement).update()),
                INTEGRITY_CONSTRAINT_VIOLATION).contains(expectedMessage);
    }
}

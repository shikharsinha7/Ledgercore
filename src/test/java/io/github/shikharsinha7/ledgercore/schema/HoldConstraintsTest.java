package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.CHECK_VIOLATION;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A hold's row can't be half-updated: a captured hold records how much was captured (never more than the hold), a
 * resolved hold records when, and a hold reserves a positive amount. Runs as ledger_app, always rolled back.
 */
@LedgerIntegrationTest
class HoldConstraintsTest {

    @Autowired
    DataSource appDataSource;

    @Autowired
    PostgreSQLContainer postgres;

    private Db app;
    private UUID tenant;
    private long customer;
    private UUID hold;

    @BeforeEach
    void activeHoldOf300() {
        app = Db.asApp(appDataSource);
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        customer = ledger.newCustomer(tenant);
        ledger.deposit(tenant, ledger.newFunding(tenant), customer, 1_000);
        hold = ledger.authorizeHold(tenant, customer, 300);
    }

    @Test
    void captureCannotExceedTheHold() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        UPDATE holds SET status = 'CAPTURED', captured_minor = 301, resolved_at = now() WHERE id = :id
                        """).param("id", hold).update()),
                CHECK_VIOLATION).contains("holds_check");
    }

    @Test
    void capturedHoldMustRecordTheAmount() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        UPDATE holds SET status = 'CAPTURED', resolved_at = now() WHERE id = :id
                        """).param("id", hold).update()),
                CHECK_VIOLATION).contains("holds_captured_consistent");
    }

    @Test
    void resolvedHoldMustRecordWhen() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        UPDATE holds SET status = 'VOIDED' WHERE id = :id
                        """).param("id", hold).update()),
                CHECK_VIOLATION).contains("holds_resolved_consistent");
    }

    @Test
    void holdAmountMustBePositive() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        INSERT INTO holds (id, tenant_id, account_id, currency, amount_minor, expires_at)
                        VALUES (gen_random_uuid(), :tenant, :account, 'INR', 0, now() + interval '1 hour')
                        """).param("tenant", tenant).param("account", customer).update()),
                CHECK_VIOLATION).contains("holds_amount_minor_check");
    }
}

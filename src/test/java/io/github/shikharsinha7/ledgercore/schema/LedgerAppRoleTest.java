package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.INSUFFICIENT_PRIVILEGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * L-INV-7, second lock: what ledger_app, the role the service connects as, may and may not do. The grants come from
 * the API: every table the service writes, it may write; the journal only gains rows; nothing is ever deleted.
 */
@LedgerIntegrationTest
class LedgerAppRoleTest {

    @Autowired
    DataSource appDataSource;

    @Autowired
    PostgreSQLContainer postgres;

    private Db app;
    private Db owner;
    private UUID tenant;
    private long customer;
    private UUID deposit;

    @BeforeEach
    void journalWithOneTransaction() {
        app = Db.asApp(appDataSource);
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        tenant = ledger.newTenant();
        customer = ledger.newCustomer(tenant);
        deposit = ledger.deposit(tenant, ledger.newFunding(tenant), customer, 1_000);
    }

    @Test
    void appCanDoEverythingTheServiceNeeds() {
        // Posting to the journal as ledger_app is covered by JournalConstraintsTest.balancedTransactionCommits.
        assertThatCode(() -> app.rolledBack(tx -> {
            tx.sql("SELECT count(*) FROM entries").query(Long.class).single();
            tx.sql("UPDATE accounts SET balance_minor = balance_minor WHERE id = :id").param("id", customer).update();
            tx.sql("""
                            INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash)
                            VALUES (:tenant, 'key-1', 'POST /v1/transfers', '\\x00')
                            """).param("tenant", tenant).update();
            tx.sql("UPDATE idempotency_records SET response_status = 201 WHERE tenant_id = :tenant")
                    .param("tenant", tenant).update();
            tx.sql("""
                            INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                            VALUES (:tenant, 'transaction', :tx, 'transaction.posted', '{}')
                            """).param("tenant", tenant).param("tx", deposit.toString()).update();
            tx.sql("""
                            INSERT INTO webhook_endpoints (id, tenant_id, url, secret)
                            VALUES (gen_random_uuid(), :tenant, 'https://example.com/hook', 's')
                            """).param("tenant", tenant).update();
            tx.sql("INSERT INTO processed_events (consumer, event_id) VALUES ('webhooks', gen_random_uuid())").update();
            long run = tx.sql("INSERT INTO reconciliation_runs DEFAULT VALUES RETURNING id").query(Long.class).single();
            tx.sql("UPDATE reconciliation_runs SET status = 'CLEAN', finished_at = now() WHERE id = :id")
                    .param("id", run).update();
            tx.sql("SELECT count(*) FROM api_keys").query(Long.class).single();
        })).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            UPDATE entries SET amount_minor = amount_minor                     | permission denied for table entries
            DELETE FROM entries                                                | permission denied for table entries
            TRUNCATE entries                                                   | permission denied for table entries
            UPDATE transactions SET description = 'edited'                     | permission denied for table transactions
            DELETE FROM transactions                                           | permission denied for table transactions
            DELETE FROM accounts                                               | permission denied for table accounts
            UPDATE webhook_endpoints SET active = false                        | permission denied for table webhook_endpoints
            INSERT INTO tenants (name) VALUES ('sneaky')                       | permission denied for table tenants
            UPDATE api_keys SET revoked_at = now()                             | permission denied for table api_keys
            ALTER TABLE entries DISABLE TRIGGER entries_append_only            | must be owner of table entries
            DROP TABLE entries                                                 | must be owner of table entries
            CREATE TABLE sneaky (id int)                                       | permission denied for schema public
            """)
    void appIsRefused(String statement, String expectedMessage) {
        // Rolled back: if a privilege were wrongly granted, the test fails and the damage is undone.
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql(statement).update()), INSUFFICIENT_PRIVILEGE)
                .contains(expectedMessage);
    }

    @Test
    void journalStaysProtectedWithTheAppendOnlyTriggerSwitchedOff() {
        // Only the owner can switch a trigger off, and the change is committed, so nothing else may run meanwhile.
        // JUnit runs these tests one at a time, and the finally block always switches it back on.
        owner.jdbc().sql("ALTER TABLE entries DISABLE TRIGGER entries_append_only").update();
        try {
            assertRefusedByStatement(() -> app.rolledBack(tx -> tx
                            .sql("UPDATE entries SET amount_minor = amount_minor WHERE transaction_id = :tx")
                            .param("tx", deposit).update()),
                    INSUFFICIENT_PRIVILEGE).contains("permission denied for table entries");
        } finally {
            owner.jdbc().sql("ALTER TABLE entries ENABLE TRIGGER entries_append_only").update();
        }

        assertThat(owner.jdbc().sql("SELECT tgenabled::text FROM pg_trigger WHERE tgname = 'entries_append_only'")
                .query(String.class).single()).isEqualTo("O");
    }
}

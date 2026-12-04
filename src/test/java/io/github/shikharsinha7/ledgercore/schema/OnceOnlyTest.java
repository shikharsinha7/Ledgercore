package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.CHECK_VIOLATION;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.UNIQUE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Things that may happen at most once, enforced by unique constraints in the journal itself, so they hold even if
 * every status check in the code above had a bug: a hold is captured once (L-INV-10), a transaction is reversed once
 * (L-INV-13), and a transaction has one "posted" event (L-INV-11). Second attempts run as ledger_app, rolled back.
 */
@LedgerIntegrationTest
class OnceOnlyTest {

    @Autowired
    DataSource appDataSource;

    @Autowired
    PostgreSQLContainer postgres;

    private Db app;
    private LedgerFixtures ledger;
    private UUID tenant;
    private long customer;
    private long merchant;

    @BeforeEach
    void customerWithAThousand() {
        app = Db.asApp(appDataSource);
        ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        customer = ledger.newCustomer(tenant);
        merchant = ledger.newCustomer(tenant);
        ledger.deposit(tenant, ledger.newFunding(tenant), customer, 1_000);
    }

    @Test
    void holdIsCapturedAtMostOnce() {
        UUID hold = ledger.authorizeHold(tenant, customer, 300);
        ledger.captureHold(tenant, hold, merchant);

        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        INSERT INTO transactions (id, tenant_id, kind, hold_id)
                        VALUES (gen_random_uuid(), :tenant, 'HOLD_CAPTURE', :hold)
                        """).param("tenant", tenant).param("hold", hold).update()),
                UNIQUE_VIOLATION).contains("transactions_hold_id_key");
    }

    @Test
    void transactionIsReversedAtMostOnce() {
        UUID payment = ledger.transfer(tenant, customer, merchant, 300);
        ledger.reverse(tenant, payment);
        assertThat(ledger.balance(customer)).isEqualTo(1_000);
        assertThat(ledger.balance(merchant)).isZero();

        // The statement the service uses: a second reversal gets no row back, and no error. That matters because an
        // error would abort the transaction, and the service couldn't store its "already reversed" answer.
        app.rolledBack(tx -> {
            Optional<UUID> second = tx.sql("""
                            INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id)
                            VALUES (gen_random_uuid(), :tenant, 'REVERSAL', :original)
                            ON CONFLICT (reverses_transaction_id) DO NOTHING RETURNING id
                            """)
                    .param("tenant", tenant).param("original", payment)
                    .query(UUID.class).optional();
            assertThat(second).as("second reversal").isEmpty();
        });

        // The constraint underneath it: a plain insert is refused outright.
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id)
                        VALUES (gen_random_uuid(), :tenant, 'REVERSAL', :original)
                        """).param("tenant", tenant).param("original", payment).update()),
                UNIQUE_VIOLATION).contains("transactions_reverses_transaction_id_key");

        assertThat(app.jdbc().sql("SELECT count(*) FROM transactions WHERE reverses_transaction_id = :id")
                .param("id", payment).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void reversalAndOnlyAReversalPointsAtAnOriginal() {
        UUID payment = ledger.transfer(tenant, customer, merchant, 300);

        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        INSERT INTO transactions (id, tenant_id, kind) VALUES (gen_random_uuid(), :tenant, 'REVERSAL')
                        """).param("tenant", tenant).update()),
                CHECK_VIOLATION).contains("reversal_has_target");

        assertRefusedByStatement(() -> app.rolledBack(tx -> tx.sql("""
                        INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id)
                        VALUES (gen_random_uuid(), :tenant, 'TRANSFER', :original)
                        """).param("tenant", tenant).param("original", payment).update()),
                CHECK_VIOLATION).contains("reversal_has_target");
    }

    @Test
    void transactionHasAtMostOnePostedEvent() {
        UUID payment = ledger.transfer(tenant, customer, merchant, 300);

        assertRefusedByStatement(() -> app.rolledBack(tx -> {
            for (int i = 0; i < 2; i++) {
                tx.sql("""
                                INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                                VALUES (:tenant, 'transaction', :tx, 'transaction.posted', '{}')
                                """)
                        .param("tenant", tenant).param("tx", payment.toString()).update();
            }
        }), UNIQUE_VIOLATION).contains("outbox_one_posted_event_per_tx");
    }
}

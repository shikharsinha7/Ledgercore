package io.github.shikharsinha7.ledgercore.schema;

import static io.github.shikharsinha7.ledgercore.support.DbAssertions.assertRefusedByStatement;
import static io.github.shikharsinha7.ledgercore.support.SqlStates.CHECK_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * L-INV-4: a customer account can never have negative available money (balance minus held), and the database refuses
 * it even if the service's own funds check had a bug. System accounts are exempt. Runs as ledger_app, in transactions
 * that are always rolled back, so the accounts keep their real balances.
 */
@LedgerIntegrationTest
class AccountConstraintsTest {

    @Autowired
    DataSource appDataSource;

    @Autowired
    PostgreSQLContainer postgres;

    private Db app;
    private UUID tenant;
    private long funding;
    private long customer;

    @BeforeEach
    void customerWithAThousand() {
        app = Db.asApp(appDataSource);
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        customer = ledger.newCustomer(tenant);
        ledger.deposit(tenant, funding, customer, 1_000);
    }

    @Test
    void customerCannotGoBelowZero() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> changeBalance(tx, customer, -1_001)), CHECK_VIOLATION)
                .contains("accounts_no_overdraft");
    }

    @Test
    void customerCanSpendExactlyWhatIsAvailable() {
        // The boundary: balance - held = 0 is allowed. Without this, a CHECK that refused everything would pass.
        assertThatCode(() -> app.rolledBack(tx -> changeBalance(tx, customer, -1_000))).doesNotThrowAnyException();
    }

    @Test
    void heldMoneyCannotBeSpent() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> {
            setHeld(tx, customer, 600);           // available is now 400
            changeBalance(tx, customer, -500);    // more than available, less than the balance
        }), CHECK_VIOLATION).contains("accounts_no_overdraft");
    }

    @Test
    void holdsCannotReserveMoreThanTheBalance() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> setHeld(tx, customer, 1_001)), CHECK_VIOLATION)
                .contains("accounts_no_overdraft");
    }

    @Test
    void heldAmountCannotBeNegative() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> setHeld(tx, customer, -1)), CHECK_VIOLATION)
                .contains("accounts_held_minor_check");
    }

    @Test
    void systemAccountMayGoNegative() {
        assertThat(app.jdbc().sql("SELECT balance_minor FROM accounts WHERE id = :id")
                .param("id", funding).query(Long.class).single()).isEqualTo(-1_000);

        assertThatCode(() -> app.rolledBack(tx -> changeBalance(tx, funding, -5_000))).doesNotThrowAnyException();
    }

    @Test
    void currencyMustBeThreeCapitalLetters() {
        assertRefusedByStatement(() -> app.rolledBack(tx -> tx
                        .sql("INSERT INTO accounts (tenant_id, currency) VALUES (:tenant, 'inr')")
                        .param("tenant", tenant).update()),
                CHECK_VIOLATION).contains("accounts_currency_check");
    }

    private static void changeBalance(JdbcClient tx, long account, long delta) {
        tx.sql("UPDATE accounts SET balance_minor = balance_minor + :delta WHERE id = :id")
                .param("delta", delta).param("id", account).update();
    }

    private static void setHeld(JdbcClient tx, long account, long held) {
        tx.sql("UPDATE accounts SET held_minor = :held WHERE id = :id")
                .param("held", held).param("id", account).update();
    }
}

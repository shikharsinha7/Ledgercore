package io.github.shikharsinha7.ledgercore.invariants;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A check that has never fired proves nothing, so each one is shown catching the damage it exists for. The damage is
 * done as the owner inside a transaction that is always rolled back, with the checks run in that same transaction:
 * they see it, and nothing is left behind. Because the transaction never commits, the deferred zero-sum trigger never
 * runs, which is what lets an unbalanced transaction exist long enough to be checked.
 */
@LedgerIntegrationTest
class InvariantCheckerTest {

    @Autowired
    PostgreSQLContainer postgres;

    private Db owner;
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;
    private UUID aliceToBob;

    /** Alice and Bob get 1,000 each, then Alice sends Bob 100. Every posting is complete, with its event. */
    @BeforeEach
    void aSmallConsistentLedger() {
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        owner.transaction(tx -> {
            post(tx, "DEPOSIT", null, Map.of(funding, -1_000L, alice, 1_000L));
            post(tx, "DEPOSIT", null, Map.of(funding, -1_000L, bob, 1_000L));
        });
        aliceToBob = owner.transactionReturning(tx -> post(tx, "TRANSFER", null, Map.of(alice, -100L, bob, 100L)));
    }

    @Test
    void aConsistentLedgerPassesEveryCheck() {
        assertThat(new InvariantChecker(owner).check(tenant)).isEmpty();
    }

    @Test
    void theChecksRunInOneReadOnlyRepeatableReadSnapshot() {
        List<String> settings = owner.readOnlySnapshot(jdbc -> List.of(
                jdbc.sql("SHOW transaction_isolation").query(String.class).single(),
                jdbc.sql("SHOW transaction_read_only").query(String.class).single()));

        assertThat(settings).containsExactly("repeatable read", "on");
    }

    @Test
    void anUnbalancedTransactionIsReported() {
        owner.rolledBack(tx -> {
            UUID oneSided = post(tx, "TRANSFER", null, Map.of(alice, 5L));

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-1: transaction " + oneSided + " has 1 entries summing to 5 INR",
                    "L-INV-2: the journal sums to 5 INR, not 0");
        });
    }

    @Test
    void aBalanceThatDiffersFromItsJournalIsReported() {
        owner.rolledBack(tx -> {
            tx.sql("UPDATE accounts SET balance_minor = balance_minor + 1 WHERE id = :id").param("id", alice).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-3: balance differs from journal, account " + alice + ": stored 901, journal 900");
        });
    }

    @Test
    void anOverdrawnCustomerIsReported() {
        owner.rolledBack(tx -> {
            // The CHECK would refuse this, so it goes for the length of this transaction; the rollback restores it.
            tx.sql("ALTER TABLE accounts DROP CONSTRAINT accounts_no_overdraft").update();
            post(tx, "TRANSFER", null, Map.of(alice, -1_500L, funding, 1_500L));

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-4: account " + alice + " is overdrawn: balance -600, held 0");
        });
    }

    @Test
    void aKeyThatPostedTwiceIsReported() {
        owner.rolledBack(tx -> {
            post(tx, "TRANSFER", InvariantChecker.KEY_TAG + "k-17", Map.of(alice, -10L, bob, 10L));
            post(tx, "TRANSFER", InvariantChecker.KEY_TAG + "k-17", Map.of(alice, -10L, bob, 10L));

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly("L-INV-5: k-17 posted 2 transactions");
        });
    }

    @Test
    void aVersionThatSkippedAheadIsReported() {
        owner.rolledBack(tx -> {
            tx.sql("UPDATE accounts SET version = version + 1 WHERE id = :id").param("id", bob).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly("L-INV-8: sequence gap or version "
                    + "mismatch, account " + bob + ": version 3, entries 2, distinct seq 2, max seq 2");
        });
    }

    @Test
    void aBrokenBalanceAfterChainIsReported() {
        owner.rolledBack(tx -> {
            UUID transfer = UUID.randomUUID();
            LedgerFixtures.insertTransaction(tx, transfer, tenant, "TRANSFER");
            // Both balances change correctly, but Bob's entry records 7 more than his balance became.
            entry(tx, transfer, alice, -50, 0);
            entry(tx, transfer, bob, 50, 7);
            event(tx, transfer);

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-8: balance_after chain broken, account " + bob + " at seq 3");
        });
    }

    @Test
    void heldMoneyWithoutAnActiveHoldIsReported() {
        owner.rolledBack(tx -> {
            tx.sql("UPDATE accounts SET held_minor = 100 WHERE id = :id").param("id", alice).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-9: held differs from active holds, account " + alice + ": held 100, active holds 0");
        });
    }

    /** A "reversal" that gives back 60 of a 100 transfer: the pair leaves 40 on each account. */
    @Test
    void aReversalThatDoesNotExactlyNegateItsOriginalIsReported() {
        owner.rolledBack(tx -> {
            UUID reversal = UUID.randomUUID();
            tx.sql("""
                    INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id)
                    VALUES (:id, :tenant, 'REVERSAL', :original)
                    """).param("id", reversal).param("tenant", tenant).param("original", aliceToBob).update();
            LedgerFixtures.postLines(tx, reversal, "INR", Map.of(alice, 60L, bob, -60L));
            tx.sql("""
                    INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                    VALUES (:tenant, 'transaction', :id, 'transaction.posted', '{}')
                    """).param("tenant", tenant).param("id", reversal.toString()).update();

            String pair = "L-INV-13: reversal " + reversal + " and its original " + aliceToBob;
            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    pair + " leave -40 on account " + alice, pair + " leave 40 on account " + bob);
        });
    }

    /**
     * A capture transaction for a hold still marked ACTIVE: a second capture of the same hold would look like this to
     * the hold's row. And a hold marked CAPTURED for more than its account was actually debited.
     */
    @Test
    void aHoldChargedWithoutBeingMarkedOrMarkedWithoutBeingChargedIsReported() {
        owner.rolledBack(tx -> {
            UUID hold = UUID.randomUUID();
            tx.sql("UPDATE accounts SET held_minor = 100 WHERE id = :id").param("id", alice).update();
            tx.sql("""
                    INSERT INTO holds (id, tenant_id, account_id, currency, amount_minor, expires_at)
                    VALUES (:id, :tenant, :account, 'INR', 100, clock_timestamp() + interval '1 hour')
                    """).param("id", hold).param("tenant", tenant).param("account", alice).update();
            UUID capture = UUID.randomUUID();
            tx.sql("INSERT INTO transactions (id, tenant_id, kind, hold_id) VALUES (:id, :tenant, 'HOLD_CAPTURE', :hold)")
                    .param("id", capture).param("tenant", tenant).param("hold", hold).update();
            LedgerFixtures.postLines(tx, capture, "INR", Map.of(alice, -60L, bob, 60L));
            tx.sql("""
                    INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                    VALUES (:tenant, 'transaction', :id, 'transaction.posted', '{}')
                    """).param("tenant", tenant).param("id", capture.toString()).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-10: hold " + hold + " is ACTIVE with 1 capture transactions",
                    "L-INV-10: hold " + hold + " records nothing captured, but its account was debited 60");
        });
    }

    @Test
    void aTransactionWithoutItsEventIsReported() {
        owner.rolledBack(tx -> {
            tx.sql("DELETE FROM outbox_events WHERE aggregate_id = :id").param("id", aliceToBob.toString()).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).containsExactly(
                    "L-INV-11: transaction " + aliceToBob + " has 0 transaction.posted events");
        });
    }

    @Test
    void anotherTenantsDamageIsNotReportedHere() {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID otherTenant = ledger.newTenant();
        long carol = ledger.newCustomer(otherTenant);

        owner.rolledBack(tx -> {
            tx.sql("UPDATE accounts SET balance_minor = 5, held_minor = 3 WHERE id = :id").param("id", carol).update();

            assertThat(InvariantChecker.checkWith(tx, tenant)).isEmpty();
            assertThat(InvariantChecker.checkWith(tx, otherTenant)).hasSize(2);   // L-INV-3 and L-INV-9
        });
    }

    /** A posting the way the service writes one: header, entries (lowest account first), and its event. */
    private UUID post(JdbcClient tx, String kind, String description, Map<Long, Long> amountByAccount) {
        UUID id = UUID.randomUUID();
        LedgerFixtures.insertTransaction(tx, id, tenant, kind, description);
        LedgerFixtures.postLines(tx, id, LedgerFixtures.INR, amountByAccount);
        event(tx, id);
        return id;
    }

    /** Changes the balance correctly, then records an entry whose balance_after is off by {@code recordedError}. */
    private static void entry(JdbcClient tx, UUID transaction, long account, long amount, long recordedError) {
        record Changed(long balanceMinor, long version) {}
        Changed changed = tx.sql("""
                        UPDATE accounts SET balance_minor = balance_minor + :amount, version = version + 1
                        WHERE id = :id RETURNING balance_minor, version
                        """)
                .param("amount", amount).param("id", account).query(Changed.class).single();
        tx.sql("""
                        INSERT INTO entries (transaction_id, account_id, currency, account_seq, amount_minor,
                                             balance_after_minor)
                        VALUES (:tx, :account, 'INR', :seq, :amount, :after)
                        """)
                .param("tx", transaction).param("account", account).param("seq", changed.version())
                .param("amount", amount).param("after", changed.balanceMinor() + recordedError)
                .update();
    }

    private void event(JdbcClient tx, UUID transaction) {
        tx.sql("""
                        INSERT INTO outbox_events (tenant_id, aggregate_type, aggregate_id, event_type, payload)
                        VALUES (:tenant, 'transaction', :id, 'transaction.posted', '{}'::jsonb)
                        """)
                .param("tenant", tenant).param("id", transaction.toString())
                .update();
    }
}

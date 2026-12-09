package io.github.shikharsinha7.ledgercore.reconcile;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.reconcile.ReconciliationRepository.Run;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.Meters;
import io.github.shikharsinha7.ledgercore.support.OwnDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * The reconciliation job against a database of its own. Reconciliation checks the whole ledger, every tenant, and the
 * shared test database holds other tests' deliberate damage (the naive strategy's drift, the mutants' missing
 * events), so "this ledger is CLEAN" could never be asserted there. Here only this class writes, and each test starts
 * from an empty ledger.
 *
 * <p>The job runs as {@code ledger_app}, as in production, so a missing grant would fail here. Clean data comes from
 * the real posting code (a PESSIMISTIC {@link TransferService}); the damage is done by hand as the owner, sometimes
 * with the journal's triggers off ({@code session_replication_role = replica}), which only a throwaway database allows.
 */
class ReconciliationJobTest {

    static OwnDatabase db;

    private Db owner;
    private LedgerFixtures ledger;
    private TransferService transfers;
    private ReconciliationJob job;
    private LedgerMetrics metrics;
    private ReconciliationRepository runs;
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;

    @BeforeAll
    static void startAndMigrate() {
        db = OwnDatabase.start();
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    /**
     * Alice: +1,000 (seq 1), −300 (seq 2), +100 (seq 3), balance 800, version 3. Bob: +300, −100, balance 200.
     */
    @BeforeEach
    void anEmptyLedgerThenAFewTransfers() {
        db.empty();
        owner = db.owner();
        JdbcClient jdbc = JdbcClient.create(db.app());
        transfers = db.transfers();
        runs = new ReconciliationRepository(jdbc);
        metrics = LedgerMetrics.unregistered();
        job = new ReconciliationJob(new Transactions(new DataSourceTransactionManager(db.app())), jdbc, runs, metrics);

        ledger = new LedgerFixtures(owner);
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        post(funding, alice, 1_000);
        post(alice, bob, 300);
        post(bob, alice, 100);
    }

    @Test
    void aConsistentLedgerIsClean() {
        ledger.authorizeHold(tenant, alice, 200);

        Run run = runs.find(job.run()).orElseThrow();

        assertThat(run.status()).isEqualTo("CLEAN");
        assertThat(run.accountsChecked()).isEqualTo(3);
        assertThat(run.exceptionsFound()).isZero();
        assertThat(run.finishedAt()).isNotNull();
    }

    /** The plan's acceptance test: a balance corrupted by hand is found, with its account and both values. */
    @Test
    void aBalanceChangedByHandIsReportedWithItsAccountAndBothValues() {
        owner.jdbc().sql("UPDATE accounts SET balance_minor = balance_minor + 7 WHERE id = :id").param("id", bob)
                .update();

        long runId = job.run();

        assertThat(runs.find(runId).orElseThrow().status()).isEqualTo("DRIFT_FOUND");
        assertThat(runs.findings(runId, null, 100)).containsExactly(new Finding("BALANCE_MISMATCH", bob, null, 207L,
                200L, "balance_minor differs from the sum of the account's entries"));
    }

    @Test
    void heldMoneyWithoutAHoldIsReported() {
        owner.jdbc().sql("UPDATE accounts SET held_minor = 50 WHERE id = :id").param("id", alice).update();

        assertThat(kindsFound()).containsExactly("HELD_MISMATCH " + alice + ": stored 50, derived 0");
    }

    @Test
    void aVersionBumpedWithoutAnEntryIsReported() {
        owner.jdbc().sql("UPDATE accounts SET version = version + 1 WHERE id = :id").param("id", alice).update();

        assertThat(kindsFound()).containsExactly("VERSION_MISMATCH " + alice + ": stored 4, derived 3");
    }

    /** Alice's last entry renumbered from 3 to 4: three entries, highest number 4, and her version still says 3. */
    @Test
    void aGapInTheSequenceIsReported() {
        withJournalTriggersOff("UPDATE entries SET account_seq = 4 WHERE account_id = " + alice + " AND account_seq = 3");

        assertThat(kindsFound()).containsExactly(
                "SEQUENCE_GAP " + alice + ": stored 4, derived 3",
                "VERSION_MISMATCH " + alice + ": stored 3, derived 4");
    }

    @Test
    void aBrokenBalanceAfterChainIsReported() {
        withJournalTriggersOff("UPDATE entries SET balance_after_minor = 1 WHERE account_id = " + alice
                + " AND account_seq = 3");

        assertThat(kindsFound()).containsExactly("CHAIN_BREAK " + alice + ": stored 1, derived 800");
    }

    @Test
    void aTransactionWithoutItsEventIsReported() {
        UUID transfer = post(alice, bob, 50);
        owner.jdbc().sql("DELETE FROM outbox_events WHERE aggregate_id = :id").param("id", transfer.toString()).update();

        long runId = job.run();

        assertThat(runs.findings(runId, null, 100)).extracting(Finding::kind, Finding::transactionId)
                .containsExactly(tuple("MISSING_OUTBOX_EVENT", transfer));
        // a finding that names no account: the drift-accounts gauge can't see it, the findings gauge can
        assertThat(gauge("ledger.reconciliation.findings")).isEqualTo(1);
        assertThat(gauge("ledger.reconciliation.drift.accounts")).isZero();
    }

    /** One entry's amount changed: the journal no longer sums to zero, and Alice's balance and chain disagree with it. */
    @Test
    void aJournalThatDoesNotSumToZeroIsReported() {
        withJournalTriggersOff("UPDATE entries SET amount_minor = amount_minor + 1 WHERE account_id = " + alice
                + " AND account_seq = 3");

        assertThat(kindsFound()).containsExactly(
                "JOURNAL_UNBALANCED null: stored 1, derived 0",
                "BALANCE_MISMATCH " + alice + ": stored 800, derived 801",
                "CHAIN_BREAK " + alice + ": stored 800, derived 801");
        // three findings, one account: two of them are Alice's, and the global sum names none
        assertThat(gauge("ledger.reconciliation.findings")).isEqualTo(3);
        assertThat(gauge("ledger.reconciliation.drift.accounts")).isEqualTo(1);
    }

    /** A check that can't run ends the run FAILED, not CLEAN: no answer is not the same as a good answer. */
    @Test
    void aRunThatCannotFinishIsMarkedFailed() {
        owner.jdbc().sql("REVOKE SELECT ON holds FROM ledger_app").update();
        try {
            Run run = runs.find(job.run()).orElseThrow();

            assertThat(run.status()).isEqualTo("FAILED");
        } finally {
            owner.jdbc().sql("GRANT SELECT ON holds TO ledger_app").update();
        }
    }

    /** The gauges describe the last run that checked something: set by drift, kept through a FAILED run, reset by CLEAN. */
    @Test
    void theGaugesDescribeTheLastFinishedRun() {
        owner.jdbc().sql("UPDATE accounts SET balance_minor = balance_minor + 7 WHERE id = :id").param("id", bob)
                .update();
        job.run();
        assertThat(gauge("ledger.reconciliation.findings")).isEqualTo(1);
        assertThat(gauge("ledger.reconciliation.drift.accounts")).isEqualTo(1);

        owner.jdbc().sql("REVOKE SELECT ON holds FROM ledger_app").update();
        try {
            job.run();
        } finally {
            owner.jdbc().sql("GRANT SELECT ON holds TO ledger_app").update();
        }
        assertThat(gauge("ledger.reconciliation.drift.accounts")).as("a FAILED run checked nothing").isEqualTo(1);

        owner.jdbc().sql("UPDATE accounts SET balance_minor = balance_minor - 7 WHERE id = :id").param("id", bob)
                .update();
        job.run();
        assertThat(gauge("ledger.reconciliation.findings")).isZero();
        assertThat(gauge("ledger.reconciliation.drift.accounts")).isZero();
        assertThat(Meters.count(metrics.registry(), "ledger.reconciliation.runs", "status", "DRIFT_FOUND")).isEqualTo(1);
        assertThat(Meters.count(metrics.registry(), "ledger.reconciliation.runs", "status", "FAILED")).isEqualTo(1);
        assertThat(Meters.count(metrics.registry(), "ledger.reconciliation.runs", "status", "CLEAN")).isEqualTo(1);
    }

    @Test
    void aRunStartedInTheBackgroundFinishesOnItsOwn() throws InterruptedException {
        long runId = job.start();

        Instant giveUp = Instant.now().plus(Duration.ofSeconds(10));
        while (runs.find(runId).orElseThrow().status().equals("RUNNING") && Instant.now().isBefore(giveUp)) {
            Thread.sleep(20);
        }
        assertThat(runs.find(runId).orElseThrow().status()).isEqualTo("CLEAN");
    }

    /**
     * Why the checks share one snapshot (DECISIONS L-D-11), shown on PostgreSQL itself. Read Alice's balance, let a
     * transfer commit, then sum her entries: at READ COMMITTED the two reads see different moments and disagree (fake
     * drift); in one REPEATABLE READ snapshot they agree. The job's checks are each one statement, so each is
     * consistent on its own; the snapshot keeps them consistent with each other, and keeps any future check that
     * reads in two steps (an incremental one, say) from reporting drift that isn't there.
     */
    @Test
    void twoReadsDisagreeAcrossACommitUnlessTheyShareASnapshot() {
        assertThat(balanceThenJournalAcrossATransfer("READ COMMITTED")).as("READ COMMITTED: fake drift")
                .containsExactly(800L, 750L);
        assertThat(balanceThenJournalAcrossATransfer("REPEATABLE READ READ ONLY")).as("one snapshot: they agree")
                .containsExactly(750L, 750L);
    }

    private List<Long> balanceThenJournalAcrossATransfer(String isolation) {
        return owner.rolledBackAt(isolation, tx -> {
            long balance = tx.sql("SELECT balance_minor FROM accounts WHERE id = :id").param("id", alice)
                    .query(Long.class).single();
            post(alice, bob, 50);   // commits on another connection, between the two reads
            long journal = tx.sql("SELECT SUM(amount_minor) FROM entries WHERE account_id = :id").param("id", alice)
                    .query(Long.class).single();
            return List.of(balance, journal);
        });
    }

    /** Every finding of a fresh run, as "KIND account: stored s, derived d". */
    private List<String> kindsFound() {
        long runId = job.run();
        assertThat(runs.find(runId).orElseThrow().status()).isEqualTo("DRIFT_FOUND");
        return runs.findings(runId, null, 100).stream()
                .map(f -> f.kind() + " " + f.accountId() + ": stored " + f.storedValue() + ", derived " + f.derivedValue())
                .toList();
    }

    private double gauge(String name) {
        return Meters.gauge(metrics.registry(), name);
    }

    private void withJournalTriggersOff(String sql) {
        owner.transaction(tx -> {
            tx.sql("SET LOCAL session_replication_role = replica").update();
            tx.sql(sql).update();
        });
    }

    private UUID post(long from, long to, long amount) {
        return ((Posted) transfers.transfer(transfer(tenant, from, to, amount))).transactionId();
    }
}

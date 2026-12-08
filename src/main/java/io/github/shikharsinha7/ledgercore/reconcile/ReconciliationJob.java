package io.github.shikharsinha7.ledgercore.reconcile;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Proves the cached numbers agree with the journal, and reports where they don't. It never fixes anything: drift means
 * something unexplained happened, and correcting the balance would erase the evidence. A person looks, and any
 * correction goes through the journal as a new transaction.
 *
 * <p>A run:
 * <ol>
 *   <li>records itself as RUNNING, committed, so it can be looked up while it works;</li>
 *   <li>runs every check ({@link ReconciliationChecks}) in one {@code REPEATABLE READ READ ONLY} transaction, so they
 *       all describe the same moment however many postings commit meanwhile, and can't write anything;</li>
 *   <li>stores the findings and ends the run CLEAN or DRIFT_FOUND, in a second transaction. If anything fails, the run
 *       ends FAILED instead.</li>
 * </ol>
 * Runs started through the API go to one background thread, one after another.
 */
@Service
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final Transactions transactions;
    private final JdbcClient jdbc;
    private final ReconciliationRepository runs;
    private final ExecutorService background = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("reconciliation").daemon().factory());

    public ReconciliationJob(Transactions transactions, JdbcClient jdbc, ReconciliationRepository runs) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.runs = runs;
    }

    /** Starts a run in the background and returns its id at once (the API answers 202 with it). */
    public long start() {
        long runId = runs.start();
        background.submit(() -> complete(runId));
        return runId;
    }

    /** A whole run, here and now. Returns its id. */
    public long run() {
        long runId = runs.start();
        complete(runId);
        return runId;
    }

    private void complete(long runId) {
        try {
            Snapshot snapshot = check();
            transactions.readCommitted().executeWithoutResult(transaction -> {
                runs.addFindings(runId, snapshot.findings());
                runs.finish(runId, snapshot.findings().isEmpty() ? "CLEAN" : "DRIFT_FOUND", snapshot.accountsChecked(),
                        snapshot.findings().size());
            });
            if (!snapshot.findings().isEmpty()) {
                log.warn("reconciliation run {} found {} problem(s) over {} accounts", runId,
                        snapshot.findings().size(), snapshot.accountsChecked());
            }
        } catch (RuntimeException failure) {
            log.error("reconciliation run {} failed", runId, failure);
            runs.finish(runId, "FAILED", 0, 0);
        }
    }

    /** Every check, in one read-only snapshot. */
    private Snapshot check() {
        return transactions.readCommitted().execute(transaction -> {
            // first statement of the transaction: from here on every read sees the same moment, and nothing writes
            jdbc.sql("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY").update();
            long accounts = jdbc.sql("SELECT count(*) FROM accounts").query(Long.class).single();
            return new Snapshot(accounts, ReconciliationChecks.all(jdbc));
        });
    }

    private record Snapshot(long accountsChecked, List<Finding> findings) {
    }
}

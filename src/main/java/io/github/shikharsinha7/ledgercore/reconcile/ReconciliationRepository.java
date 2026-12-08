package io.github.shikharsinha7.ledgercore.reconcile;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code reconciliation_runs} and {@code reconciliation_exceptions}. The app's role may insert both, and update a run
 * when it ends; it can't change or delete a finding.
 */
@Repository
public class ReconciliationRepository {

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A new run, RUNNING. Committed on its own, so the run can be looked up while it works. */
    public long start() {
        return jdbc.sql("INSERT INTO reconciliation_runs DEFAULT VALUES RETURNING id").query(Long.class).single();
    }

    /**
     * All of a run's findings in one statement: one array per column, {@code unnest} turns them back into rows. A run
     * over a badly broken ledger can find thousands; one round trip each would make it slow for no reason.
     */
    public void addFindings(long runId, List<Finding> findings) {
        if (findings.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        INSERT INTO reconciliation_exceptions
                          (run_id, kind, account_id, transaction_id, stored_value, derived_value, detail)
                        SELECT :run_id, f.kind, f.account_id, f.transaction_id, f.stored, f.derived, f.detail
                        FROM unnest(CAST(:kinds AS text[]), CAST(:accounts AS bigint[]), CAST(:transactions AS uuid[]),
                                    CAST(:stored AS bigint[]), CAST(:derived AS bigint[]), CAST(:details AS text[]))
                             AS f(kind, account_id, transaction_id, stored, derived, detail)
                        """)
                .param("run_id", runId)
                .param("kinds", findings.stream().map(Finding::kind).toArray(String[]::new))
                .param("accounts", findings.stream().map(Finding::accountId).toArray(Long[]::new))
                .param("transactions", findings.stream().map(Finding::transactionId).toArray(UUID[]::new))
                .param("stored", findings.stream().map(Finding::storedValue).toArray(Long[]::new))
                .param("derived", findings.stream().map(Finding::derivedValue).toArray(Long[]::new))
                .param("details", findings.stream().map(Finding::detail).toArray(String[]::new))
                .update();
    }

    /** Ends a run: CLEAN or DRIFT_FOUND with its counts, or FAILED. */
    public void finish(long runId, String status, long accountsChecked, long exceptionsFound) {
        jdbc.sql("""
                        UPDATE reconciliation_runs
                        SET status = :status, finished_at = clock_timestamp(), accounts_checked = :checked,
                            exceptions_found = :found
                        WHERE id = :id
                        """)
                .param("status", status)
                .param("checked", accountsChecked)
                .param("found", exceptionsFound)
                .param("id", runId)
                .update();
    }

    public Optional<Run> find(long runId) {
        return jdbc.sql("""
                        SELECT id, status, started_at, finished_at, accounts_checked, exceptions_found
                        FROM reconciliation_runs WHERE id = :id
                        """)
                .param("id", runId)
                .query((rs, row) -> new Run(rs.getLong("id"), rs.getString("status"),
                        rs.getObject("started_at", OffsetDateTime.class).toInstant().toString(),
                        Optional.ofNullable(rs.getObject("finished_at", OffsetDateTime.class))
                                .map(t -> t.toInstant().toString()).orElse(null),
                        rs.getLong("accounts_checked"), rs.getLong("exceptions_found")))
                .optional();
    }

    /** A run's findings, in the order they were recorded; only those about {@code accountId} when it's given. */
    public List<Finding> findings(long runId, Long accountId, int limit) {
        return jdbc.sql("""
                        SELECT kind, account_id, transaction_id, stored_value, derived_value, detail
                        FROM reconciliation_exceptions
                        WHERE run_id = :run_id AND (CAST(:account_id AS bigint) IS NULL OR account_id = :account_id)
                        ORDER BY id LIMIT :limit
                        """)
                .param("run_id", runId)
                .param("account_id", accountId)
                .param("limit", limit)
                .query((rs, row) -> new Finding(rs.getString("kind"), (Long) rs.getObject("account_id"),
                        rs.getObject("transaction_id", UUID.class), (Long) rs.getObject("stored_value"),
                        (Long) rs.getObject("derived_value"), rs.getString("detail")))
                .list();
    }

    /** @param finishedAt null while RUNNING */
    public record Run(long id, String status, String startedAt, String finishedAt, long accountsChecked,
                      long exceptionsFound) {
    }
}

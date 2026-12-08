package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.RECONCILIATION_RUN_NOT_FOUND;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.reconcile.Finding;
import io.github.shikharsinha7.ledgercore.reconcile.ReconciliationJob;
import io.github.shikharsinha7.ledgercore.reconcile.ReconciliationRepository;
import io.github.shikharsinha7.ledgercore.reconcile.ReconciliationRepository.Run;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reconciliation, for operators ({@link AdminTokenInterceptor} guards it): start a run, then read its result.
 * A run covers every tenant, so it isn't under {@code /v1}.
 */
@RestController
public class AdminController {

    /** At most this many findings in one answer; {@code exceptions_found} always has the full count. */
    static final int MAX_FINDINGS_SHOWN = 1_000;

    private final ReconciliationJob job;
    private final ReconciliationRepository runs;

    public AdminController(ReconciliationJob job, ReconciliationRepository runs) {
        this.job = job;
        this.runs = runs;
    }

    /** 202: the run has started in the background. Its result is at the {@code Location}. */
    @PostMapping("/admin/reconcile")
    public ResponseEntity<RunView> reconcile() {
        long runId = job.start();
        return ResponseEntity.accepted().location(URI.create("/admin/reconciliation-runs/" + runId))
                .body(RunView.of(runs.find(runId).orElseThrow(), null));
    }

    /** {@code account_id} narrows the findings to one account. */
    @GetMapping("/admin/reconciliation-runs/{id}")
    public RunView run(@PathVariable long id, @RequestParam(name = "account_id", required = false) Long accountId) {
        Run run = runs.find(id).orElseThrow(() -> new ApiException(RECONCILIATION_RUN_NOT_FOUND,
                "reconciliation run " + id + " was not found"));
        return RunView.of(run, runs.findings(id, accountId, MAX_FINDINGS_SHOWN));
    }

    /** @param exceptions null in the answer to POST, which comes before any finding exists */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunView(
            @JsonProperty("run_id") long runId,
            @JsonProperty("status") String status,
            @JsonProperty("started_at") String startedAt,
            @JsonProperty("finished_at") String finishedAt,
            @JsonProperty("accounts_checked") long accountsChecked,
            @JsonProperty("exceptions_found") long exceptionsFound,
            @JsonProperty("exceptions") List<FindingView> exceptions) {

        static RunView of(Run run, List<Finding> findings) {
            return new RunView(run.id(), run.status(), run.startedAt(), run.finishedAt(), run.accountsChecked(),
                    run.exceptionsFound(), findings == null ? null : findings.stream().map(FindingView::of).toList());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FindingView(
            @JsonProperty("kind") String kind,
            @JsonProperty("account_id") Long accountId,
            @JsonProperty("transaction_id") UUID transactionId,
            @JsonProperty("stored_value") Long storedValue,
            @JsonProperty("derived_value") Long derivedValue,
            @JsonProperty("detail") String detail) {

        static FindingView of(Finding f) {
            return new FindingView(f.kind(), f.accountId(), f.transactionId(), f.storedValue(), f.derivedValue(),
                    f.detail());
        }
    }
}

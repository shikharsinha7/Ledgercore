package io.github.shikharsinha7.ledgercore.config;

import io.github.shikharsinha7.ledgercore.posting.RequestKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Every metric LedgerCore defines, in one place. The code calls a method here when something worth counting happens;
 * nothing else in the code knows a metric's name.
 *
 * <p>Micrometer names use dots. The Prometheus registry turns {@code ledger.requests} into
 * {@code ledger_requests_total} (a counter gets {@code _total}), and a gauge with a unit gets it at the end
 * ({@code ledger_outbox_oldest_age_seconds}).
 * The Prometheus names are the ones in the comments below, in {@code docs/failure-modes.md} and on the dashboard.
 *
 * <p>Spring Boot adds its own meters on top: {@code http_server_requests_seconds} (latency per endpoint and status,
 * with the histogram buckets set in application.yml), {@code hikaricp_connections_*} (the pool), and the JVM's.
 *
 * <p><b>Counters that must stay at 0 exist from startup, at 0.</b> Micrometer creates a counter with given labels the
 * first time it's incremented. A series that is born at 1 has no earlier sample, so Prometheus's {@code increase()} and
 * {@code rate()} see no increase, and an alert on "deadlocks went up" would miss the first deadlock. So the
 * constructor registers each alert counter, for every label value it can take, before anything happens.
 */
@Component
public class LedgerMetrics {

    /** Where a lock wait passed {@code lock_timeout}: on the idempotency key (a duplicate in flight) or later. */
    public enum LockStage { KEY, ACCOUNT }

    /** How a webhook attempt ended: delivered; failed and scheduled again; failed for the last time. */
    public enum AttemptResult { DELIVERED, FAILED, DEAD }

    /** Requests that run at READ COMMITTED with row locks: no serialization failures, no optimistic conflicts. */
    private static final Set<RequestKind> TRANSFER_ONLY = EnumSet.of(RequestKind.TRANSFER);

    private final MeterRegistry registry;
    private final AtomicLong findings = new AtomicLong();
    private final AtomicLong driftAccounts = new AtomicLong();

    public LedgerMetrics(MeterRegistry registry) {
        this.registry = registry;

        for (RequestKind request : RequestKind.values()) {
            deadlocks(request);
            retriesExhausted(request);
        }
        for (RequestKind request : TRANSFER_ONLY) {
            serializationFailures(request);
            optimisticConflicts(request);
        }
        for (LockStage stage : LockStage.values()) {
            lockTimeouts(stage);
        }
        checkViolations();
        holdsExpired();
        eventsConsumed(true);
        eventsConsumed(false);
        for (AttemptResult result : AttemptResult.values()) {
            webhookAttempts(result);
        }
        for (String status : new String[] {"CLEAN", "DRIFT_FOUND", "FAILED"}) {
            reconciliationRuns(status);
        }

        // the last finished reconciliation run: everything it found, and how many accounts that touches
        Gauge.builder("ledger.reconciliation.findings", findings, AtomicLong::get)
                .description("Findings of the last finished reconciliation run; alert if above 0")
                .register(registry);
        Gauge.builder("ledger.reconciliation.drift.accounts", driftAccounts, AtomicLong::get)
                .description("Accounts with a finding in the last finished reconciliation run")
                .register(registry);
    }

    /** Metrics nobody scrapes, for code built outside Spring (tests). A test can still read them: {@link #registry}. */
    public static LedgerMetrics unregistered() {
        return new LedgerMetrics(new SimpleMeterRegistry());
    }

    public MeterRegistry registry() {
        return registry;
    }

    // ---- money-moving requests (RetryLoop) ----

    /**
     * {@code ledger_requests_total{request, outcome}}: how each transfer, hold or reversal request ended. The outcome
     * is the API's code where there is one ({@code INSUFFICIENT_FUNDS}, {@code TRY_AGAIN}, ...), otherwise
     * {@code POSTED}, {@code SUCCEEDED} or {@code REPLAYED}.
     */
    public void requestEnded(RequestKind request, String outcome) {
        Counter.builder("ledger.requests")
                .description("Money-moving requests, by how they ended")
                .tag("request", request.label()).tag("outcome", outcome)
                .register(registry).increment();
    }

    /** {@code ledger_serialization_failures_total{request}}: SQLSTATE 40001, under the SERIALIZABLE strategy. */
    public void serializationFailure(RequestKind request) {
        serializationFailures(request).increment();
    }

    /** {@code ledger_deadlocks_total{request}}: SQLSTATE 40P01. Must stay 0: a deadlock means a broken lock order. */
    public void deadlock(RequestKind request) {
        deadlocks(request).increment();
    }

    /** {@code ledger_optimistic_conflicts_total{request}}: an OPTIMISTIC write found the account changed. */
    public void optimisticConflict(RequestKind request) {
        optimisticConflicts(request).increment();
    }

    /** {@code ledger_lock_timeout_total{stage}}: SQLSTATE 55P03, on the key claim or on a row after it. */
    public void lockTimeout(LockStage stage) {
        lockTimeouts(stage).increment();
    }

    /** {@code ledger_retry_exhausted_total{request}}: retryable failures kept coming until attempts or time ran out. */
    public void retryExhausted(RequestKind request) {
        retriesExhausted(request).increment();
    }

    /**
     * {@code ledger_check_violation_total}: a CHECK constraint refused a write (SQLSTATE 23514). Must stay 0: the
     * database caught a rule the code should have enforced first. The canary.
     */
    public void checkViolation() {
        checkViolations().increment();
    }

    // ---- holds, events, webhooks, reconciliation ----

    /** {@code ledger_holds_expired_total}: holds the expiry sweeper expired. */
    public void holdExpired() {
        holdsExpired().increment();
    }

    /**
     * {@code ledger_events_consumed_total{result}}: events the webhook consumer handled, {@code new} or
     * {@code duplicate} (already in {@code processed_events}: a copy from an at-least-once resend).
     */
    public void eventsConsumed(int fresh, int duplicates) {
        eventsConsumed(true).increment(fresh);
        eventsConsumed(false).increment(duplicates);
    }

    /** {@code ledger_webhook_attempts_total{result}}: webhook attempts, by how each was recorded. */
    public void webhookAttempt(AttemptResult result) {
        webhookAttempts(result).increment();
    }

    /**
     * {@code ledger_reconciliation_runs_total{status}} for the run; {@code ledger_reconciliation_findings} set to what
     * it found, and {@code ledger_reconciliation_drift_accounts} to how many accounts that names (both 0 for a CLEAN
     * run). Some findings name no account (the global sum, a missing event), which is why the alert watches the
     * findings and not only the accounts. A FAILED run checked nothing, so it leaves both gauges as they were.
     */
    public void reconciliationFinished(String status, long findingsFound, long accountsWithFindings) {
        reconciliationRuns(status).increment();
        if (!status.equals("FAILED")) {
            findings.set(findingsFound);
            driftAccounts.set(accountsWithFindings);
        }
    }

    /**
     * {@code ledger_outbox_unpublished} and {@code ledger_outbox_oldest_age_seconds}. The values are read when
     * Prometheus scrapes, from the database, so they are never stale; a scrape that can't reach the database shows no
     * value (NaN) rather than an old one.
     */
    public void watchOutbox(Supplier<Number> unpublished, Supplier<Number> oldestAgeSeconds) {
        Gauge.builder("ledger.outbox.unpublished", unpublished)
                .description("Outbox events not yet published")
                .register(registry);
        Gauge.builder("ledger.outbox.oldest.age", oldestAgeSeconds)
                .description("Age of the oldest unpublished outbox event, 0 when there is none; alert if above 60 s")
                .baseUnit("seconds")
                .register(registry);
    }

    // ---- the counters themselves (register() returns the existing one when the name and labels match) ----

    private Counter serializationFailures(RequestKind request) {
        return Counter.builder("ledger.serialization.failures").tag("request", request.label())
                .description("Serialization failures (40001), each retried until the request gives up")
                .register(registry);
    }

    private Counter deadlocks(RequestKind request) {
        return Counter.builder("ledger.deadlocks").tag("request", request.label())
                .description("Deadlocks (40P01); must stay 0").register(registry);
    }

    private Counter optimisticConflicts(RequestKind request) {
        return Counter.builder("ledger.optimistic.conflicts").tag("request", request.label())
                .description("OPTIMISTIC writes that found the account changed, each retried until the request "
                        + "gives up")
                .register(registry);
    }

    private Counter lockTimeouts(LockStage stage) {
        return Counter.builder("ledger.lock.timeout").tag("stage", stage.name().toLowerCase(Locale.ROOT))
                .description("Lock waits past lock_timeout (55P03): key = a duplicate in flight, account = a row "
                        + "after it")
                .register(registry);
    }

    private Counter retriesExhausted(RequestKind request) {
        return Counter.builder("ledger.retry.exhausted").tag("request", request.label())
                .description("Requests that kept failing for retryable reasons until attempts or time ran out (503)")
                .register(registry);
    }

    private Counter checkViolations() {
        return Counter.builder("ledger.check.violation")
                .description("CHECK constraint violations (23514); must stay 0").register(registry);
    }

    private Counter holdsExpired() {
        return Counter.builder("ledger.holds.expired").description("Holds the expiry sweeper expired")
                .register(registry);
    }

    private Counter eventsConsumed(boolean firstTime) {
        return Counter.builder("ledger.events.consumed").tag("result", firstTime ? "new" : "duplicate")
                .description("Events the webhook consumer read; duplicates are copies it had already handled")
                .register(registry);
    }

    private Counter webhookAttempts(AttemptResult result) {
        return Counter.builder("ledger.webhook.attempts").tag("result", result.name().toLowerCase(Locale.ROOT))
                .description("Webhook delivery attempts: delivered, failed (tried again later), dead (the last "
                        + "failure)")
                .register(registry);
    }

    private Counter reconciliationRuns(String status) {
        return Counter.builder("ledger.reconciliation.runs").tag("status", status)
                .description("Reconciliation runs, by how they ended").register(registry);
    }
}

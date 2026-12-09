package io.github.shikharsinha7.ledgercore.posting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.support.Meters;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;

/**
 * What the retry loop counts: each failed attempt by its reason, and each request by how it ended. Attempts here are
 * scripted (throw this, then return that), so no database is needed; the integration tests show the same counts come
 * from real PostgreSQL errors (MetricsTest).
 */
class RetryLoopMetricsTest {

    private final LedgerMetrics metrics = LedgerMetrics.unregistered();
    private final MeterRegistry registry = metrics.registry();
    /** No waiting between attempts, and the usual 8 attempts within 3 s. */
    private final RetryLoop loop = new RetryLoop(new RetryPolicy(8, Duration.ofSeconds(3), Duration.ZERO, Duration.ZERO),
            metrics);

    @Test
    void eachRetryableFailureIsCountedByItsReasonAndTheRequestByItsOutcome() {
        PostingResult result = loop.run(RequestKind.TRANSFER, script(sqlState("40001"), sqlState("40P01"),
                sqlState("55P03"), new OptimisticConflictException(1), posted()));

        assertThat(result).isInstanceOf(Posted.class);
        assertThat(count("ledger.serialization.failures", "request", "transfer")).isEqualTo(1);
        assertThat(count("ledger.deadlocks", "request", "transfer")).isEqualTo(1);
        assertThat(count("ledger.lock.timeout", "stage", "account")).isEqualTo(1);
        assertThat(count("ledger.optimistic.conflicts", "request", "transfer")).isEqualTo(1);
        assertThat(outcome("transfer", "POSTED")).isEqualTo(1);
        assertThat(count("ledger.retry.exhausted", "request", "transfer")).isZero();
    }

    @Test
    void retriesThatRunOutAreCountedAsExhaustedAndTheRequestAsTryAgain() {
        List<Object> deadlocks = Collections.nCopies(8, sqlState("40P01"));

        loop.run(RequestKind.HOLD_CAPTURE, script(deadlocks.toArray()));

        assertThat(count("ledger.deadlocks", "request", "hold_capture")).isEqualTo(8);
        assertThat(count("ledger.retry.exhausted", "request", "hold_capture")).isEqualTo(1);
        assertThat(outcome("hold_capture", "TRY_AGAIN")).isEqualTo(1);
    }

    /** A connection failure is a 503 too, but nothing was retried, so nothing ran out. */
    @Test
    void tryAgainWithoutRetriesIsNotCountedAsExhausted() {
        loop.run(RequestKind.TRANSFER, script(sqlState("08006")));

        assertThat(outcome("transfer", "TRY_AGAIN")).isEqualTo(1);
        assertThat(count("ledger.retry.exhausted", "request", "transfer")).isZero();
    }

    /** L-F-4: the key claim's lock timeout is a duplicate in flight, a different stage from an account's. */
    @Test
    void aDuplicateInFlightIsAKeyStageLockTimeoutAndRequestInProgress() {
        loop.run(RequestKind.TRANSFER, script(new KeyInFlightException(new SQLException("timeout", "55P03"))));

        assertThat(count("ledger.lock.timeout", "stage", "key")).isEqualTo(1);
        assertThat(count("ledger.lock.timeout", "stage", "account")).isZero();
        assertThat(outcome("transfer", "REQUEST_IN_PROGRESS")).isEqualTo(1);
    }

    /** L-F-12: the canary. Not retried, counted, and the request ends as the 500 it becomes. */
    @Test
    void aCheckViolationIsCountedOnceAndTheRequestEndsAsInternal() {
        RuntimeException check = sqlState("23514");

        assertThatThrownBy(() -> loop.run(RequestKind.TRANSFER, script(check, posted()))).isSameAs(check);

        assertThat(count("ledger.check.violation")).isEqualTo(1);
        assertThat(outcome("transfer", "INTERNAL")).isEqualTo(1);
        assertThat(outcome("transfer", "POSTED")).isZero();
    }

    /** L-F-1, L-F-3, and a stored refusal: the outcome label is the API's code where there is one. */
    @Test
    void theOutcomeIsTheAnswersCode() {
        loop.run(RequestKind.REVERSAL, script(new Replayed(201, "{}")));
        loop.run(RequestKind.REVERSAL, script(new KeyReused()));
        loop.run(RequestKind.REVERSAL, script(new Rejected(ErrorCode.ALREADY_REVERSED, "{}")));
        loop.run(RequestKind.HOLD_VOID, script(new Succeeded(200, UUID.randomUUID(), "{}")));

        assertThat(outcome("reversal", "REPLAYED")).isEqualTo(1);
        assertThat(outcome("reversal", "IDEMPOTENCY_KEY_REUSED")).isEqualTo(1);
        assertThat(outcome("reversal", "ALREADY_REVERSED")).isEqualTo(1);
        assertThat(outcome("hold_void", "SUCCEEDED")).isEqualTo(1);
    }

    /**
     * The alert counters exist at 0 before anything happens. A series born at 1 has no earlier sample, and
     * Prometheus's increase() would miss that first deadlock.
     */
    @Test
    void theCountersThatMustStayZeroExistFromTheStart() {
        LedgerMetrics fresh = LedgerMetrics.unregistered();

        for (RequestKind request : RequestKind.values()) {
            assertThat(fresh.registry().find("ledger.deadlocks").tag("request", request.label()).counter())
                    .as("deadlocks for " + request).isNotNull();
        }
        assertThat(fresh.registry().find("ledger.check.violation").counter()).isNotNull();
        assertThat(fresh.registry().find("ledger.lock.timeout").tag("stage", "key").counter()).isNotNull();
        assertThat(fresh.registry().find("ledger.lock.timeout").tag("stage", "account").counter()).isNotNull();
        assertThat(fresh.registry().find("ledger.webhook.attempts").tag("result", "dead").counter()).isNotNull();
        assertThat(fresh.registry().find("ledger.events.consumed").tag("result", "duplicate").counter()).isNotNull();
    }

    private double count(String name, String... tags) {
        return Meters.count(registry, name, tags);
    }

    private double outcome(String request, String outcome) {
        return count("ledger.requests", "request", request, "outcome", outcome);
    }

    private static Posted posted() {
        return new Posted(UUID.randomUUID(), "{}");
    }

    /** A Spring exception carrying this SQLSTATE, the way JdbcClient reports a PostgreSQL error. */
    private static RuntimeException sqlState(String code) {
        SQLException cause = new SQLException("from PostgreSQL", code);
        return code.startsWith("23") ? new DataIntegrityViolationException("wrapped", cause)
                : new TransientDataAccessResourceException("wrapped", cause);
    }

    /** Attempts that follow the script: an exception is thrown, a result is returned. */
    private static Supplier<PostingResult> script(Object... steps) {
        Deque<Object> remaining = new ArrayDeque<>(List.of(steps));
        return () -> {
            Object step = remaining.removeFirst();
            if (step instanceof RuntimeException failure) {
                throw failure;
            }
            return (PostingResult) step;
        };
    }
}

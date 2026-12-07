package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.posting.RetryPolicy.Decision.FAIL;
import static io.github.shikharsinha7.ledgercore.posting.RetryPolicy.Decision.RETRY;
import static io.github.shikharsinha7.ledgercore.posting.RetryPolicy.Decision.TRY_AGAIN_LATER;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.CannotCreateTransactionException;

/** Which failures are retried, when retrying stops, and how long the waits are. No database needed. */
class RetryPolicyTest {

    private final RetryPolicy policy = new RetryPolicy();

    @ParameterizedTest(name = "SQLSTATE {0} -> {1}")
    @CsvSource({
            "40001, RETRY",            // serialization failure
            "40P01, RETRY",            // deadlock
            "55P03, RETRY",            // lock timeout after the key claim
            "57014, TRY_AGAIN_LATER",  // statement_timeout: something is badly slow; don't hold the client longer
            "08006, TRY_AGAIN_LATER",  // connection failure
            "23514, FAIL",             // CHECK violation: a bug, never retried
            "23505, FAIL",             // unique violation
            "42P01, FAIL",             // undefined table
    })
    void decisionDependsOnTheSqlState(String sqlState, RetryPolicy.Decision expected) {
        assertThat(policy.afterFailure(springWrapped(sqlState), 1, Duration.ZERO)).isEqualTo(expected);
    }

    @Test
    void noConnectionFromThePoolIsTryAgainLater() {
        // Hikari's "connection is not available" has no SQLSTATE; TransactionTemplate reports it like this.
        var poolTimeout = new CannotCreateTransactionException("Could not open JDBC Connection",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available"));

        assertThat(policy.afterFailure(poolTimeout, 1, Duration.ZERO)).isEqualTo(TRY_AGAIN_LATER);
    }

    @Test
    void anOptimisticConflictIsRetriedLikeASerializationFailure() {
        assertThat(policy.afterFailure(new OptimisticConflictException(7), 1, Duration.ZERO)).isEqualTo(RETRY);
        assertThat(policy.afterFailure(new OptimisticConflictException(7), 8, Duration.ZERO)).isEqualTo(TRY_AGAIN_LATER);
    }

    @Test
    void aBugWithoutAnySqlStateFails() {
        assertThat(policy.afterFailure(new IllegalStateException("bug"), 1, Duration.ZERO)).isEqualTo(FAIL);
    }

    @Test
    void stopsAfterEightAttempts() {
        assertThat(policy.afterFailure(springWrapped("40001"), 7, Duration.ofMillis(100))).isEqualTo(RETRY);
        assertThat(policy.afterFailure(springWrapped("40001"), 8, Duration.ofMillis(100))).isEqualTo(TRY_AGAIN_LATER);
    }

    @Test
    void startsNoNewAttemptOnceThreeSecondsHavePassed() {
        // A lock timeout costs 2 s, so the second one ends past the budget: one retry, about 4 s in total.
        assertThat(policy.afterFailure(springWrapped("55P03"), 1, Duration.ofMillis(2_010))).isEqualTo(RETRY);
        assertThat(policy.afterFailure(springWrapped("55P03"), 2, Duration.ofMillis(4_020))).isEqualTo(TRY_AGAIN_LATER);
    }

    @Test
    void backoffCeilingDoublesFromFiveMillisecondsUpToTwoHundred() {
        RandomGenerator alwaysTheMaximum = new RandomGenerator() {
            @Override
            public long nextLong() {
                throw new UnsupportedOperationException();
            }

            @Override
            public long nextLong(long bound) {
                return bound - 1;   // the largest value nextLong(bound) can return
            }
        };

        long[] ceilingsMillis = new long[9];
        for (int attempt = 1; attempt <= 9; attempt++) {
            ceilingsMillis[attempt - 1] = policy.backoff(attempt, alwaysTheMaximum).toMillis();
        }

        assertThat(ceilingsMillis).containsExactly(5, 10, 20, 40, 80, 160, 200, 200, 200);
    }

    @Test
    void backoffIsSpreadRandomlyBetweenZeroAndTheCeiling() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        List<Duration> waits = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            waits.add(policy.backoff(3, random));   // ceiling 20 ms
        }

        assertThat(waits).allSatisfy(wait -> assertThat(wait).isBetween(Duration.ZERO, Duration.ofMillis(20)));
        // Full jitter: uniform over the whole range, not the ceiling every time (which would keep colliding
        // requests in lockstep). A quarter of 1,000 uniform draws lands below 5 ms on average.
        assertThat(waits.stream().filter(wait -> wait.compareTo(Duration.ofMillis(5)) < 0).count()).isGreaterThan(150);
        assertThat(waits.stream().distinct().count()).isGreaterThan(900);
    }

    /** The way the failure reaches the service: Spring's exception, with PostgreSQL's SQLException as its cause. */
    private static RuntimeException springWrapped(String sqlState) {
        SQLException cause = new SQLException("from PostgreSQL", sqlState);
        return sqlState.startsWith("23")
                ? new DataIntegrityViolationException("wrapped", cause)
                : new TransientDataAccessResourceException("wrapped", cause);
    }
}

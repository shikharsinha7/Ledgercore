package io.github.shikharsinha7.ledgercore.invariants;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite.Report;
import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite.Settings;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.Strategy;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.Strategies;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The randomized suite: thousands of concurrent requests, with retries and client mistakes mixed in, through each real
 * strategy, under each traffic profile. Afterwards every invariant must hold, and the customer total must be exactly
 * what it was.
 *
 * <p>Each run prints its seed. A failure says how to send the same requests again ({@code -Dinvariant.seed=...});
 * the thread timing will differ, so a rare interleaving may need a few tries, or the nightly job's bigger runs.
 */
@LedgerIntegrationTest
@ParameterizedClass(name = "{0}")
@EnumSource(Strategy.class)
class InvariantSuiteTest {

    @Parameter
    Strategy strategy;

    @Autowired
    List<PostingStrategy> strategies;
    @Autowired
    TransferService setup;
    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    PostgreSQLContainer postgres;

    @Test
    void uniformTraffic() {
        assertClean(run(Profile.UNIFORM));
    }

    @Test
    void hotAccount() {
        assertClean(run(Profile.HOT));
    }

    private Report run(Profile profile) {
        InvariantSuite suite = new InvariantSuite(setup, retryPolicy, Db.asOwner(postgres));
        return suite.run(Strategies.find(strategies, strategy), profile, Settings.forProfile(profile));
    }

    private static void assertClean(Report report) {
        assertThat(report.problems()).as(report.failureMessage()).isEmpty();
        // A run that did nothing would also be clean; make sure each kind of request really happened.
        assertThat(report.counts()).as(report.summary())
                .containsKeys("POSTED", "REPLAY", "MISMATCH", "SAME_ACCOUNT");
    }
}

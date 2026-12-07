package io.github.shikharsinha7.ledgercore.mutants;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite;
import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite.Report;
import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite.Settings;
import io.github.shikharsinha7.ledgercore.invariants.Profile;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The plan's five mutants, each sent through the randomized suite. Each must fail it, and for the reason predicted in
 * {@code docs/design.md} (test plan, layer 6), not just for some reason. Where a mutant is predicted to leave the money
 * right, that is asserted too, because it is the point: some bugs are invisible to every money invariant, and only
 * a check on answers, keys, events or deadlocks sees them.
 *
 * <p>If one of these ever passes, the fix is a stronger workload or a stronger check, never "the mutant is
 * unrealistic".
 */
@LedgerIntegrationTest
class MutantSuiteTest {

    @Autowired
    Transactions transactions;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdempotencyRepository keys;
    @Autowired
    AccountRepository accounts;
    @Autowired
    JournalRepository journal;
    @Autowired
    OutboxRepository outbox;
    @Autowired
    JsonMapper json;
    @Autowired
    TransferService setup;
    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    PostgreSQLContainer postgres;

    @Test
    void naiveBreaksBalancesAndTheirChains() {
        Report report = run(new NaiveStrategy(transactions, jdbc, keys, accounts, journal, outbox, json), Profile.UNIFORM);

        assertThat(report.problems()).as(report.summary())
                .anyMatch(problem -> problem.startsWith("L-INV-3: balance differs from journal"))
                .anyMatch(problem -> problem.startsWith("L-INV-8: balance_after chain broken"));
    }

    @Test
    void noLockEndsRequestsInCheckViolationsWhenMoneyIsScarceAndNothingElseSeesIt() {
        NoLockStrategy noLock = new NoLockStrategy(transactions, jdbc, keys, accounts, journal, outbox, json);

        Report scarce = run(noLock, Profile.SCARCE);
        assertThat(scarce.problems()).as(scarce.summary()).singleElement().satisfies(problem ->
                assertThat(problem).startsWith("OUTCOME: ").contains("ended in CHECK_VIOLATION"));

        // With plenty of money the funds check is never wrong, so this mutant passes: the reason the scarce profile exists.
        Report plentiful = run(noLock, Profile.UNIFORM);
        assertThat(plentiful.problems()).as(plentiful.summary()).isEmpty();
    }

    @Test
    void unorderedLocksDeadlockThoughTheMoneyStaysRight() {
        Report report = run(new UnorderedLockStrategy(transactions, jdbc, keys, accounts, journal, outbox, json),
                Profile.HOT);

        assertThat(report.deadlocks()).as(report.summary()).isPositive();
        assertThat(report.problems()).singleElement().satisfies(problem -> assertThat(problem).startsWith("L-F-8: "));
    }

    @Test
    void noIdempotencyChargesTwiceAndNoMoneyInvariantSeesIt() {
        Report report = run(new NoIdempotencyStrategy(transactions, jdbc, accounts, journal, outbox, json),
                Profile.UNIFORM);

        assertThat(report.problems()).as(report.summary())
                .anyMatch(problem -> problem.matches("L-INV-5: k\\d+ posted \\d+ transactions"));
        assertThat(moneyProblems(report.problems())).as("conservation of money cannot see a double charge").isEmpty();
    }

    @Test
    void noOutboxLosesTheEventOfEveryTransferItPosts() {
        Report report = run(new NoOutboxStrategy(transactions, jdbc, keys, accounts, journal, json), Profile.UNIFORM);

        assertThat(report.problems()).as(report.summary())
                .allMatch(problem -> problem.startsWith("L-INV-11: "))
                .hasSize((int) report.count("POSTED"));
        assertThat(report.count("POSTED")).isPositive();
    }

    private Report run(PostingStrategy strategy, Profile profile) {
        InvariantSuite suite = new InvariantSuite(setup, retryPolicy, Db.asOwner(postgres), json);
        return suite.run(strategy, profile, Settings.forProfile(profile));
    }

    /** Problems with the money itself: balanced transactions, totals, balances, overdrafts, sequences and chains. */
    private static List<String> moneyProblems(List<String> problems) {
        return problems.stream()
                .filter(p -> p.startsWith("L-INV-1:") || p.startsWith("L-INV-2:") || p.startsWith("L-INV-3:")
                        || p.startsWith("L-INV-4:") || p.startsWith("L-INV-8:"))
                .toList();
    }
}

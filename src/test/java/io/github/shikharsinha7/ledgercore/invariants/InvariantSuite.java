package io.github.shikharsinha7.ledgercore.invariants;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;

import io.github.shikharsinha7.ledgercore.invariants.Workload.Operation;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.SqlState;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Concurrently;
import io.github.shikharsinha7.ledgercore.support.CountingStrategy;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.SqlStates;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/**
 * One run of the randomized suite: a fresh tenant with funded customers, a seeded workload sent by many threads at
 * once through the real retry loop, then every invariant checked in one snapshot.
 *
 * <p>Each request's outcome is recorded rather than allowed to escape: a database error is an outcome too
 * ({@code CHECK_VIOLATION}, or {@code ERROR} with its SQLSTATE), so a run always finishes and reports everything it saw.
 * Then the outcomes are checked as well as the ledger: a run is clean only if every request got an answer a client is
 * allowed to get, every key's answers agree ({@link Answers}), and nothing deadlocked.
 */
public final class InvariantSuite {

    /**
     * What a request may get back. The plan's list, plus {@code REQUEST_IN_PROGRESS}: a copy that waited longer than
     * the 2 s lock timeout for its original is told so (409) and retries later. Like {@code TRY_AGAIN}, it promises
     * nothing and stores nothing. Anything else, a {@code CHECK_VIOLATION} above all, is a bug.
     */
    static final Set<String> ALLOWED_OUTCOMES = Set.of("POSTED", "REPLAY", "MISMATCH", "INSUFFICIENT_FUNDS",
            "SAME_ACCOUNT", "TRY_AGAIN", "REQUEST_IN_PROGRESS");

    private final TransferService setup;
    private final RetryPolicy retryPolicy;
    private final Db owner;
    private final JsonMapper json;

    public InvariantSuite(TransferService setup, RetryPolicy retryPolicy, Db owner, JsonMapper json) {
        this.setup = setup;
        this.retryPolicy = retryPolicy;
        this.owner = owner;
        this.json = json;
    }

    /** Size and seed of a run. Each can be set with a system property, e.g. for the nightly job. */
    public record Settings(int operations, int threads, long seed) {

        public static Settings forProfile(Profile profile) {
            Long seed = Long.getLong("invariant.seed");
            return new Settings(
                    Integer.getInteger("invariant.operations", profile.operations),
                    Integer.getInteger("invariant.threads", 24),
                    seed != null ? seed : ThreadLocalRandom.current().nextLong());
        }
    }

    /** What one request got: the result, or the exception that escaped the service. */
    public record Outcome(String name, PostingResult result, RuntimeException error) {

        static Outcome of(PostingResult result) {
            String name = switch (result) {
                case Posted posted -> "POSTED";
                case Succeeded succeeded -> "SUCCEEDED";   // holds and reversals; the suite sends transfers only
                case Replayed replayed -> "REPLAY";
                case KeyReused reused -> "MISMATCH";
                case Rejected rejected -> rejected.code().name();
                case Busy busy -> "REQUEST_IN_PROGRESS";
                case TryAgain tryAgain -> "TRY_AGAIN";
            };
            return new Outcome(name, result, null);
        }

        static Outcome of(RuntimeException error) {
            String name = SqlState.is(error, SqlStates.CHECK_VIOLATION)
                    ? "CHECK_VIOLATION"
                    : "ERROR " + SqlState.of(error).orElse(error.getClass().getSimpleName());
            return new Outcome(name, null, error);
        }
    }

    public Report run(PostingStrategy strategy, Profile profile, Settings settings) {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        List<Long> customers = ledger.newCustomers(tenant, profile.customers);
        for (long customer : customers) {
            PostingResult deposit = setup.transfer(transfer(tenant, funding, customer, profile.startBalance));
            if (!(deposit instanceof Posted)) {
                throw new IllegalStateException("could not fund customer " + customer + ": " + deposit);
            }
        }
        long totalBefore = customerTotal(tenant);

        List<Operation> operations = Workload.generate(tenant, customers, profile, settings.operations(), settings.seed());
        CountingStrategy counting = new CountingStrategy(strategy);
        TransferService service = new TransferService(counting, retryPolicy);
        AtomicReferenceArray<Outcome> outcomes = new AtomicReferenceArray<>(operations.size());
        AtomicInteger next = new AtomicInteger();

        long started = System.nanoTime();
        Concurrently.run(settings.threads(), Duration.ofHours(2), thread -> {   // only a guard against a hang
            for (int i = next.getAndIncrement(); i < operations.size(); i = next.getAndIncrement()) {
                Outcome outcome;
                try {
                    outcome = Outcome.of(service.transfer(operations.get(i).command()));
                } catch (RuntimeException error) {
                    outcome = Outcome.of(error);
                }
                outcomes.set(i, outcome);
            }
            return null;
        });
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        List<Outcome> results = new ArrayList<>(operations.size());
        for (int i = 0; i < operations.size(); i++) {
            results.add(outcomes.get(i));
        }
        Report report = new Report(nameOf(strategy), profile, settings, operations, results, counts(results),
                counting.attempts.get(), counting.deadlocks.get(), counting.optimisticConflicts.get(),
                counting.serializationFailures.get(), new InvariantChecker(owner).check(tenant),
                Answers.check(operations, results, transactionsByKey(tenant), json),
                totalBefore, customerTotal(tenant), elapsed);
        System.out.println(report.summary());
        return report;
    }

    private long customerTotal(UUID tenant) {
        return owner.jdbc()
                .sql("SELECT COALESCE(SUM(balance_minor), 0) FROM accounts WHERE tenant_id = :tenant AND NOT allow_negative")
                .param("tenant", tenant).query(Long.class).single();
    }

    /** The strategy's class name: a mutant reports itself, not the strategy it was built from. */
    private static String nameOf(PostingStrategy strategy) {
        String name = strategy.getClass().getSimpleName();
        int proxy = name.indexOf("$$");
        return proxy < 0 ? name : name.substring(0, proxy);
    }

    /** How many transactions each key's description tag appears on. */
    private Map<String, Long> transactionsByKey(UUID tenant) {
        record KeyCount(String key, long transactions) {}
        return owner.jdbc()
                .sql("""
                        SELECT substr(description, length(:tag) + 1) AS key, count(*) AS transactions
                        FROM transactions WHERE tenant_id = :tenant AND starts_with(description, :tag)
                        GROUP BY description
                        """)
                .param("tenant", tenant).param("tag", InvariantChecker.KEY_TAG)
                .query(KeyCount.class).list().stream()
                .collect(Collectors.toMap(KeyCount::key, KeyCount::transactions));
    }

    private static Map<String, Long> counts(List<Outcome> outcomes) {
        return outcomes.stream().collect(Collectors.groupingBy(Outcome::name, TreeMap::new, Collectors.counting()));
    }

    /** Everything one run saw. {@link #problems()} is empty when the run is clean. */
    public record Report(String strategy, Profile profile, Settings settings, List<Operation> operations,
                  List<Outcome> outcomes, Map<String, Long> counts, int attempts, int deadlocks,
                  int optimisticConflicts, int serializationFailures, List<String> violations,
                  List<String> answerProblems, long customerTotalBefore, long customerTotalAfter, Duration elapsed) {

        /**
         * Everything wrong with the run: broken invariants, a changed customer total (L-INV-2: transfers only move
         * money around), answers a client must never get, answers that disagree within a key, and deadlocks (L-F-8:
         * the lock order should make them impossible).
         */
        public List<String> problems() {
            List<String> problems = new ArrayList<>(violations);
            if (customerTotalAfter != customerTotalBefore) {
                problems.add("L-INV-2: the customer total went from " + customerTotalBefore + " to " + customerTotalAfter);
            }
            counts.forEach((outcome, count) -> {
                if (!ALLOWED_OUTCOMES.contains(outcome)) {
                    problems.add("OUTCOME: " + count + " requests ended in " + outcome + ", first: " + firstError(outcome));
                }
            });
            problems.addAll(answerProblems);
            if (deadlocks > 0) {
                problems.add("L-F-8: " + deadlocks + " deadlocks; locking in id order should make them impossible");
            }
            return problems;
        }

        /** The first line of the message of the first request that ended in this outcome. */
        private String firstError(String outcome) {
            return outcomes.stream().filter(o -> o.name().equals(outcome) && o.error() != null).findFirst()
                    .map(o -> String.valueOf(o.error().getMessage()).lines().findFirst().orElse(""))
                    .orElse("(no exception)");
        }

        public long count(String outcome) {
            return counts.getOrDefault(outcome, 0L);
        }

        public String summary() {
            return String.format("invariant suite: %s, %s, seed %d, %d requests on %d threads in %.1f s -> %s; "
                            + "attempts %d, optimistic conflicts %d, serialization failures %d, deadlocks %d; %d problems",
                    strategy, profile, settings.seed(), settings.operations(), settings.threads(),
                    elapsed.toMillis() / 1000.0, counts, attempts, optimisticConflicts, serializationFailures,
                    deadlocks, problems().size());
        }

        /** What a failing assertion should say: how to rerun the same requests, and the first problems found. */
        public String failureMessage() {
            List<String> problems = problems();
            return String.format("%s, %s profile, seed %d: %d problems. The same requests again: -Dinvariant.seed=%d "
                            + "(the thread timing will differ). First problems:%n  %s",
                    strategy, profile, settings.seed(), problems.size(), settings.seed(),
                    String.join("\n  ", problems.subList(0, Math.min(20, problems.size()))));
        }
    }
}

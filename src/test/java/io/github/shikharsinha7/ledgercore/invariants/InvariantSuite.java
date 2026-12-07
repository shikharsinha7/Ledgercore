package io.github.shikharsinha7.ledgercore.invariants;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;

import io.github.shikharsinha7.ledgercore.invariants.Workload.Operation;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.SqlState;
import io.github.shikharsinha7.ledgercore.posting.Strategy;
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
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.Collectors;

/**
 * One run of the randomized suite: a fresh tenant with funded customers, a seeded workload sent by many threads at
 * once through the real retry loop, then every invariant checked in one snapshot.
 *
 * <p>Each request's outcome is recorded rather than allowed to escape: a database error is an outcome too
 * ({@code CHECK_VIOLATION}, or {@code ERROR} with its SQLSTATE), so a run always finishes and reports everything it saw.
 */
final class InvariantSuite {

    private final TransferService setup;
    private final RetryPolicy retryPolicy;
    private final Db owner;

    InvariantSuite(TransferService setup, RetryPolicy retryPolicy, Db owner) {
        this.setup = setup;
        this.retryPolicy = retryPolicy;
        this.owner = owner;
    }

    /** Size and seed of a run. Each can be set with a system property, e.g. for the nightly job. */
    record Settings(int operations, int threads, long seed) {

        static Settings forProfile(Profile profile) {
            Long seed = Long.getLong("invariant.seed");
            return new Settings(
                    Integer.getInteger("invariant.operations", profile.operations),
                    Integer.getInteger("invariant.threads", 24),
                    seed != null ? seed : ThreadLocalRandom.current().nextLong());
        }
    }

    /** What one request got: the result, or the exception that escaped the service. */
    record Outcome(String name, PostingResult result, RuntimeException error) {

        static Outcome of(PostingResult result) {
            String name = switch (result) {
                case Posted posted -> "POSTED";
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

    Report run(PostingStrategy strategy, Profile profile, Settings settings) {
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
        Report report = new Report(strategy.kind(), profile, settings, operations, results, counts(results),
                counting.attempts.get(), counting.deadlocks.get(), counting.optimisticConflicts.get(),
                counting.serializationFailures.get(), new InvariantChecker(owner).check(tenant),
                totalBefore, customerTotal(tenant), elapsed);
        System.out.println(report.summary());
        return report;
    }

    private long customerTotal(UUID tenant) {
        return owner.jdbc()
                .sql("SELECT COALESCE(SUM(balance_minor), 0) FROM accounts WHERE tenant_id = :tenant AND NOT allow_negative")
                .param("tenant", tenant).query(Long.class).single();
    }

    private static Map<String, Long> counts(List<Outcome> outcomes) {
        return outcomes.stream().collect(Collectors.groupingBy(Outcome::name, TreeMap::new, Collectors.counting()));
    }

    /** Everything one run saw. {@link #problems()} is empty when the run is clean. */
    record Report(Strategy strategy, Profile profile, Settings settings, List<Operation> operations,
                  List<Outcome> outcomes, Map<String, Long> counts, int attempts, int deadlocks,
                  int optimisticConflicts, int serializationFailures, List<String> violations,
                  long customerTotalBefore, long customerTotalAfter, Duration elapsed) {

        /** Every broken invariant, and a changed customer total (L-INV-2: transfers only move money around). */
        List<String> problems() {
            List<String> problems = new ArrayList<>(violations);
            if (customerTotalAfter != customerTotalBefore) {
                problems.add("L-INV-2: the customer total went from " + customerTotalBefore + " to " + customerTotalAfter);
            }
            return problems;
        }

        long count(String outcome) {
            return counts.getOrDefault(outcome, 0L);
        }

        String summary() {
            return String.format("invariant suite: %s, %s, seed %d, %d requests on %d threads in %.1f s -> %s; "
                            + "attempts %d, optimistic conflicts %d, serialization failures %d, deadlocks %d; %d problems",
                    strategy, profile, settings.seed(), settings.operations(), settings.threads(),
                    elapsed.toMillis() / 1000.0, counts, attempts, optimisticConflicts, serializationFailures,
                    deadlocks, problems().size());
        }

        /** What a failing assertion should say: how to rerun the same requests, and the first problems found. */
        String failureMessage() {
            List<String> problems = problems();
            return String.format("%s, %s profile, seed %d: %d problems. The same requests again: -Dinvariant.seed=%d "
                            + "(the thread timing will differ). First problems:%n  %s",
                    strategy, profile, settings.seed(), problems.size(), settings.seed(),
                    String.join("\n  ", problems.subList(0, Math.min(20, problems.size()))));
        }
    }
}

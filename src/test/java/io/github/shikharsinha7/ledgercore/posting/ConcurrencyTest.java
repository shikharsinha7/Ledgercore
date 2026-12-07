package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.newKey;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.support.Concurrently;
import io.github.shikharsinha7.ledgercore.support.CountingStrategy;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.Strategies;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Many requests at the same instant, aimed at the same key or the same rows (plan section 2.13, layer 4). Each test
 * releases its threads together through a barrier, then checks the outcomes request by request and the ledger as a
 * whole. A thread that throws fails the test: under contention every request must still end in a clean result.
 *
 * <p>The service here wraps the strategy in a {@link CountingStrategy}, so the tests can also say how many attempts it
 * took and whether any deadlock happened.
 *
 * <p>Runs once per strategy. They differ on a busy account: PESSIMISTIC makes transactions wait their turn, so every
 * request succeeds on its first attempt; OPTIMISTIC throws away the attempts that lose a race and retries them, and a
 * request that keeps losing gives up with TryAgain (503, nothing stored). So the exact counts are asserted for
 * PESSIMISTIC, and for every strategy the test asserts what must always hold: no deadlock, no error, every request
 * either posted or refused cleanly, and balances that match exactly what was posted.
 */
@LedgerIntegrationTest
@ParameterizedClass(name = "{0}")
@EnumSource(Strategy.class)
class ConcurrencyTest {

    @Parameter
    Strategy strategy;

    @Autowired
    List<PostingStrategy> strategies;

    @Autowired
    RetryPolicy retryPolicy;

    @Autowired
    TransferService setup;   // the app's own service, for depositing money before the test

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private CountingStrategy counting;
    private TransferService transfers;
    private UUID tenant;
    private long funding;

    @BeforeEach
    void freshTenantAndCountedService() {
        Db owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        counting = new CountingStrategy(Strategies.find(strategies, strategy));
        transfers = new TransferService(counting, retryPolicy);
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
    }

    /**
     * L-INV-5 and L-F-4: 16 copies of one request, released together, 100 times with a fresh key each round. Each
     * round exactly one posts; the other 15 wait on the key and replay its answer. 16 threads is also the size of the
     * connection pool: the waiting duplicates hold connections, and the original must still get one.
     */
    @Test
    void sixteenCopiesOfOneRequestPostOnceAndAllReplayTheSameAnswer() {
        long alice = customerWith(1_000_000);
        long bob = customerWith(0);

        for (int round = 0; round < 100; round++) {
            String key = newKey();
            List<PostingResult> results = Concurrently.run(16, thread -> transfers.transfer(transfer(tenant, key, alice, bob, 100)));

            List<Posted> posted = only(results, Posted.class);
            List<Replayed> replayed = only(results, Replayed.class);
            assertThat(posted).as("round %d: %s", round, results).hasSize(1);
            assertThat(replayed).as("round %d: %s", round, results).hasSize(15);
            for (Replayed replay : replayed) {
                assertThat(replay.status()).isEqualTo(201);
                assertThat(json.readTree(replay.body())).isEqualTo(json.readTree(posted.getFirst().body()));
            }
        }

        assertThat(ledger.balance(alice)).isEqualTo(1_000_000 - 100 * 100);
        assertThat(ledger.balance(bob)).isEqualTo(100 * 100);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
        assertThat(counting.otherErrors).hasValue(0);
    }

    /** L-INV-6 under contention: 16 different requests sharing one key. One runs; the other 15 are refused. */
    @Test
    void sixteenDifferentRequestsSharingOneKeyRunOnlyOne() {
        long alice = customerWith(1_000_000);
        long bob = customerWith(0);

        for (int round = 0; round < 100; round++) {
            String key = newKey();
            List<PostingResult> results = Concurrently.run(16,
                    thread -> transfers.transfer(transfer(tenant, key, alice, bob, 100 + thread)));

            assertThat(only(results, Posted.class)).as("round %d: %s", round, results).hasSize(1);
            assertThat(only(results, KeyReused.class)).as("round %d: %s", round, results).hasSize(15);
        }

        long postedTotal = ledger.balance(bob);
        assertThat(ledger.balance(alice)).isEqualTo(1_000_000 - postedTotal);
        assertThat(owner().jdbc().sql("SELECT count(*) FROM transactions WHERE tenant_id = :t AND kind = 'TRANSFER'")
                .param("t", tenant).query(Long.class).single()).isEqualTo(100);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * L-F-8: 8 threads, half sending A→B and half B→A, 300 transfers each. Opposite directions on the same two rows is
     * the classic deadlock; touching the rows lowest id first makes it impossible, for every strategy. PESSIMISTIC:
     * every transfer posts on its first attempt. OPTIMISTIC and SERIALIZABLE: many attempts conflict and are
     * retried, and some requests give up; the balances must still match exactly the transfers that posted.
     */
    @Test
    void transfersBothWaysBetweenTwoAccountsNeverDeadlock() {
        long a = customerWith(1_000_000);
        long b = customerWith(1_000_000);

        List<int[]> perThread = Concurrently.run(8, thread -> {
            boolean aToB = thread < 4;
            int posted = 0;
            int gaveUp = 0;
            for (int i = 0; i < 300 && counting.deadlocks.get() == 0; i++) {   // stop at the first deadlock: it has failed
                PostingResult result = transfers.transfer(transfer(tenant, aToB ? a : b, aToB ? b : a, 7));
                if (result instanceof Posted) {
                    posted++;
                } else if (result instanceof TryAgain) {
                    gaveUp++;
                } else {
                    throw new AssertionError("unexpected result " + result);
                }
            }
            return new int[] {posted, gaveUp};
        });

        assertThat(counting.deadlocks).as(counting.toString()).hasValue(0);
        assertThat(counting.otherErrors).as(counting.toString()).hasValue(0);
        assertThat(perThread).allSatisfy(t -> assertThat(t[0] + t[1]).isEqualTo(300));
        long aToB = perThread.subList(0, 4).stream().mapToLong(t -> t[0]).sum();
        long bToA = perThread.subList(4, 8).stream().mapToLong(t -> t[0]).sum();
        assertThat(ledger.balance(a)).isEqualTo(1_000_000 - 7 * aToB + 7 * bToA);
        assertThat(ledger.balance(b)).isEqualTo(1_000_000 + 7 * aToB - 7 * bToA);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
        if (strategy == Strategy.PESSIMISTIC) {
            assertThat(aToB + bToA).as("every transfer posts").isEqualTo(2_400);
            assertThat(counting.attempts).as("no retries at all: " + counting).hasValue(2_400);
        }
        System.out.printf("%s ping-pong: %d of 2400 posted; %s%n", strategy, aToB + bToA, counting);
    }

    /**
     * L-INV-4 and L-F-12: 50 debits of 100 against a balance of 1,000, all at once. Exactly 10 succeed. None ends in an
     * error: the overdraft CHECK, the backstop, never fires. PESSIMISTIC checks the funds on the locked row, so the
     * other 40 are refused with INSUFFICIENT_FUNDS. OPTIMISTIC (in the guarded update) and SERIALIZABLE (with 40001)
     * detect the race and retry; a request that keeps losing it may give up with TryAgain instead of being refused.
     */
    @Test
    void fiftyDebitsAgainstOneBalanceExactlyTenSucceed() {
        long alice = customerWith(1_000);
        long bob = customerWith(0);

        List<PostingResult> results = Concurrently.run(50, thread -> transfers.transfer(transfer(tenant, alice, bob, 100)));

        assertThat(only(results, Posted.class)).as(counting.toString()).hasSize(10);
        List<Rejected> refused = only(results, Rejected.class);
        List<TryAgain> gaveUp = only(results, TryAgain.class);
        assertThat(refused).allSatisfy(r -> assertThat(r.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS));
        assertThat(refused.size() + gaveUp.size()).isEqualTo(40);
        if (strategy == Strategy.PESSIMISTIC) {
            assertThat(refused).hasSize(40);
        }
        assertThat(counting.otherErrors).as("no CHECK violation or any other error: " + counting).hasValue(0);
        assertThat(ledger.balance(alice)).isZero();
        assertThat(ledger.balance(bob)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    private long customerWith(long balance) {
        long account = ledger.newCustomer(tenant);
        if (balance > 0) {
            assertThat(setup.transfer(transfer(tenant, funding, account, balance))).isInstanceOf(Posted.class);
        }
        return account;
    }

    private Db owner() {
        return Db.asOwner(postgres);
    }

    private static <T extends PostingResult> List<T> only(List<PostingResult> results, Class<T> type) {
        return results.stream().filter(type::isInstance).map(type::cast).toList();
    }
}

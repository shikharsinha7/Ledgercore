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
import io.github.shikharsinha7.ledgercore.support.Concurrently;
import io.github.shikharsinha7.ledgercore.support.CountingStrategy;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 */
@LedgerIntegrationTest
class ConcurrencyTest {

    @Autowired
    PessimisticStrategy pessimistic;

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
        counting = new CountingStrategy(pessimistic);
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
     * the classic deadlock; locking lowest id first makes it impossible. Expected: every transfer posts, on its first
     * attempt, with no deadlock and no retry.
     */
    @Test
    void transfersBothWaysBetweenTwoAccountsNeverDeadlock() {
        long a = customerWith(1_000_000);
        long b = customerWith(1_000_000);

        List<int[]> perThread = Concurrently.run(8, thread -> {
            boolean aToB = thread < 4;
            int posted = 0;
            for (int i = 0; i < 300 && counting.deadlocks.get() == 0; i++) {   // stop at the first deadlock: it has failed
                PostingResult result = transfers.transfer(transfer(tenant, aToB ? a : b, aToB ? b : a, 7));
                if (result instanceof Posted) {
                    posted++;
                }
            }
            return new int[] {posted};
        });

        assertThat(counting.deadlocks).as(counting.toString()).hasValue(0);
        assertThat(perThread).allSatisfy(posted -> assertThat(posted[0]).isEqualTo(300));
        assertThat(counting.attempts).as("no retries at all: " + counting).hasValue(2_400);
        assertThat(ledger.balance(a)).isEqualTo(1_000_000);   // as many transfers went each way
        assertThat(ledger.balance(b)).isEqualTo(1_000_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * L-INV-4 and L-F-12: 50 debits of 100 against a balance of 1,000, all at once. Exactly 10 succeed and 40 are
     * refused with INSUFFICIENT_FUNDS. None ends in an error: the overdraft CHECK, the backstop, never fires, because
     * the funds check runs on the locked row.
     */
    @Test
    void fiftyDebitsAgainstOneBalanceExactlyTenSucceed() {
        long alice = customerWith(1_000);
        long bob = customerWith(0);

        List<PostingResult> results = Concurrently.run(50, thread -> transfers.transfer(transfer(tenant, alice, bob, 100)));

        assertThat(only(results, Posted.class)).hasSize(10);
        List<Rejected> refused = only(results, Rejected.class);
        assertThat(refused).hasSize(40).allSatisfy(r -> assertThat(r.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS));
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

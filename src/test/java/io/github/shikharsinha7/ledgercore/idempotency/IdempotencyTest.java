package io.github.shikharsinha7.ledgercore.idempotency;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.newKey;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks.Snapshot;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.LockWaits;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.Strategy;
import io.github.shikharsinha7.ledgercore.support.Strategies;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One idempotency key, at most one effect, always the same answer (L-INV-5 and L-INV-6). Two of these tests hold a
 * lock from another connection to put a request in a precise situation: a duplicate still running, or an account
 * locked by someone else. Those take 2 and 4 seconds, because they wait out the real {@code lock_timeout}.
 *
 * <p>Runs once per strategy: every strategy claims the key the same way, and an account locked by someone else
 * stops each of them (PESSIMISTIC at its {@code FOR UPDATE}, the others at their {@code UPDATE}).
 */
@LedgerIntegrationTest
@ParameterizedClass(name = "{0}")
@EnumSource(Strategy.class)
class IdempotencyTest {

    @Parameter
    Strategy strategy;

    @Autowired
    List<PostingStrategy> strategies;

    @Autowired
    RetryPolicy retryPolicy;

    private TransferService transfers;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Db owner;
    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private UUID tenant;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        transfers = new TransferService(Strategies.find(strategies, strategy), retryPolicy);
        owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(transfers.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
    }

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    @Test
    void theAnswerIsStoredWithTheKeyInTheSameTransaction() {
        String key = newKey();
        Posted posted = (Posted) transfers.transfer(transfer(tenant, key, alice, bob, 300));

        record Row(String endpoint, byte[] requestHash, int responseStatus, String responseBody, String resourceId) {}
        Row row = owner.jdbc().sql("""
                        SELECT endpoint, request_hash, response_status, response_body::text AS response_body, resource_id
                        FROM idempotency_records WHERE tenant_id = :tenant AND idem_key = :key
                        """)
                .param("tenant", tenant).param("key", key).query(Row.class).single();

        assertThat(row.endpoint()).isEqualTo("POST /v1/transfers");
        assertThat(row.requestHash()).isEqualTo(RequestHasher.transfer(alice, bob, 300, "INR", null));
        assertThat(row.responseStatus()).isEqualTo(201);
        assertThat(json.readTree(row.responseBody())).isEqualTo(json.readTree(posted.body()));
        assertThat(row.resourceId()).isEqualTo(posted.transactionId().toString());
    }

    @Test
    void sameKeyAndSameRequestReplaysTheStoredAnswerAndMovesNothing() {
        String key = newKey();
        Posted first = (Posted) transfers.transfer(transfer(tenant, key, alice, bob, 300));
        Snapshot afterFirst = checks.snapshot(tenant);

        PostingResult again = transfers.transfer(transfer(tenant, key, alice, bob, 300));

        assertThat(again).isInstanceOf(Replayed.class);
        Replayed replayed = (Replayed) again;
        assertThat(replayed.status()).isEqualTo(201);
        assertThat(json.readTree(replayed.body())).isEqualTo(json.readTree(first.body()));
        assertThat(checks.snapshot(tenant)).isEqualTo(afterFirst);
    }

    @Test
    void aReplayIsTheStoredAnswerNotARecomputation() {
        String key = newKey();
        transfers.transfer(transfer(tenant, key, alice, bob, 300));            // Alice: 700 after it
        transfers.transfer(transfer(tenant, newKey(), alice, bob, 100));       // Alice: 600 now

        Replayed replayed = (Replayed) transfers.transfer(transfer(tenant, key, alice, bob, 300));

        JsonNode aliceLine = json.readTree(replayed.body()).get("entries").get(0);
        assertThat(aliceLine.get("account_id").asLong()).isEqualTo(alice);
        assertThat(aliceLine.get("balance_after_minor").asLong()).isEqualTo(700);
    }

    @Test
    void sameKeyWithADifferentRequestIsRefusedAndNothingRuns() {
        String key = newKey();
        transfers.transfer(transfer(tenant, key, alice, bob, 300));
        Snapshot afterFirst = checks.snapshot(tenant);

        PostingResult reused = transfers.transfer(transfer(tenant, key, alice, bob, 301));

        assertThat(reused).isInstanceOf(KeyReused.class);
        assertThat(checks.snapshot(tenant)).isEqualTo(afterFirst);
        // and the key still holds the first request's answer
        assertThat(transfers.transfer(transfer(tenant, key, alice, bob, 300))).isInstanceOf(Replayed.class);
    }

    @Test
    void keysBelongToOneTenant() {
        UUID otherTenant = ledger.newTenant();
        long theirFunding = ledger.newFunding(otherTenant);
        long theirCustomer = ledger.newCustomer(otherTenant);
        String sameKey = newKey();

        Posted ours = (Posted) transfers.transfer(transfer(tenant, sameKey, alice, bob, 300));
        Posted theirs = (Posted) transfers.transfer(transfer(otherTenant, sameKey, theirFunding, theirCustomer, 300));
        assertThat(theirs.transactionId()).isNotEqualTo(ours.transactionId());

        // a retry finds its own tenant's answer, not the other one
        Replayed replayed = (Replayed) transfers.transfer(transfer(tenant, sameKey, alice, bob, 300));
        assertThat(json.readTree(replayed.body())).isEqualTo(json.readTree(ours.body()));
    }

    /**
     * The original request has claimed the key and stored its answer, but not committed yet (another connection plays
     * it). The duplicate's claim waits; once the original commits, the duplicate replays its answer.
     */
    @Test
    void aDuplicateWaitsForTheOriginalToCommitThenReplaysIt() throws Exception {
        String key = newKey();
        byte[] hash = RequestHasher.transfer(alice, bob, 300, "INR", null);
        Snapshot before = checks.snapshot(tenant);

        try (HeldLock original = HeldLock.run(postgres, """
                INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash, response_status, response_body)
                VALUES (?, ?, 'POST /v1/transfers', ?, 201, '{"answer": "from the original"}'::jsonb)
                """, tenant, key, hash)) {
            Future<PostingResult> duplicate = executor.submit(() -> transfers.transfer(transfer(tenant, key, alice, bob, 300)));
            LockWaits.awaitAppBlockedOn(owner, "idempotency_records");

            original.commit();

            PostingResult result = duplicate.get(5, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Replayed.class);
            assertThat(json.readTree(((Replayed) result).body())).isEqualTo(json.readTree("{\"answer\": \"from the original\"}"));
        }
        assertThat(checks.snapshot(tenant)).isEqualTo(before);
    }

    /** L-F-4: the original is still running after the 2-second wait. 409, nothing stored, and the key stays usable. */
    @Test
    void aDuplicateStillRunningAfterTheWaitIsBusyAndLeavesNoTrace() {
        String key = newKey();
        byte[] hash = RequestHasher.transfer(alice, bob, 300, "INR", null);

        try (HeldLock original = HeldLock.run(postgres, """
                INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash) VALUES (?, ?, 'POST /v1/transfers', ?)
                """, tenant, key, hash)) {
            long started = System.nanoTime();
            PostingResult result = transfers.transfer(transfer(tenant, key, alice, bob, 300));
            Duration waited = Duration.ofNanos(System.nanoTime() - started);

            assertThat(result).isInstanceOf(Busy.class);
            assertThat(waited).as("one lock_timeout, no retry").isBetween(Duration.ofMillis(1_900), Duration.ofMillis(3_000));
        }
        // the original rolled back (HeldLock closed): the key was never used, so the same request runs for real
        assertThat(storedKeys(key)).isZero();
        assertThat(transfers.transfer(transfer(tenant, key, alice, bob, 300))).isInstanceOf(Posted.class);
    }

    /**
     * L-F-25: another client holds Alice's account lock. Each attempt claims the key, waits 2 s for the account and
     * fails with 55P03; the claim rolls back with it. The retry budget allows one retry, so about 4 s in all, then
     * TryAgain. Nothing is stored, and the same key works once the lock is gone.
     */
    @Test
    void anAccountLockedElsewhereIsRetriedThenTryAgainAndTheKeyStaysFree() {
        String key = newKey();
        Snapshot before = checks.snapshot(tenant);

        try (HeldLock ignored = HeldLock.onAccount(postgres, alice)) {
            long started = System.nanoTime();
            PostingResult result = transfers.transfer(transfer(tenant, key, alice, bob, 300));
            Duration waited = Duration.ofNanos(System.nanoTime() - started);

            assertThat(result).isInstanceOf(TryAgain.class);
            assertThat(waited).as("two lock waits of 2 s each").isBetween(Duration.ofMillis(3_900), Duration.ofMillis(6_000));
            assertThat(storedKeys(key)).isZero();
        }
        assertThat(checks.snapshot(tenant)).isEqualTo(before);
        assertThat(transfers.transfer(transfer(tenant, key, alice, bob, 300))).isInstanceOf(Posted.class);
    }

    private long storedKeys(String key) {
        return owner.jdbc().sql("SELECT count(*) FROM idempotency_records WHERE tenant_id = :tenant AND idem_key = :key")
                .param("tenant", tenant).param("key", key).query(Long.class).single();
    }
}

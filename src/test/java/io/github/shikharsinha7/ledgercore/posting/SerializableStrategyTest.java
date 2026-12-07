package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.newKey;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.support.CountingStrategy;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.LockWaits;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * What SERIALIZABLE does when another transaction gets in the way. PostgreSQL aborts our transaction with 40001, and
 * the retry, with a fresh snapshot, reaches the right answer. The counting wrapper shows the 40001 really happened:
 * these tests would pass trivially if nothing ever conflicted.
 */
@LedgerIntegrationTest
class SerializableStrategyTest {

    @Autowired
    SerializableStrategy serializable;
    @Autowired
    TransferService other;   // the app's own service, for setup and for "someone else" changing an account
    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    JsonMapper json;

    // what a variant of the strategy is built from
    @Autowired
    Transactions transactions;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdempotencyRepository keys;
    @Autowired
    AccountRepository accountRepository;
    @Autowired
    JournalRepository journal;
    @Autowired
    OutboxRepository outbox;

    private final ExecutorService elsewhere = Executors.newSingleThreadExecutor();
    private Db owner;
    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private UUID tenant;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(other.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
    }

    @AfterEach
    void stopExecutor() {
        elsewhere.shutdownNow();
    }

    /**
     * The reference's section 2.7.3, checked in this code. A duplicate's key claim waits for the original; when the
     * original commits, READ COMMITTED would return 0 rows, but SERIALIZABLE raises 40001 (the row appeared after
     * this transaction's snapshot). The retry, with a new snapshot, sees the key and replays.
     */
    @Test
    void aDuplicateOverlappingTheOriginalGets40001AndReplaysOnTheRetry() throws Exception {
        String key = newKey();
        byte[] hash = RequestHasher.transfer(alice, bob, 300, "INR", null);
        CountingStrategy counting = new CountingStrategy(serializable);

        try (HeldLock original = HeldLock.run(postgres, """
                INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash, response_status, response_body)
                VALUES (?, ?, 'POST /v1/transfers', ?, 201, '{"answer": "from the original"}'::jsonb)
                """, tenant, key, hash)) {
            Future<PostingResult> duplicate = elsewhere.submit(() ->
                    new TransferService(counting, retryPolicy).transfer(transfer(tenant, key, alice, bob, 300)));
            LockWaits.awaitAppBlockedOn(owner, "idempotency_records");

            original.commit();

            PostingResult result = duplicate.get(5, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Replayed.class);
            assertThat(json.readTree(((Replayed) result).body())).isEqualTo(json.readTree("{\"answer\": \"from the original\"}"));
        }
        assertThat(counting.serializationFailures).as(counting.toString()).hasValue(1);
        assertThat(counting.attempts).hasValue(2);
    }

    /** Someone moves 100 out of Alice's account after our snapshot: our update of her row gets 40001, and we retry. */
    @Test
    void aChangeAfterOurSnapshotIsA40001AndTheRetryPosts() {
        Variant variant = new Variant(() -> runElsewhere(alice, bob, 100));
        CountingStrategy counting = new CountingStrategy(variant);

        PostingResult result = new TransferService(counting, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Posted.class);
        assertThat(counting.serializationFailures).as(counting.toString()).hasValue(1);
        assertThat(counting.attempts).hasValue(2);
        assertThat(ledger.balance(alice)).isEqualTo(600);
        assertThat(ledger.balance(bob)).isEqualTo(400);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** L-F-24: Bob is frozen after our snapshot. Our update of his row gets 40001; the retry reads the freeze. */
    @Test
    void aFreezeAfterOurSnapshotIsA40001AndTheRetryRefuses() {
        Variant variant = new Variant(() ->
                owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", bob).update());
        CountingStrategy counting = new CountingStrategy(variant);

        PostingResult result = new TransferService(counting, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).code()).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(counting.serializationFailures).as(counting.toString()).hasValue(1);
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** Another request, run to completion on another thread (this thread is inside our attempt's transaction). */
    private void runElsewhere(long from, long to, long amount) {
        try {
            PostingResult result = elsewhere.submit(() -> other.transfer(transfer(tenant, from, to, amount)))
                    .get(5, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Posted.class);
        } catch (Exception e) {
            throw new IllegalStateException("the change in between failed", e);
        }
    }

    /** The real SERIALIZABLE strategy; on its first attempt, {@code inBetween} runs right after the accounts are read. */
    private class Variant extends SerializableStrategy {

        private final AtomicInteger loads = new AtomicInteger();
        private final Runnable inBetween;

        Variant(Runnable inBetween) {
            // qualified: inside this subclass, plain "transactions" means the inherited field
            super(SerializableStrategyTest.this.transactions, jdbc, keys, accountRepository, journal, outbox, json);
            this.inBetween = inBetween;
        }

        @Override
        protected List<AccountRow> loadAccounts(TransferCommand command) {
            List<AccountRow> read = super.loadAccounts(command);
            if (loads.incrementAndGet() == 1) {
                inBetween.run();
            }
            return read;
        }
    }
}

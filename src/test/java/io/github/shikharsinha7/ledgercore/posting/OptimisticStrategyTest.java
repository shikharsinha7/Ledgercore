package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.holds.HoldService;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HoldCommands;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
 * What OPTIMISTIC does when the accounts change between its read and its write. Each test runs the real strategy with
 * one step extended: on the first attempt, right after the accounts are read, something else happens and commits (a
 * transfer from another connection, or a freeze). The guarded update must notice, the attempt must roll back, and the
 * retry, reading fresh values, must reach the right answer.
 */
@LedgerIntegrationTest
class OptimisticStrategyTest {

    @Autowired
    TransferService other;   // the app's own service: the "someone else" who changes the account in between
    @Autowired
    HoldService holds;
    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    PostgreSQLContainer postgres;

    // what the strategy is built from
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
    @Autowired
    JsonMapper json;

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

    /** Someone moves 100 out of Alice's account after our read: our update finds a new version, and we retry. */
    @Test
    void aChangeBetweenTheReadAndTheWriteIsRetriedWithAFreshRead() {
        Variant optimistic = new Variant(() -> runElsewhere(tenant, alice, bob, 100));

        PostingResult result = new TransferService(optimistic, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Posted.class);
        assertThat(optimistic.attempts).hasValue(2);
        assertThat(ledger.balance(alice)).isEqualTo(600);
        assertThat(ledger.balance(bob)).isEqualTo(400);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * L-F-24: Bob's account is frozen after our read. Alice's debit (lower id, first) goes through, then Bob's credit
     * matches 0 rows because the update requires ACTIVE. The whole attempt rolls back, Alice's debit with it, and the
     * retry reads the freeze and refuses. The freeze changes {@code status} only, never {@code version}.
     */
    @Test
    void aFreezeBetweenTheReadAndTheWriteIsSeenOnTheRetry() {
        long bobsVersion = version(bob);
        Variant optimistic = new Variant(() ->
                owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", bob).update());

        PostingResult result = new TransferService(optimistic, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).code()).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(optimistic.attempts).hasValue(2);
        assertThat(ledger.balance(alice)).as("the debit rolled back with the attempt").isEqualTo(1_000);
        assertThat(ledger.balance(bob)).isZero();
        assertThat(version(bob)).isEqualTo(bobsVersion);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** Alice spends 900 elsewhere after our read: the retry sees 100 left and refuses our 300 for good. */
    @Test
    void moneySpentBetweenTheReadAndTheWriteMeansARefusalOnTheRetry() {
        Variant optimistic = new Variant(() -> runElsewhere(tenant, alice, bob, 900));

        PostingResult result = new TransferService(optimistic, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(optimistic.attempts).hasValue(2);
        assertThat(ledger.balance(alice)).isEqualTo(100);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * A hold reserves 900 of Alice's 1,000 after our read. Authorizing raises {@code held_minor} but not
     * {@code version} (version is the entry sequence), so the version check passes: the funds guard in the update is
     * what refuses it. The retry reads 100 available and refuses our 300 for good. Without the funds guard the update
     * would go through and the no-overdraft CHECK would refuse it instead: a {@code 500}, not an answer.
     */
    @Test
    void aHoldAuthorizedBetweenTheReadAndTheWriteIsCaughtByTheFundsGuard() {
        long alicesVersion = version(alice);
        Variant optimistic = new Variant(() -> authorizeElsewhere(alice, 900));

        PostingResult result = new TransferService(optimistic, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(optimistic.attempts).hasValue(2);
        assertThat(version(alice)).as("the hold didn't bump version").isEqualTo(alicesVersion);
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** Authorizes a hold through the real service, on another thread (see {@link #runElsewhere}). */
    private void authorizeElsewhere(long account, long amount) {
        try {
            PostingResult result = elsewhere.submit(() -> holds.authorize(HoldCommands.authorize(tenant, account, amount)))
                    .get(5, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Succeeded.class);
        } catch (Exception e) {
            throw new IllegalStateException("the hold in between failed", e);
        }
    }

    /**
     * Another request, on another thread with its own connection, run to completion. (Not this thread: this thread is
     * inside our attempt's transaction, and anything run here would join it.)
     */
    private void runElsewhere(UUID tenant, long from, long to, long amount) {
        try {
            PostingResult result = elsewhere.submit(() -> other.transfer(transfer(tenant, from, to, amount)))
                    .get(5, TimeUnit.SECONDS);
            assertThat(result).isInstanceOf(Posted.class);
        } catch (Exception e) {
            throw new IllegalStateException("the change in between failed", e);
        }
    }

    private long version(long account) {
        return owner.jdbc().sql("SELECT version FROM accounts WHERE id = :id").param("id", account)
                .query(Long.class).single();
    }

    /** The real OPTIMISTIC strategy; on its first attempt, {@code inBetween} runs right after the accounts are read. */
    private class Variant extends OptimisticStrategy {

        final AtomicInteger attempts = new AtomicInteger();
        private final Runnable inBetween;

        Variant(Runnable inBetween) {
            // qualified: inside this subclass, plain "transactions" means the inherited field
            super(OptimisticStrategyTest.this.transactions, jdbc, keys, accountRepository, journal, outbox, json);
            this.inBetween = inBetween;
        }

        @Override
        public PostingResult postOnce(TransferCommand command) {
            attempts.incrementAndGet();
            return super.postOnce(command);
        }

        @Override
        protected List<AccountRow> loadAccounts(TransferCommand command) {
            List<AccountRow> read = super.loadAccounts(command);
            if (attempts.get() == 1) {
                inBetween.run();
            }
            return read;
        }
    }
}

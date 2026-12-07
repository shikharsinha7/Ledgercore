package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.newKey;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks.Snapshot;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Which outcomes are stored with the idempotency key, and which leave no trace.
 *
 * <p>Stored: every business rejection. It's a decision about the request, so the same key must keep getting it, even
 * after the state that caused it changes (money arrives, an account is unfrozen). The client sends a new request, with
 * a new key, to try again.
 *
 * <p>Not stored: transient failures. They say nothing about the request, and the client must be able to retry the
 * same key and get a real run. To create them, the second half of this class runs the real PESSIMISTIC strategy with
 * one step changed: just before the accounts are locked (after the key claim), it makes PostgreSQL raise a real error.
 */
@LedgerIntegrationTest
class StoredOutcomesTest {

    @Autowired
    TransferService transfers;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    // what the real strategy is built from, to build a variant of it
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

    private Db owner;
    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(transfers.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
    }

    // ----- business rejections are stored and replayed -----

    @Test
    void insufficientFundsIsReplayedEvenAfterTheMoneyArrives() {
        String key = newKey();
        Rejected rejected = assertRejectedAndStored(transfer(tenant, key, alice, bob, 1_500), ErrorCode.INSUFFICIENT_FUNDS);

        transfers.transfer(transfer(tenant, funding, alice, 1_000));        // Alice now has 2,000: enough

        assertReplayOf(rejected, transfers.transfer(transfer(tenant, key, alice, bob, 1_500)));
        // the same transfer as a new request (new key) runs
        assertThat(transfers.transfer(transfer(tenant, alice, bob, 1_500))).isInstanceOf(Posted.class);
    }

    @Test
    void aRefusalForAFrozenAccountIsReplayedAfterItIsUnfrozen() {
        setStatus(bob, "FROZEN");
        String key = newKey();
        Rejected rejected = assertRejectedAndStored(transfer(tenant, key, alice, bob, 100), ErrorCode.ACCOUNT_NOT_ACTIVE);

        setStatus(bob, "ACTIVE");

        assertReplayOf(rejected, transfers.transfer(transfer(tenant, key, alice, bob, 100)));
    }

    @Test
    void notFoundIsStoredAndReplayed() {
        String key = newKey();
        Rejected rejected = assertRejectedAndStored(transfer(tenant, key, alice, Long.MAX_VALUE, 100),
                ErrorCode.ACCOUNT_NOT_FOUND);

        assertReplayOf(rejected, transfers.transfer(transfer(tenant, key, alice, Long.MAX_VALUE, 100)));
    }

    @Test
    void currencyMismatchIsStoredAndReplayed() {
        long dollars = ledger.newAccount(tenant, "USD", false);
        String key = newKey();
        Rejected rejected = assertRejectedAndStored(transfer(tenant, key, alice, dollars, 100), ErrorCode.CURRENCY_MISMATCH);

        assertReplayOf(rejected, transfers.transfer(transfer(tenant, key, alice, dollars, 100)));
    }

    @Test
    void sameAccountIsStoredAndReplayed() {
        String key = newKey();
        Rejected rejected = assertRejectedAndStored(transfer(tenant, key, alice, alice, 100), ErrorCode.SAME_ACCOUNT);

        assertReplayOf(rejected, transfers.transfer(transfer(tenant, key, alice, alice, 100)));
    }

    // ----- transient failures are never stored -----

    /** 40001 twice, after the key claim. Both attempts roll back, claim included; the third succeeds and is kept. */
    @Test
    void aSerializationFailureIsRetriedAndOnlyTheSuccessfulAttemptIsKept() {
        Variant strategy = new Variant().raisingBeforeLocking("serialization_failure", attempt -> attempt <= 2);
        String key = newKey();

        PostingResult result = new TransferService(strategy, new RetryPolicy()).transfer(transfer(tenant, key, alice, bob, 300));

        assertThat(result).isInstanceOf(Posted.class);
        assertThat(strategy.attempts.get()).isEqualTo(3);
        assertThat(storedStatus(key)).contains(201);
        assertThat(ledger.balance(alice)).isEqualTo(700);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
        assertThat(transfers.transfer(transfer(tenant, key, alice, bob, 300))).isInstanceOf(Replayed.class);
    }

    /** 40001 every time: 8 attempts, then TryAgain. Nothing is stored, so the same key gets a real run later. */
    @Test
    void whenTheRetriesRunOutNothingIsStoredAndTheKeyStaysUsable() {
        Variant strategy = new Variant().raisingBeforeLocking("serialization_failure", attempt -> true);
        String key = newKey();
        Snapshot before = checks.snapshot(tenant);

        PostingResult result = new TransferService(strategy, new RetryPolicy()).transfer(transfer(tenant, key, alice, bob, 300));

        assertThat(result).isInstanceOf(TryAgain.class);
        assertThat(strategy.attempts.get()).isEqualTo(8);
        assertThat(storedStatus(key)).isEmpty();
        assertThat(checks.snapshot(tenant)).isEqualTo(before);
        assertThat(transfers.transfer(transfer(tenant, key, alice, bob, 300))).isInstanceOf(Posted.class);
    }

    /**
     * A statement that runs past statement_timeout (57014): TryAgain at once, no retry, nothing stored. (The variant
     * lowers the timeout to 100 ms for its own transaction, so the test doesn't wait the real 5 s.)
     */
    @Test
    void aStatementTimeoutIsNotRetriedAndNotStored() {
        Variant strategy = new Variant().beforeLocking(attempt -> {
            jdbc.sql("SET LOCAL statement_timeout = '100ms'").update();
            jdbc.sql("SELECT pg_sleep(1)").query(String.class).list();
        });
        String key = newKey();

        PostingResult result = new TransferService(strategy, new RetryPolicy()).transfer(transfer(tenant, key, alice, bob, 300));

        assertThat(result).isInstanceOf(TryAgain.class);
        assertThat(((TryAgain) result).reason()).contains("57014");
        assertThat(strategy.attempts.get()).isEqualTo(1);
        assertThat(storedStatus(key)).isEmpty();
    }

    /**
     * A variant that forgets the funds check: the no-overdraft CHECK refuses the debit (23514). That's a bug, not bad
     * luck: never retried, never stored, and the exception reaches the caller (the API answers 500, see
     * ApiExceptionHandlerTest). The database kept the ledger correct anyway.
     */
    @Test
    void aCheckViolationIsABugThatIsNeitherRetriedNorStored() {
        Variant strategy = new Variant().withoutTheFundsCheck();
        String key = newKey();
        Snapshot before = checks.snapshot(tenant);

        Throwable thrown = catchThrowable(() -> new TransferService(strategy, new RetryPolicy())
                .transfer(transfer(tenant, key, alice, bob, 5_000)));

        assertThat(SqlState.of(thrown)).contains("23514");
        assertThat(thrown).hasStackTraceContaining("accounts_no_overdraft");
        assertThat(strategy.attempts.get()).isEqualTo(1);
        assertThat(storedStatus(key)).isEmpty();
        assertThat(checks.snapshot(tenant)).isEqualTo(before);
    }

    // ----- helpers -----

    private Rejected assertRejectedAndStored(TransferCommand command, ErrorCode expected) {
        Snapshot before = checks.snapshot(tenant);

        PostingResult result = transfers.transfer(command);

        assertThat(result).isInstanceOf(Rejected.class);
        Rejected rejected = (Rejected) result;
        assertThat(rejected.code()).isEqualTo(expected);
        record Row(int responseStatus, String responseBody, String resourceId) {}
        Row stored = owner.jdbc().sql("""
                        SELECT response_status, response_body::text AS response_body, resource_id FROM idempotency_records
                        WHERE tenant_id = :tenant AND idem_key = :key
                        """)
                .param("tenant", tenant).param("key", command.idempotencyKey()).query(Row.class).single();
        assertThat(stored.responseStatus()).isEqualTo(expected.httpStatus());
        assertThat(json.readTree(stored.responseBody())).isEqualTo(json.readTree(rejected.body()));
        assertThat(stored.resourceId()).as("a rejection created nothing").isNull();
        assertThat(checks.snapshot(tenant)).as("a rejection writes no money").isEqualTo(before);
        return rejected;
    }

    private void assertReplayOf(Rejected original, PostingResult result) {
        assertThat(result).isInstanceOf(Replayed.class);
        Replayed replayed = (Replayed) result;
        assertThat(replayed.status()).isEqualTo(original.code().httpStatus());
        assertThat(json.readTree(replayed.body())).isEqualTo(json.readTree(original.body()));
    }

    private Optional<Integer> storedStatus(String key) {
        return owner.jdbc().sql("SELECT response_status FROM idempotency_records WHERE tenant_id = :tenant AND idem_key = :key")
                .param("tenant", tenant).param("key", key).query(Integer.class).optional();
    }

    private void setStatus(long account, String status) {
        owner.jdbc().sql("UPDATE accounts SET status = :status WHERE id = :id").param("status", status).param("id", account)
                .update();
    }

    /** Runs inside the transaction of a given attempt. */
    private interface Step {
        void run(int attempt);
    }

    /** The real PESSIMISTIC strategy, with one step changed by the test, counting its attempts. */
    private class Variant extends PessimisticStrategy {

        final AtomicInteger attempts = new AtomicInteger();
        private Step beforeLocking = attempt -> { };
        private boolean skipFundsCheck;

        Variant() {
            // qualified: inside this subclass, plain "transactions" and "accounts" mean the inherited fields
            super(StoredOutcomesTest.this.transactions, jdbc, keys, StoredOutcomesTest.this.accounts, journal, outbox,
                    json);
        }

        /** Makes PostgreSQL raise this error condition (a real SQLSTATE) after the claim, on the chosen attempts. */
        Variant raisingBeforeLocking(String condition, IntPredicate onAttempt) {
            return beforeLocking(attempt -> {
                if (onAttempt.test(attempt)) {
                    jdbc.sql("DO $$ BEGIN RAISE EXCEPTION 'injected by the test' USING ERRCODE = '" + condition
                            + "'; END $$").update();
                }
            });
        }

        Variant beforeLocking(Step step) {
            this.beforeLocking = step;
            return this;
        }

        Variant withoutTheFundsCheck() {
            this.skipFundsCheck = true;
            return this;
        }

        @Override
        public PostingResult postOnce(TransferCommand command) {
            attempts.incrementAndGet();
            return super.postOnce(command);
        }

        @Override
        protected List<AccountRow> loadAccounts(TransferCommand command) {
            beforeLocking.run(attempts.get());
            return super.loadAccounts(command);
        }

        @Override
        protected Optional<Problem> findRejection(TransferCommand command, List<AccountRow> lockedAccounts) {
            Optional<Problem> rejection = super.findRejection(command, lockedAccounts);
            return skipFundsCheck ? rejection.filter(p -> p.code() != ErrorCode.INSUFFICIENT_FUNDS) : rejection;
        }
    }
}

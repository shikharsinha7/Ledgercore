package io.github.shikharsinha7.ledgercore.reversal;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.capture;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.holds.HoldService;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.TransferCommands;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reversals through {@link ReversalService}: the money comes back by a new transaction that negates the original, a
 * transaction is reversed at most once, and the refusals are stored like any other. Every test that changes something
 * ends with the tenant's invariants, L-INV-13 (each reversal exactly negates its original) among them.
 */
@LedgerIntegrationTest
class ReversalServiceTest {

    @Autowired
    ReversalService reversals;
    @Autowired
    TransferService transfers;
    @Autowired
    HoldService holds;
    @Autowired
    JournalRepository journal;
    @Autowired
    Transactions transactions;
    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    JsonMapper json;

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
        posted(funding, alice, 1_000);
    }

    @Test
    void reversingATransferMovesTheMoneyBackWithANewTransaction() {
        UUID original = posted(alice, bob, 300);

        Succeeded reversed = (Succeeded) reversals.reverse(reverse(original));

        assertThat(reversed.status()).isEqualTo(201);
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(ledger.balance(bob)).isZero();
        assertThat(owner.jdbc().sql("SELECT kind || ' ' || reverses_transaction_id FROM transactions WHERE id = :id")
                .param("id", reversed.resourceId()).query(String.class).single()).isEqualTo("REVERSAL " + original);
        assertThat(entries(reversed.resourceId())).containsExactly(alice + ": 300", bob + ": -300");
        assertThat(entries(original)).as("the original is never touched").containsExactly(alice + ": -300", bob + ": 300");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void theAnswerIsTheReversalLinkedToItsOriginal() {
        UUID original = posted(alice, bob, 300);

        Succeeded reversed = (Succeeded) reversals.reverse(
                new ReverseTransaction(tenant, TransferCommands.newKey(), original, "order cancelled"));

        JsonNode body = json.readTree(reversed.body());
        assertThat(body.get("kind").asString()).isEqualTo("REVERSAL");
        assertThat(body.get("reverses_transaction_id").asString()).isEqualTo(original.toString());
        assertThat(body.get("amount_minor").asLong()).isEqualTo(300);
        assertThat(body.get("description").asString()).isEqualTo("order cancelled");
        String event = owner.jdbc()
                .sql("SELECT payload FROM outbox_events WHERE aggregate_id = :id AND event_type = 'transaction.posted'")
                .param("id", reversed.resourceId().toString()).query(String.class).single();
        assertThat(json.readTree(event)).isEqualTo(body);
    }

    /** L-INV-13: a second reversal, with its own key, is refused, the refusal is stored, and nothing moves. */
    @Test
    void aTransactionIsReversedAtMostOnce() {
        UUID original = posted(alice, bob, 300);
        Succeeded first = (Succeeded) reversals.reverse(reverse(original));
        ReverseTransaction second = reverse(original);

        Rejected refused = (Rejected) reversals.reverse(second);
        PostingResult replay = reversals.reverse(second);

        assertThat(refused.code()).isEqualTo(ErrorCode.ALREADY_REVERSED);
        assertThat(json.readTree(refused.body()).get("detail").asString()).contains(first.resourceId().toString());
        assertThat(((Replayed) replay).status()).isEqualTo(409);
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** Bob spent the 300 before the reversal: it can't take back money that isn't there. The refusal is stored. */
    @Test
    void whenTheReceiverHasSpentTheMoneyTheReversalIsRefused() {
        UUID original = posted(alice, bob, 300);
        posted(bob, alice, 200);
        ReverseTransaction request = reverse(original);

        Rejected refused = (Rejected) reversals.reverse(request);
        posted(funding, bob, 1_000);
        PostingResult replay = reversals.reverse(request);

        assertThat(refused.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(((Replayed) replay).status()).as("stored, even after the money arrives").isEqualTo(422);
        assertThat(owner.jdbc().sql("SELECT count(*) FROM transactions WHERE reverses_transaction_id = :id")
                .param("id", original).query(Long.class).single()).isZero();
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * After the first reversal Bob gets money again, so a second reversal would pass every rule: it must still be
     * refused and move nothing. (The other order, a second reversal when the money is gone, is
     * {@link #aTransactionIsReversedAtMostOnce}: there Bob has nothing left after the first.)
     */
    @Test
    void aSecondReversalIsRefusedEvenWhenTheReceiverCouldPayAgain() {
        UUID original = posted(alice, bob, 300);
        reversals.reverse(reverse(original));
        posted(alice, bob, 1_000);

        assertThat(code(reversals.reverse(reverse(original)))).isEqualTo(ErrorCode.ALREADY_REVERSED);
        assertThat(ledger.balance(bob)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void aReversalCantBeReversedAndAnUnknownOrForeignTransactionIsNotFound() {
        UUID original = posted(alice, bob, 300);
        UUID reversal = ((Succeeded) reversals.reverse(reverse(original))).resourceId();
        UUID otherTenant = ledger.newTenant();
        long strangersFunding = ledger.newFunding(otherTenant);
        UUID strangersDeposit = ledger.deposit(otherTenant, strangersFunding, ledger.newCustomer(otherTenant), 100);

        assertThat(code(reversals.reverse(reverse(reversal)))).isEqualTo(ErrorCode.NOT_REVERSIBLE);
        assertThat(code(reversals.reverse(reverse(UUID.randomUUID())))).isEqualTo(ErrorCode.TRANSACTION_NOT_FOUND);
        assertThat(code(reversals.reverse(reverse(strangersDeposit)))).isEqualTo(ErrorCode.TRANSACTION_NOT_FOUND);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void aFrozenAccountBlocksTheReversal() {
        UUID original = posted(alice, bob, 300);
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", alice).update();

        assertThat(code(reversals.reverse(reverse(original)))).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(ledger.balance(bob)).isEqualTo(300);
    }

    /** A deposit's reversal takes the money back out to the funding account, which may go negative. */
    @Test
    void reversingADepositReturnsTheMoneyToItsSystemAccount() {
        UUID deposit = posted(funding, bob, 500);

        assertThat(reversals.reverse(reverse(deposit))).isInstanceOf(Succeeded.class);
        assertThat(ledger.balance(bob)).isZero();
        assertThat(ledger.balance(funding)).isEqualTo(-1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** A capture can be reversed like any posting: the money goes back; the hold stays CAPTURED, its history. */
    @Test
    void reversingACaptureReturnsTheMoneyAndLeavesTheHoldCaptured() {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, 400))).resourceId();
        UUID captured = ((Succeeded) holds.capture(capture(tenant, hold, bob))).resourceId();

        assertThat(reversals.reverse(reverse(captured))).isInstanceOf(Succeeded.class);
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(ledger.balance(bob)).isZero();
        assertThat(owner.jdbc().sql("SELECT status FROM holds WHERE id = :id").param("id", hold)
                .query(String.class).single()).isEqualTo("CAPTURED");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void retryingWithTheSameKeyReplaysAndReversesOnce() {
        UUID original = posted(alice, bob, 300);
        ReverseTransaction request = reverse(original);
        Succeeded first = (Succeeded) reversals.reverse(request);

        Replayed retry = (Replayed) reversals.reverse(request);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
    }

    /**
     * The reference's check of its v1.2 fix, through the service: two different keys reverse one transaction at the
     * same moment, 40 rounds. Each round one reversal posts and the other gets a stored {@code ALREADY_REVERSED},
     * never a database error.
     */
    @Test
    void twoReversalsOfOneTransactionAtOnceOnePostsTheOtherIsRefused() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 40; round++) {
                UUID original = posted(alice, bob, 10);
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<PostingResult>> both = List.of(
                        threads.submit(() -> { start.await(); return reversals.reverse(reverse(original)); }),
                        threads.submit(() -> { start.await(); return reversals.reverse(reverse(original)); }));
                List<String> answers = List.of(answer(both.get(0).get(10, TimeUnit.SECONDS)),
                        answer(both.get(1).get(10, TimeUnit.SECONDS)));

                assertThat(answers).as("round " + round).containsExactlyInAnyOrder("POSTED", "ALREADY_REVERSED");
            }
        } finally {
            threads.shutdownNow();
        }
        assertThat(ledger.balance(alice)).isEqualTo(1_000);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * The backstop on its own. Two reversals of one transaction lock the same accounts, so the service's own check
     * always sees the first one and the insert never conflicts: no test through the service can reach this line. So
     * it's called directly: a second reversal header for the same original gets no row back, not SQLSTATE 23505, and
     * the transaction can go on (here it's rolled back: a header without entries could never commit).
     */
    @Test
    void theUniqueConstraintHasTheLastWordWithoutAnError() {
        UUID original = posted(alice, bob, 300);

        List<Boolean> inserted = transactions.readCommitted().execute(tx -> {
            tx.setRollbackOnly();
            List<Boolean> both = List.of(
                    journal.insertReversal(UUID.randomUUID(), tenant, original, null).isPresent(),
                    journal.insertReversal(UUID.randomUUID(), tenant, original, null).isPresent());
            journal.findHeader(tenant, original).orElseThrow();   // still usable: no error aborted it
            return both;
        });

        assertThat(inserted).containsExactly(true, false);
    }

    private UUID posted(long from, long to, long amount) {
        PostingResult result = transfers.transfer(transfer(tenant, from, to, amount));
        assertThat(result).isInstanceOf(Posted.class);
        return ((Posted) result).transactionId();
    }

    private ReverseTransaction reverse(UUID original) {
        return new ReverseTransaction(tenant, TransferCommands.newKey(), original, null);
    }

    private List<String> entries(UUID transaction) {
        return owner.jdbc()
                .sql("SELECT account_id || ': ' || amount_minor FROM entries WHERE transaction_id = :id ORDER BY account_id")
                .param("id", transaction).query(String.class).list();
    }

    private static ErrorCode code(PostingResult result) {
        assertThat(result).isInstanceOf(Rejected.class);
        return ((Rejected) result).code();
    }

    private static String answer(PostingResult result) {
        return switch (result) {
            case Succeeded succeeded -> "POSTED";
            case Rejected rejected -> rejected.code().name();
            default -> result.toString();
        };
    }
}

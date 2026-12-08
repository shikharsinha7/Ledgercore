package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.capture;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.voidHold;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Capturing holds through {@link HoldService}: the money side (one {@code HOLD_CAPTURE} transaction, the hold released
 * and the amount debited in one statement), the rules, and that a hold is charged at most once. Every test that
 * changes something ends with the tenant's invariants, L-INV-10 among them.
 */
@LedgerIntegrationTest
class HoldCaptureTest {

    @Autowired
    HoldService holds;
    @Autowired
    TransferService transfers;
    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    JsonMapper json;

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
        assertThat(transfers.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
    }

    @Test
    void capturingTheWholeHoldMovesItAndEndsTheHold() {
        UUID hold = authorized(600);

        Succeeded captured = (Succeeded) holds.capture(capture(tenant, hold, bob));

        assertThat(captured.status()).isEqualTo(201);
        assertThat(account("balance_minor", alice)).isEqualTo(400);
        assertThat(account("held_minor", alice)).isZero();
        assertThat(account("balance_minor", bob)).isEqualTo(600);
        assertThat(holdColumn("status", hold)).isEqualTo("CAPTURED");
        assertThat(holdColumn("captured_minor", hold)).isEqualTo("600");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void theAnswerIsTheCaptureTransactionLinkedToItsHold() {
        UUID hold = authorized(600);

        Succeeded captured = (Succeeded) holds.capture(capture(tenant, hold, bob));

        JsonNode body = json.readTree(captured.body());
        assertThat(body.get("transaction_id").asString()).isEqualTo(captured.resourceId().toString());
        assertThat(body.get("kind").asString()).isEqualTo("HOLD_CAPTURE");
        assertThat(body.get("hold_id").asString()).isEqualTo(hold.toString());
        assertThat(body.get("amount_minor").asLong()).isEqualTo(600);
        assertThat(body.get("entries")).hasSize(2);
        assertThat(owner.jdbc().sql("SELECT kind || ' ' || hold_id FROM transactions WHERE id = :id")
                .param("id", captured.resourceId()).query(String.class).single())
                .isEqualTo("HOLD_CAPTURE " + hold);
        String event = owner.jdbc()
                .sql("SELECT payload FROM outbox_events WHERE aggregate_id = :id AND event_type = 'transaction.posted'")
                .param("id", captured.resourceId().toString()).query(String.class).single();
        assertThat(json.readTree(event)).isEqualTo(body);
    }

    /** ₹600 held, ₹250 charged: the whole hold is released, so ₹350 is available again, and the hold is finished. */
    @Test
    void aPartialCaptureReleasesTheWholeHold() {
        UUID hold = authorized(600);

        holds.capture(capture(tenant, hold, bob, 250));

        assertThat(account("balance_minor", alice)).isEqualTo(750);
        assertThat(account("held_minor", alice)).isZero();
        assertThat(account("balance_minor", bob)).isEqualTo(250);
        assertThat(holdColumn("captured_minor", hold)).isEqualTo("250");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * Everything held, part charged: balance 1,000, held 1,000, capture 700. Debiting first, in its own statement,
     * would leave balance − held at −700 and the no-overdraft CHECK would refuse it. One statement moves both.
     */
    @Test
    void aCaptureWorksWhenTheHoldReservesEverything() {
        UUID hold = authorized(1_000);

        PostingResult result = holds.capture(capture(tenant, hold, bob, 700));

        assertThat(result).isInstanceOf(Succeeded.class);
        assertThat(account("balance_minor", alice)).isEqualTo(300);
        assertThat(account("held_minor", alice)).isZero();
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void aHoldIsChargedOnceAndASecondCaptureIsAStoredRefusal() {
        UUID hold = authorized(600);
        holds.capture(capture(tenant, hold, bob));
        var second = capture(tenant, hold, bob);

        Rejected refused = (Rejected) holds.capture(second);
        PostingResult replay = holds.capture(second);

        assertThat(refused.code()).isEqualTo(ErrorCode.HOLD_NOT_ACTIVE);
        assertThat(json.readTree(refused.body()).get("detail").asString()).contains("CAPTURED");
        assertThat(((Replayed) replay).status()).isEqualTo(409);
        assertThat(account("balance_minor", bob)).as("paid once").isEqualTo(600);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void aVoidedHoldCantBeCapturedNorACapturedOneVoided() {
        UUID voided = authorized(300);
        UUID captured = authorized(300);
        holds.voidHold(voidHold(tenant, voided));
        holds.capture(capture(tenant, captured, bob));

        assertThat(code(holds.capture(capture(tenant, voided, bob)))).isEqualTo(ErrorCode.HOLD_NOT_ACTIVE);
        assertThat(code(holds.voidHold(voidHold(tenant, captured)))).isEqualTo(ErrorCode.HOLD_NOT_ACTIVE);
        assertThat(account("balance_minor", bob)).isEqualTo(300);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * L-F-14: past its deadline by the database clock, a hold can't be charged, even before the sweeper has expired
     * it. It stays ACTIVE (and reserved) until it's voided or swept.
     */
    @Test
    void aHoldPastItsDeadlineCantBeCaptured() {
        UUID hold = authorized(600);
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", hold).update();

        PostingResult result = holds.capture(capture(tenant, hold, bob));

        assertThat(code(result)).isEqualTo(ErrorCode.HOLD_EXPIRED);
        assertThat(holdColumn("status", hold)).isEqualTo("ACTIVE");
        assertThat(account("held_minor", alice)).isEqualTo(600);
        assertThat(account("balance_minor", bob)).isZero();
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * Rule 6 of the plan (section 2.7.1), for capture: the capture's transaction begins while the hold is valid, then
     * waits for the destination's lock until after the deadline. The flip judges the deadline by the time it runs, so
     * the answer is {@code HOLD_EXPIRED}. Judged by the transaction's start ({@code now()}), the expired hold would be
     * charged.
     */
    @Test
    void aCaptureThatWaitsPastTheDeadlineIsRefused() throws Exception {
        UUID hold = authorized(600);
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() + interval '400 milliseconds' WHERE id = :id")
                .param("id", hold).update();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (HeldLock lockOnBob = HeldLock.onAccount(postgres, bob)) {
            Future<PostingResult> capture = executor.submit(() -> holds.capture(capture(tenant, hold, bob)));
            LockWaits.awaitAppBlockedOn(owner, "FOR UPDATE");
            Thread.sleep(600);   // the deadline passes while the capture waits
            lockOnBob.close();

            assertThat(code(capture.get(5, TimeUnit.SECONDS))).isEqualTo(ErrorCode.HOLD_EXPIRED);
        } finally {
            executor.shutdownNow();
        }
        assertThat(account("balance_minor", bob)).isZero();
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void theCaptureMustFitTheHoldAndGoToAnotherOfTheTenantsActiveAccountsInItsCurrency() {
        UUID hold = authorized(600);
        UUID otherTenant = ledger.newTenant();
        long stranger = ledger.newCustomer(otherTenant);
        long dollars = ledger.newAccount(tenant, "USD", false);
        long frozen = ledger.newCustomer(tenant);
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", frozen).update();

        assertThat(code(holds.capture(capture(tenant, hold, bob, 601)))).isEqualTo(ErrorCode.AMOUNT_EXCEEDS_HOLD);
        assertThat(code(holds.capture(capture(tenant, hold, alice)))).isEqualTo(ErrorCode.SAME_ACCOUNT);
        assertThat(code(holds.capture(capture(tenant, hold, 999_999_999L)))).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND);
        assertThat(code(holds.capture(capture(tenant, hold, stranger)))).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND);
        assertThat(code(holds.capture(capture(tenant, hold, frozen)))).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(code(holds.capture(capture(tenant, hold, dollars)))).isEqualTo(ErrorCode.CURRENCY_MISMATCH);
        assertThat(code(holds.capture(capture(tenant, UUID.randomUUID(), bob)))).isEqualTo(ErrorCode.HOLD_NOT_FOUND);
        assertThat(holdColumn("status", hold)).as("every refusal left the hold as it was").isEqualTo("ACTIVE");
        assertThat(account("held_minor", alice)).isEqualTo(600);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** A capture moves money, so a frozen source refuses it too (a void would still work). */
    @Test
    void aFrozenSourceCantBeCharged() {
        UUID hold = authorized(600);
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", alice).update();

        assertThat(code(holds.capture(capture(tenant, hold, bob)))).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(holdColumn("status", hold)).isEqualTo("ACTIVE");
    }

    @Test
    void retryingACaptureWithTheSameKeyReplaysAndChargesOnce() {
        UUID hold = authorized(600);
        var request = capture(tenant, hold, bob, 400);
        Succeeded first = (Succeeded) holds.capture(request);

        Replayed retry = (Replayed) holds.capture(request);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(account("balance_minor", bob)).isEqualTo(400);
    }

    /** A capture's entries continue each account's sequence and chain exactly like a transfer's. */
    @Test
    void theEntriesContinueEachAccountsSequence() {
        UUID hold = authorized(600);
        long alicesVersion = account("version", alice);

        Succeeded captured = (Succeeded) holds.capture(capture(tenant, hold, bob, 600));

        record Line(long accountId, long accountSeq, long amountMinor, long balanceAfterMinor) {}
        List<Line> lines = owner.jdbc()
                .sql("SELECT account_id, account_seq, amount_minor, balance_after_minor FROM entries WHERE transaction_id = :id ORDER BY account_id")
                .param("id", captured.resourceId()).query(Line.class).list();
        assertThat(lines).containsExactly(new Line(alice, alicesVersion + 1, -600, 400), new Line(bob, 1, 600, 600));
    }

    private UUID authorized(long amount) {
        return ((Succeeded) holds.authorize(authorize(tenant, alice, amount))).resourceId();
    }

    private static ErrorCode code(PostingResult result) {
        assertThat(result).isInstanceOf(Rejected.class);
        return ((Rejected) result).code();
    }

    private long account(String column, long id) {
        return owner.jdbc().sql("SELECT " + column + " FROM accounts WHERE id = :id").param("id", id)
                .query(Long.class).single();
    }

    private String holdColumn(String column, UUID hold) {
        return owner.jdbc().sql("SELECT " + column + "::text FROM holds WHERE id = :id").param("id", hold)
                .query(String.class).single();
    }
}

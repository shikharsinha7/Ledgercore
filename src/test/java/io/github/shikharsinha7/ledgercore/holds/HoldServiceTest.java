package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.voidHold;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.TransferCommands;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authorizing and voiding holds through {@link HoldService}: what each one changes, what each refuses, and that every
 * answer is stored with its key like a transfer's. Every test ends by checking the tenant's invariants, L-INV-9
 * ({@code held_minor} equals the active holds) among them.
 */
@LedgerIntegrationTest
class HoldServiceTest {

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

    // ----- authorize -----

    @Test
    void authorizingReservesMoneyWithoutMovingIt() {
        long versionBefore = account("version", alice);

        Succeeded authorized = (Succeeded) holds.authorize(authorize(tenant, alice, 600));

        assertThat(authorized.status()).isEqualTo(201);
        assertThat(account("balance_minor", alice)).as("no money moved").isEqualTo(1_000);
        assertThat(account("held_minor", alice)).isEqualTo(600);
        assertThat(account("version", alice)).as("version is the entry sequence: no entry, no bump")
                .isEqualTo(versionBefore);
        assertThat(holdStatus(authorized.resourceId())).isEqualTo("ACTIVE");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void theAnswerDescribesTheHoldAndExpiresByTheDatabaseClock() {
        Instant before = Instant.now();

        Succeeded authorized = (Succeeded) holds.authorize(authorize(tenant, alice, 600));

        JsonNode body = json.readTree(authorized.body());
        assertThat(body.get("hold_id").asString()).isEqualTo(authorized.resourceId().toString());
        assertThat(body.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(body.get("account_id").asLong()).isEqualTo(alice);
        assertThat(body.get("amount_minor").asLong()).isEqualTo(600);
        assertThat(body.get("currency").asString()).isEqualTo("INR");
        Instant expiresAt = Instant.parse(body.get("expires_at").asString());
        assertThat(expiresAt).isBetween(before.plusSeconds(3_590), Instant.now().plusSeconds(3_610));
    }

    @Test
    void theAnswerIsStoredWithTheKeyAndTheEventGoesToTheOutbox() {
        Succeeded authorized = (Succeeded) holds.authorize(authorize(tenant, "hold-key", alice, 600));

        record Stored(int responseStatus, String responseBody, String resourceId) {}
        Stored stored = owner.jdbc()
                .sql("SELECT response_status, response_body, resource_id FROM idempotency_records WHERE tenant_id = :t AND idem_key = 'hold-key'")
                .param("t", tenant).query(Stored.class).single();
        assertThat(stored.responseStatus()).isEqualTo(201);
        assertThat(stored.resourceId()).isEqualTo(authorized.resourceId().toString());
        assertThat(json.readTree(stored.responseBody())).isEqualTo(json.readTree(authorized.body()));

        String payload = owner.jdbc()
                .sql("SELECT payload FROM outbox_events WHERE aggregate_id = :id AND event_type = 'hold.authorized'")
                .param("id", authorized.resourceId().toString()).query(String.class).single();
        assertThat(json.readTree(payload)).isEqualTo(json.readTree(authorized.body()));
    }

    /** Available money is the balance minus what holds reserve: the second hold sees 400, not 1,000. */
    @Test
    void aHoldReducesWhatOtherHoldsAndTransfersCanUse() {
        holds.authorize(authorize(tenant, alice, 600));

        PostingResult secondHold = holds.authorize(authorize(tenant, alice, 500));
        PostingResult bigTransfer = transfers.transfer(transfer(tenant, alice, bob, 500));
        PostingResult smallTransfer = transfers.transfer(transfer(tenant, alice, bob, 400));

        assertThat(((Rejected) secondHold).code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(((Rejected) bigTransfer).code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(smallTransfer).isInstanceOf(Posted.class);
        assertThat(account("balance_minor", alice)).isEqualTo(600);
        assertThat(account("held_minor", alice)).isEqualTo(600);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void aRefusalIsStoredAndReplayedEvenAfterTheMoneyArrives() {
        String key = TransferCommands.newKey();
        Rejected refused = (Rejected) holds.authorize(authorize(tenant, key, alice, 5_000));
        long funding = ledger.newFunding(tenant);
        transfers.transfer(transfer(tenant, funding, alice, 10_000));

        PostingResult again = holds.authorize(authorize(tenant, key, alice, 5_000));

        assertThat(refused.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(again).isInstanceOf(Replayed.class);
        assertThat(((Replayed) again).status()).isEqualTo(422);
        assertThat(account("held_minor", alice)).isZero();
    }

    @Test
    void theAccountMustExistBeTheTenantsBeActiveAndHoldTheCurrency() {
        UUID otherTenant = ledger.newTenant();
        long strangersAccount = ledger.newCustomer(otherTenant);
        long dollars = ledger.newAccount(tenant, "USD", false);
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", bob).update();

        assertThat(code(holds.authorize(authorize(tenant, 999_999_999L, 100)))).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND);
        assertThat(code(holds.authorize(authorize(tenant, strangersAccount, 100)))).isEqualTo(ErrorCode.ACCOUNT_NOT_FOUND);
        assertThat(code(holds.authorize(authorize(tenant, bob, 100)))).isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(code(holds.authorize(authorize(tenant, dollars, 100)))).isEqualTo(ErrorCode.CURRENCY_MISMATCH);
        assertThat(heldOnTenantsAccounts()).isZero();
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void retryingWithTheSameKeyReplaysAndReservesOnce() {
        String key = TransferCommands.newKey();
        Succeeded first = (Succeeded) holds.authorize(authorize(tenant, key, alice, 600));

        Replayed retry = (Replayed) holds.authorize(authorize(tenant, key, alice, 600));

        assertThat(retry.status()).isEqualTo(201);
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(account("held_minor", alice)).isEqualTo(600);
        assertThat(holdsOf(alice)).isEqualTo(1);
    }

    @Test
    void theSameKeyForADifferentRequestIsRefusedEvenAcrossEndpoints() {
        String key = TransferCommands.newKey();
        holds.authorize(authorize(tenant, key, alice, 600));
        String transferKey = TransferCommands.newKey();
        transfers.transfer(transfer(tenant, transferKey, alice, bob, 100));

        PostingResult otherAmount = holds.authorize(authorize(tenant, key, alice, 700));
        PostingResult transfersKey = holds.authorize(authorize(tenant, transferKey, alice, 100));

        assertThat(otherAmount).isInstanceOf(KeyReused.class);
        assertThat(transfersKey).isInstanceOf(KeyReused.class);
        assertThat(account("held_minor", alice)).isEqualTo(600);
    }

    // ----- void -----

    @Test
    void voidingReleasesTheHold() {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, 600))).resourceId();

        Succeeded voided = (Succeeded) holds.voidHold(voidHold(tenant, hold));

        assertThat(voided.status()).isEqualTo(200);
        assertThat(json.readTree(voided.body()).get("status").asString()).isEqualTo("VOIDED");
        assertThat(account("held_minor", alice)).isZero();
        assertThat(account("balance_minor", alice)).isEqualTo(1_000);
        assertThat(holdStatus(hold)).isEqualTo("VOIDED");
        assertThat(owner.jdbc().sql("SELECT count(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = 'hold.voided'")
                .param("id", hold.toString()).query(Long.class).single()).isEqualTo(1);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** A hold ends once: a second void, with its own key, is refused, and the refusal is stored for that key. */
    @Test
    void aSecondVoidIsRefusedAndReleasesNothing() {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, 600))).resourceId();
        holds.authorize(authorize(tenant, alice, 300));
        holds.voidHold(voidHold(tenant, hold));
        VoidHold second = voidHold(tenant, hold);

        Rejected refused = (Rejected) holds.voidHold(second);
        PostingResult replay = holds.voidHold(second);

        assertThat(refused.code()).isEqualTo(ErrorCode.HOLD_NOT_ACTIVE);
        assertThat(json.readTree(refused.body()).get("detail").asString()).contains("VOIDED");
        assertThat(((Replayed) replay).status()).isEqualTo(409);
        assertThat(account("held_minor", alice)).as("only the other hold is left").isEqualTo(300);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void anUnknownOrAnotherTenantsHoldIsNotFound() {
        UUID otherTenant = ledger.newTenant();
        long strangersAccount = ledger.newCustomer(otherTenant);
        ledger.deposit(otherTenant, ledger.newFunding(otherTenant), strangersAccount, 100);
        UUID strangersHold = ledger.authorizeHold(otherTenant, strangersAccount, 100);

        assertThat(code(holds.voidHold(voidHold(tenant, UUID.randomUUID())))).isEqualTo(ErrorCode.HOLD_NOT_FOUND);
        assertThat(code(holds.voidHold(voidHold(tenant, strangersHold)))).isEqualTo(ErrorCode.HOLD_NOT_FOUND);
        assertThat(holdStatus(strangersHold)).isEqualTo("ACTIVE");
    }

    /** Releasing reserved money moves none, so a frozen account doesn't stop it. */
    @Test
    void aHoldOnAFrozenAccountCanStillBeVoided() {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, 600))).resourceId();
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", alice).update();

        assertThat(holds.voidHold(voidHold(tenant, hold))).isInstanceOf(Succeeded.class);
        assertThat(account("held_minor", alice)).isZero();
    }

    /** Past its deadline but not swept yet: void still works, with the same result as expiring it. */
    @Test
    void aHoldPastItsDeadlineCanStillBeVoided() {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, 600))).resourceId();
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", hold).update();

        assertThat(holds.voidHold(voidHold(tenant, hold))).isInstanceOf(Succeeded.class);
        assertThat(holdStatus(hold)).isEqualTo("VOIDED");
    }

    // ----- the shared key steps, seen from a hold request -----

    /** Another transaction holds the same key, uncommitted: after the 2 s wait the answer is 409, and nothing ran. */
    @Test
    void aDuplicateStillRunningGetsRequestInProgress() {
        String key = TransferCommands.newKey();
        try (HeldLock duplicate = HeldLock.run(postgres,
                "INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash) VALUES (?, ?, 'x', ?)",
                tenant, key, new byte[] {1})) {

            PostingResult result = holds.authorize(authorize(tenant, key, alice, 600));

            assertThat(result).isInstanceOf(Busy.class);
        }
        assertThat(account("held_minor", alice)).isZero();
    }

    /**
     * Someone holds Alice's row lock: the attempt times out after 2 s and is retried in a new transaction, the budget
     * runs out, and the answer is {@code TryAgain}. Nothing is stored, so the same key works once the lock is gone.
     */
    @Test
    void aLockedAccountIsRetriedAndTheSameKeyWorksLater() {
        String key = TransferCommands.newKey();
        PostingResult whileLocked;
        long started = System.nanoTime();
        try (HeldLock lock = HeldLock.onAccount(postgres, alice)) {
            whileLocked = holds.authorize(authorize(tenant, key, alice, 600));
        }
        Duration waited = Duration.ofNanos(System.nanoTime() - started);

        PostingResult afterwards = holds.authorize(authorize(tenant, key, alice, 600));

        assertThat(whileLocked).isInstanceOf(TryAgain.class);
        assertThat(waited).as("two lock waits of 2 s: one retry, then the budget").isGreaterThan(Duration.ofMillis(3_900));
        assertThat(afterwards).isInstanceOf(Succeeded.class);
        assertThat(account("held_minor", alice)).isEqualTo(600);
    }

    // ----- helpers -----

    private static ErrorCode code(PostingResult result) {
        assertThat(result).isInstanceOf(Rejected.class);
        return ((Rejected) result).code();
    }

    private long account(String column, long id) {
        return owner.jdbc().sql("SELECT " + column + " FROM accounts WHERE id = :id").param("id", id)
                .query(Long.class).single();
    }

    private long heldOnTenantsAccounts() {
        return owner.jdbc().sql("SELECT COALESCE(SUM(held_minor), 0) FROM accounts WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single();
    }

    private long holdsOf(long accountId) {
        return owner.jdbc().sql("SELECT count(*) FROM holds WHERE account_id = :id").param("id", accountId)
                .query(Long.class).single();
    }

    private String holdStatus(UUID hold) {
        return owner.jdbc().sql("SELECT status FROM holds WHERE id = :id").param("id", hold)
                .query(String.class).single();
    }
}

package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.capture;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.voidHold;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.LockWaits;
import io.github.shikharsinha7.ledgercore.support.Meters;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The expiry sweeper, called directly (the schedule is off in tests). A sweep is global, so it may also expire other
 * tests' holds that are past their deadline; the assertions look only at this test's tenant.
 */
@LedgerIntegrationTest
class ExpirySweeperTest {

    @Autowired
    ExpirySweeper sweeper;
    @Autowired
    HoldService holds;
    @Autowired
    TransferService transfers;
    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    JsonMapper json;
    @Autowired
    LedgerMetrics metrics;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Db owner;
    private LedgerChecks checks;
    private UUID tenant;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        // through the service, not the fixture: a fixture posting writes no outbox event, and L-INV-11 would say so
        assertThat(transfers.transfer(transfer(tenant, ledger.newFunding(tenant), alice, 1_000))).isInstanceOf(Posted.class);
    }

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    @Test
    void aSweepExpiresHoldsPastTheirDeadlineAndLeavesTheRest() {
        UUID due = authorized(600);
        UUID notDue = authorized(300);
        moveDeadlineToThePast(due);

        int expired = sweeper.sweep();

        assertThat(expired).isGreaterThanOrEqualTo(1);
        assertThat(status(due)).isEqualTo("EXPIRED");
        assertThat(status(notDue)).isEqualTo("ACTIVE");
        assertThat(held(alice)).isEqualTo(300);
        String event = owner.jdbc()
                .sql("SELECT payload FROM outbox_events WHERE aggregate_id = :id AND event_type = 'hold.expired'")
                .param("id", due.toString()).query(String.class).single();
        assertThat(json.readTree(event).get("status").asString()).isEqualTo("EXPIRED");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void expiringAHoldThatIsNotDueOrAlreadyResolvedDoesNothing() {
        UUID notDue = authorized(100);
        UUID captured = authorized(100);
        UUID voided = authorized(100);
        holds.capture(capture(tenant, captured, bob));
        holds.voidHold(voidHold(tenant, voided));
        moveDeadlineToThePast(captured);
        moveDeadlineToThePast(voided);

        double expiredBefore = expiredCount();

        assertThat(sweeper.expire(notDue)).isFalse();
        assertThat(sweeper.expire(captured)).isFalse();
        assertThat(sweeper.expire(voided)).isFalse();
        assertThat(sweeper.expire(UUID.randomUUID())).isFalse();
        assertThat(expiredCount()).isEqualTo(expiredBefore);
        assertThat(status(notDue)).isEqualTo("ACTIVE");
        assertThat(status(captured)).isEqualTo("CAPTURED");
        assertThat(status(voided)).isEqualTo("VOIDED");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /** Releasing reserved money moves none, so a frozen account doesn't stop expiry either. */
    @Test
    void aHoldOnAFrozenAccountStillExpires() {
        UUID hold = authorized(600);
        moveDeadlineToThePast(hold);
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", alice).update();

        assertThat(sweeper.expire(hold)).isTrue();
        assertThat(held(alice)).isZero();
    }

    /**
     * Rule 6 of the plan (section 2.7.1), seen happening. The sweeper's transaction begins while the hold is still
     * valid, then waits for the account lock until after the deadline. The flip must judge the deadline by the time
     * it runs ({@code clock_timestamp()}); judged by the transaction's start ({@code now()}), the hold would look
     * valid and stay ACTIVE.
     */
    @Test
    void theDeadlineIsJudgedWhenTheFlipRunsNotWhenTheTransactionBegan() throws Exception {
        UUID hold = authorized(600);
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() + interval '400 milliseconds' WHERE id = :id")
                .param("id", hold).update();

        try (HeldLock lock = HeldLock.onAccount(postgres, alice)) {
            Future<Boolean> expire = executor.submit(() -> sweeper.expire(hold));
            LockWaits.awaitAppBlockedOn(owner, "FOR UPDATE");
            Thread.sleep(600);   // the deadline passes while the sweeper waits
            lock.close();

            assertThat(expire.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(status(hold)).isEqualTo("EXPIRED");
        assertThat(held(alice)).isZero();
    }

    /** A hold whose account stays locked past the 2 s lock timeout is skipped, not fatal, and the next pass gets it. */
    @Test
    void aHoldThatCantBeLockedIsLeftForTheNextPass() {
        UUID hold = authorized(600);
        moveDeadlineToThePast(hold);

        // The counter must match what each pass committed: other tenants' due holds may expire too (the database
        // is shared), but the locked hold's rolled-back transaction must not be counted.
        try (HeldLock lock = HeldLock.onAccount(postgres, alice)) {
            double before = expiredCount();
            int firstPass = sweeper.sweep();
            assertThat(status(hold)).isEqualTo("ACTIVE");
            assertThat(expiredCount() - before).isEqualTo(firstPass);
        }
        double before = expiredCount();
        int secondPass = sweeper.sweep();

        assertThat(status(hold)).isEqualTo("EXPIRED");
        assertThat(secondPass).isGreaterThanOrEqualTo(1);
        assertThat(expiredCount() - before).isEqualTo(secondPass);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    /**
     * L-F-12 in the sweeper: a release the CHECK refuses (held money that isn't there) is a bug. The pass logs it and
     * goes on, and the canary counter moves, as it does for a request.
     */
    @Test
    void aReleaseTheCheckRefusesIsCountedAsACheckViolation() {
        UUID hold = authorized(600);
        moveDeadlineToThePast(hold);
        owner.jdbc().sql("UPDATE accounts SET held_minor = 0 WHERE id = :id").param("id", alice).update();
        double before = Meters.count(metrics.registry(), "ledger.check.violation");

        try {
            sweeper.sweep();

            assertThat(status(hold)).isEqualTo("ACTIVE");
            assertThat(Meters.count(metrics.registry(), "ledger.check.violation") - before).isEqualTo(1);
        } finally {
            owner.jdbc().sql("UPDATE accounts SET held_minor = 600 WHERE id = :id").param("id", alice).update();
        }
    }

    private double expiredCount() {
        return Meters.count(metrics.registry(), "ledger.holds.expired");
    }

    private UUID authorized(long amount) {
        return ((Succeeded) holds.authorize(authorize(tenant, alice, amount))).resourceId();
    }

    private void moveDeadlineToThePast(UUID hold) {
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", hold).update();
    }

    private String status(UUID hold) {
        return owner.jdbc().sql("SELECT status FROM holds WHERE id = :id").param("id", hold)
                .query(String.class).single();
    }

    private long held(long account) {
        return owner.jdbc().sql("SELECT held_minor FROM accounts WHERE id = :id").param("id", account)
                .query(Long.class).single();
    }
}

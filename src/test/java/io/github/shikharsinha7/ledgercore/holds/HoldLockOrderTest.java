package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.capture;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.voidHold;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.LockWaits;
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

/**
 * Hold requests and the expiry sweeper take their locks in the one order every path uses: accounts lowest id first,
 * the hold row after them. That order is what stops a capture, a void, the sweeper and a transfer from deadlocking
 * with each other.
 *
 * <p>How the test sees it, as in the transfer's {@code LockOrderTest}: another connection holds the account the
 * request must lock first, the request blocks there, and at that moment everything it should lock later must still be
 * free.
 */
@LedgerIntegrationTest
class HoldLockOrderTest {

    @Autowired
    HoldService holds;
    @Autowired
    ExpirySweeper sweeper;
    @Autowired
    PostgreSQLContainer postgres;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Db owner;
    private UUID tenant;
    private long lower;
    private long higher;

    @BeforeEach
    void twoAccountsTheHigherOneFunded() {
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        lower = ledger.newCustomer(tenant);
        higher = ledger.newCustomer(tenant);
        ledger.deposit(tenant, funding, higher, 1_000);
    }

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    /** The hold is on the higher id and the money goes to the lower: the lower is still locked first. */
    @Test
    void captureLocksTheLowerAccountFirstAndTheHoldLast() throws Exception {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, higher, 600))).resourceId();

        try (HeldLock lockOnLower = HeldLock.onAccount(postgres, lower)) {
            Future<PostingResult> capture = executor.submit(() -> holds.capture(capture(tenant, hold, lower)));
            LockWaits.awaitAppBlockedOn(owner, "FOR UPDATE");

            assertFree("SELECT id FROM accounts WHERE id = :id FOR UPDATE NOWAIT", higher,
                    "the hold's account, the higher id, is still free");
            assertFree("SELECT id FROM holds WHERE id = :id FOR UPDATE NOWAIT", hold, "the hold row is still free");

            lockOnLower.close();
            assertThat(capture.get(5, TimeUnit.SECONDS)).isInstanceOf(Succeeded.class);
        }
    }

    @Test
    void voidLocksTheAccountBeforeTheHold() throws Exception {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, higher, 600))).resourceId();

        try (HeldLock lockOnAccount = HeldLock.onAccount(postgres, higher)) {
            Future<PostingResult> voided = executor.submit(() -> holds.voidHold(voidHold(tenant, hold)));
            LockWaits.awaitAppBlockedOn(owner, "FOR UPDATE");

            assertFree("SELECT id FROM holds WHERE id = :id FOR UPDATE NOWAIT", hold, "the hold row is still free");

            lockOnAccount.close();
            assertThat(voided.get(5, TimeUnit.SECONDS)).isInstanceOf(Succeeded.class);
        }
    }

    /** The sweeper too: it locks the hold's account first, and changes the hold only once it has the account. */
    @Test
    void theSweeperLocksTheAccountBeforeTheHold() throws Exception {
        UUID hold = ((Succeeded) holds.authorize(authorize(tenant, higher, 600))).resourceId();
        owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", hold).update();

        try (HeldLock lockOnAccount = HeldLock.onAccount(postgres, higher)) {
            Future<Boolean> expired = executor.submit(() -> sweeper.expire(hold));
            LockWaits.awaitAppBlockedOn(owner, "FOR UPDATE");

            assertFree("SELECT id FROM holds WHERE id = :id FOR UPDATE NOWAIT", hold, "the hold row is still free");

            lockOnAccount.close();
            assertThat(expired.get(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void assertFree(String lockNowait, Object id, String why) {
        assertThatCode(() -> owner.rolledBack(tx -> tx.sql(lockNowait).param("id", id).query(Object.class).single()))
                .as(why).doesNotThrowAnyException();
    }
}

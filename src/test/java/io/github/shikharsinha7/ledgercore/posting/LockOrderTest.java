package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A transfer locks its accounts lowest id first, whichever direction the money goes. That single order is what stops
 * A→B and B→A from deadlocking: neither can hold the account the other is waiting for.
 *
 * <p>How the test sees the order: another connection holds the lower-id account. A transfer from the higher id to the
 * lower id starts and blocks. At that moment the higher-id account must still be free. A transfer that locked in
 * request order (source first) would already be holding it.
 */
@LedgerIntegrationTest
class LockOrderTest {

    @Autowired
    TransferService transfers;

    @Autowired
    PostgreSQLContainer postgres;

    @Test
    void locksTheLowerIdFirstEvenWhenMoneyMovesTheOtherWay() throws Exception {
        Db owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        long lower = ledger.newCustomer(tenant);
        long higher = ledger.newCustomer(tenant);
        assertThat(transfers.transfer(transfer(tenant, funding, higher, 1_000))).isInstanceOf(Posted.class);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (HeldLock lockOnLower = HeldLock.onAccount(postgres, lower)) {
            Future<PostingResult> transfer = executor.submit(() -> transfers.transfer(transfer(tenant, higher, lower, 100)));
            waitUntilTheTransferIsWaitingForALock(owner);

            assertThatCode(() -> owner.rolledBack(tx -> tx.sql("SELECT id FROM accounts WHERE id = :id FOR UPDATE NOWAIT")
                    .param("id", higher).query(Long.class).single()))
                    .as("the higher-id account is still free while the transfer waits for the lower one")
                    .doesNotThrowAnyException();

            lockOnLower.close();   // the other client finishes; the transfer can go on
            assertThat(transfer.get(5, TimeUnit.SECONDS)).isInstanceOf(Posted.class);
        } finally {
            executor.shutdownNow();
        }
        assertThat(ledger.balance(lower)).isEqualTo(100);
    }

    /** Polls pg_stat_activity until the app's connection is blocked on a row lock. Must happen well inside 2 s. */
    private static void waitUntilTheTransferIsWaitingForALock(Db owner) throws InterruptedException {
        Instant giveUp = Instant.now().plus(Duration.ofMillis(1_500));
        while (Instant.now().isBefore(giveUp)) {
            long waiting = owner.jdbc().sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE usename = 'ledger_app' AND wait_event_type = 'Lock' AND query LIKE '%FOR UPDATE%'
                            """)
                    .query(Long.class).single();
            if (waiting == 1) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the transfer never started waiting for the lock on the lower-id account");
    }
}

package io.github.shikharsinha7.ledgercore.support;

import java.time.Duration;
import java.time.Instant;

/** Waits until the app's connection is blocked on a lock, as seen in pg_stat_activity (read as the owner). */
public final class LockWaits {

    private LockWaits() {
    }

    /**
     * Returns once one ledger_app connection is waiting for a lock while running a statement that contains
     * {@code statementFragment}. Gives up after 1.5 s, well inside the app's 2 s {@code lock_timeout}.
     */
    public static void awaitAppBlockedOn(Db owner, String statementFragment) throws InterruptedException {
        Instant giveUp = Instant.now().plus(Duration.ofMillis(1_500));
        while (Instant.now().isBefore(giveUp)) {
            long waiting = owner.jdbc().sql("""
                            SELECT count(*) FROM pg_stat_activity
                            WHERE usename = 'ledger_app' AND wait_event_type = 'Lock'
                              AND query LIKE '%' || :fragment || '%'
                            """)
                    .param("fragment", statementFragment)
                    .query(Long.class).single();
            if (waiting == 1) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the app never started waiting for a lock in a statement containing: "
                + statementFragment);
    }
}

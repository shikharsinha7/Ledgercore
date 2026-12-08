package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.support.HoldCommands.authorize;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.capture;
import static io.github.shikharsinha7.ledgercore.support.HoldCommands.voidHold;
import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * L-INV-10 and L-F-13: capture, void and expiry race for one hold, 150 rounds, through the real service and sweeper.
 *
 * <p>Each round authorizes a hold that expires 25 ms later. Three threads start together, each waits a random 0 to
 * 100 ms, then one captures, one voids and one expires. So the winner really varies: a capture that goes first before
 * the deadline wins, an expiry that goes first after it wins, and otherwise the void wins (it has no time condition).
 * Every round must have exactly one winner, and every loser one of the answers a loser may get. Afterwards nothing may
 * be left reserved, the ledger must be consistent, and each of the three must have won at least once: a test where
 * one of them can never win isn't testing a race. (The reference's first version of its race test compared deadlines
 * with {@code now()}, and expiry could never win.)
 */
@LedgerIntegrationTest
class HoldRaceTest {

    static final int ROUNDS = 150;
    static final int HOLD = 500;

    @Autowired
    HoldService holds;
    @Autowired
    TransferService transfers;
    @Autowired
    ExpirySweeper sweeper;
    @Autowired
    PostgreSQLContainer postgres;

    @Test
    void captureVoidAndExpiryRacingForOneHoldHaveExactlyOneWinnerEveryRound() throws Exception {
        Db owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long alice = ledger.newCustomer(tenant);
        long bob = ledger.newCustomer(tenant);
        // through the service, not the fixture: a fixture posting writes no outbox event, and L-INV-11 would say so
        assertThat(transfers.transfer(transfer(tenant, ledger.newFunding(tenant), alice, 1_000_000))).isInstanceOf(Posted.class);
        long seed = ThreadLocalRandom.current().nextLong();
        Random random = new Random(seed);
        Map<String, Integer> wins = new TreeMap<>(Map.of("capture", 0, "void", 0, "expire", 0));

        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                UUID hold = ((Succeeded) holds.authorize(authorize(tenant, alice, HOLD))).resourceId();
                owner.jdbc().sql("UPDATE holds SET expires_at = clock_timestamp() + interval '25 milliseconds' WHERE id = :id")
                        .param("id", hold).update();
                int[] delays = {random.nextInt(100), random.nextInt(100), random.nextInt(100)};
                CyclicBarrier start = new CyclicBarrier(3);

                Future<String> capture = threads.submit(racer(start, delays[0],
                        () -> answer(holds.capture(capture(tenant, hold, bob)))));
                Future<String> voided = threads.submit(racer(start, delays[1],
                        () -> answer(holds.voidHold(voidHold(tenant, hold)))));
                Future<String> expire = threads.submit(racer(start, delays[2],
                        () -> sweeper.expire(hold) ? "WON" : "nothing to expire"));
                Map<String, String> answers = Map.of("capture", capture.get(10, TimeUnit.SECONDS),
                        "void", voided.get(10, TimeUnit.SECONDS), "expire", expire.get(10, TimeUnit.SECONDS));

                String about = "round " + round + " (seed " + seed + ", delays capture/void/expire "
                        + delays[0] + "/" + delays[1] + "/" + delays[2] + " ms): " + new TreeMap<>(answers);
                List<String> winners = answers.entrySet().stream().filter(e -> e.getValue().equals("WON"))
                        .map(Map.Entry::getKey).toList();
                assertThat(winners).as(about).hasSize(1);
                assertThat(answers.get("capture")).as(about).isIn("WON", "HOLD_NOT_ACTIVE", "HOLD_EXPIRED");
                assertThat(answers.get("void")).as(about).isIn("WON", "HOLD_NOT_ACTIVE");
                assertThat(answers.get("expire")).as(about).isIn("WON", "nothing to expire");
                wins.merge(winners.getFirst(), 1, Integer::sum);
            }
        } finally {
            threads.shutdownNow();
        }
        System.out.println("hold race: " + ROUNDS + " rounds, seed " + seed + ", wins " + wins);

        assertThat(owner.jdbc().sql("SELECT held_minor FROM accounts WHERE id = :id").param("id", alice)
                .query(Long.class).single()).as("every hold ended, so nothing is reserved").isZero();
        assertThat(ledger.balance(bob)).as("paid once per captured hold").isEqualTo((long) HOLD * wins.get("capture"));
        record Count(String status, int n) {}
        Map<String, Integer> statuses = new TreeMap<>();
        owner.jdbc().sql("SELECT status, count(*) AS n FROM holds WHERE tenant_id = :t GROUP BY status")
                .param("t", tenant).query(Count.class).list().forEach(c -> statuses.put(c.status(), c.n()));
        assertThat(statuses).isEqualTo(Map.of("CAPTURED", wins.get("capture"), "VOIDED", wins.get("void"),
                "EXPIRED", wins.get("expire")));
        assertThat(new LedgerChecks(owner).inconsistencies(tenant)).isEmpty();
        assertThat(wins.values()).as("each of the three won some rounds, seed " + seed).allMatch(n -> n > 0);
    }

    /** Waits for the other two racers, then for its own delay, then runs. */
    private static Callable<String> racer(CyclicBarrier start, int delayMillis, Callable<String> action) {
        return () -> {
            start.await(5, TimeUnit.SECONDS);
            Thread.sleep(delayMillis);
            return action.call();
        };
    }

    /** "WON" for a success, the code for a refusal; anything else (a TryAgain, say) is shown as it is and fails. */
    private static String answer(PostingResult result) {
        return switch (result) {
            case Succeeded succeeded -> "WON";
            case Rejected rejected -> rejected.code().name();
            default -> result.toString();
        };
    }

}

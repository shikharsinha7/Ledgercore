package io.github.shikharsinha7.ledgercore.invariants;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;

import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * The requests of one run, all drawn from one seed before anything is sent, so the same seed gives the same requests.
 * (Not the same interleaving: that is up to the threads.)
 *
 * <p>Like a real client population, it repeats itself. 15% of requests are exact copies of a recent request, as a
 * client retrying would send; 3% reuse a recent key with a different amount, a client bug; 1% send money from an
 * account to itself. A copy can arrive while its original is still running, or long after.
 *
 * <p>Every request carries {@code key:<its key>} as its description, which is stored on the transaction, so the
 * checker can see directly whether any key posted twice.
 */
final class Workload {

    static final double DUPLICATES = 0.15;
    static final double MISMATCHES = 0.03;
    static final double SAME_ACCOUNT = 0.01;
    /** Copies and mismatches pick from this many of the most recent new requests. */
    private static final int RECENT = 32;

    enum Kind {
        /** A new key. */
        NEW,
        /** A new key, from an account to itself. */
        SAME_ACCOUNT,
        /** A recent request again, exactly. */
        DUPLICATE,
        /** A recent request's key with a different amount. */
        MISMATCH
    }

    record Operation(int index, Kind kind, TransferCommand command) {
    }

    private Workload() {
    }

    static List<Operation> generate(UUID tenant, List<Long> customers, Profile profile, int count, long seed) {
        Random random = new Random(seed);
        List<Operation> operations = new ArrayList<>(count);
        List<TransferCommand> recent = new ArrayList<>(RECENT);
        for (int i = 0; i < count; i++) {
            double roll = random.nextDouble();
            if (!recent.isEmpty() && roll < DUPLICATES) {
                operations.add(new Operation(i, Kind.DUPLICATE, recent.get(random.nextInt(recent.size()))));
            } else if (!recent.isEmpty() && roll < DUPLICATES + MISMATCHES) {
                TransferCommand original = recent.get(random.nextInt(recent.size()));
                long otherAmount = original.amountMinor() % profile.maxAmount + 1;   // never the original amount
                operations.add(new Operation(i, Kind.MISMATCH, request(tenant, original.idempotencyKey(),
                        original.fromAccountId(), original.toAccountId(), otherAmount)));
            } else if (roll < DUPLICATES + MISMATCHES + SAME_ACCOUNT) {
                long account = customers.get(random.nextInt(customers.size()));
                operations.add(new Operation(i, Kind.SAME_ACCOUNT, request(tenant, "k" + i, account, account,
                        amount(random, profile))));
            } else {
                long[] pair = pair(random, customers, profile);
                TransferCommand command = request(tenant, "k" + i, pair[0], pair[1], amount(random, profile));
                operations.add(new Operation(i, Kind.NEW, command));
                if (recent.size() == RECENT) {
                    recent.removeFirst();
                }
                recent.add(command);
            }
        }
        return operations;
    }

    /** Two different customers. With probability {@code hotShare}, one of them is the hot account (the first). */
    private static long[] pair(Random random, List<Long> customers, Profile profile) {
        int n = customers.size();
        if (random.nextDouble() < profile.hotShare) {
            long hot = customers.getFirst();
            long other = customers.get(1 + random.nextInt(n - 1));
            return random.nextBoolean() ? new long[] {hot, other} : new long[] {other, hot};
        }
        int a = random.nextInt(n);
        int b = (a + 1 + random.nextInt(n - 1)) % n;
        return new long[] {customers.get(a), customers.get(b)};
    }

    private static long amount(Random random, Profile profile) {
        return 1 + random.nextLong(profile.maxAmount);
    }

    private static TransferCommand request(UUID tenant, String key, long from, long to, long amount) {
        return transfer(tenant, key, from, to, amount, LedgerFixtures.INR, InvariantChecker.KEY_TAG + key);
    }
}

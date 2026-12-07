package io.github.shikharsinha7.ledgercore.invariants;

/**
 * The shapes of traffic the randomized suite runs. Every customer starts with the same balance; transfers move money
 * between customers only, so the customer total must come out exactly where it started.
 */
public enum Profile {

    /** Any two of 200 customers, plenty of money: the everyday case. */
    UNIFORM(200, 1_000_000, 1_000, 0.0, 10_000),

    /** Half of all transfers touch one account, to or from it: one row everybody fights over. */
    HOT(200, 1_000_000, 1_000, 0.5, 10_000),

    /**
     * 10 customers with 1,000 each, amounts up to 400, half the traffic on one account: the funds check decides
     * something on almost every request. With plenty of money it never has to, and a broken funds check survives.
     */
    SCARCE(10, 1_000, 400, 0.5, 10_000);

    /** How many customer accounts; the first is the hot one. */
    final int customers;
    /** Each customer's balance before the run. */
    final long startBalance;
    /** Amounts are drawn from 1 to this. */
    final long maxAmount;
    /** The share of new transfers that have the hot account on one side. */
    final double hotShare;
    /** Requests per run unless {@code -Dinvariant.operations} says otherwise. */
    final int operations;

    Profile(int customers, long startBalance, long maxAmount, double hotShare, int operations) {
        this.customers = customers;
        this.startBalance = startBalance;
        this.maxAmount = maxAmount;
        this.hotShare = hotShare;
        this.operations = operations;
    }
}

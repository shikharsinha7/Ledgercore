package io.github.shikharsinha7.ledgercore.domain;

import java.util.regex.Pattern;

/**
 * Rules for amounts and currencies. Money is always a whole number of minor units (paise, cents) in a {@code long},
 * next to a three-letter currency code: ₹10.50 is {@code 1050} INR.
 */
public final class Money {

    /** A request moves at least one minor unit. */
    public static final long MIN_AMOUNT_MINOR = 1;

    /**
     * And at most 10^12 minor units (₹10 billion). Far below where a {@code long} balance could overflow, and below
     * 2^53, where a JavaScript client would start to lose precision reading the number.
     */
    public static final long MAX_AMOUNT_MINOR = 1_000_000_000_000L;

    /** Three capital letters, as in ISO 4217 (INR, USD). The same rule as the CHECK on {@code accounts.currency}. */
    public static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private Money() {
    }
}

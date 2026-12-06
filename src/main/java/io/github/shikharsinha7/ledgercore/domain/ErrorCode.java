package io.github.shikharsinha7.ledgercore.domain;

/**
 * The stable error codes clients branch on, each with its HTTP status. They appear as the {@code code} field of an
 * {@code application/problem+json} body (see {@link Problem}). The table in docs/design.md, section 6, says which are
 * stored for replay.
 */
public enum ErrorCode {

    /** The account doesn't exist, or belongs to another tenant: the two look the same on purpose. */
    ACCOUNT_NOT_FOUND(404),
    /** The source account's available money (balance minus held) is less than the amount. */
    INSUFFICIENT_FUNDS(422),
    /** An account's currency differs from the transfer's. LedgerCore never converts currencies. */
    CURRENCY_MISMATCH(422),
    /** One of the accounts is FROZEN or CLOSED. */
    ACCOUNT_NOT_ACTIVE(422),
    /** The source and destination are the same account. */
    SAME_ACCOUNT(422);

    private final int httpStatus;

    ErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}

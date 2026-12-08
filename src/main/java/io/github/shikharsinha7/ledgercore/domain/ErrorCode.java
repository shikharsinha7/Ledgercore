package io.github.shikharsinha7.ledgercore.domain;

/**
 * The stable error codes clients branch on, each with its HTTP status. They appear as the {@code code} field of an
 * {@code application/problem+json} body (see {@link Problem}). The table in docs/design.md, section 6, says which are
 * stored for replay: only the business rejections, because only they are a decision about the request itself.
 */
public enum ErrorCode {

    // ----- 400: the request itself is invalid. Nothing happened, nothing is stored. -----

    /** A money-moving POST came without an {@code Idempotency-Key} header. */
    MISSING_IDEMPOTENCY_KEY(400),
    /** Malformed JSON, an unknown field, a value of the wrong type or format. */
    INVALID_REQUEST(400),
    /** {@code amount_minor} is missing, not a whole number, or outside 1 to 10^12. */
    INVALID_AMOUNT(400),

    /**
     * No valid tenant (until API keys arrive: a missing, malformed or unknown {@code X-Tenant-Id}), or, on
     * {@code /admin}, no valid admin token.
     */
    UNAUTHENTICATED(401),

    // ----- business rejections: stored with the key and replayed -----

    /** The account doesn't exist, or belongs to another tenant: the two look the same on purpose. */
    ACCOUNT_NOT_FOUND(404),
    /** The hold doesn't exist, or belongs to another tenant. */
    HOLD_NOT_FOUND(404),
    /** The transaction doesn't exist, or belongs to another tenant. */
    TRANSACTION_NOT_FOUND(404),
    /** Admin: no reconciliation run has this id. */
    RECONCILIATION_RUN_NOT_FOUND(404),
    /** The source account's available money (balance minus held) is less than the amount. */
    INSUFFICIENT_FUNDS(422),
    /** An account's currency differs from the transfer's. LedgerCore never converts currencies. */
    CURRENCY_MISMATCH(422),
    /** One of the accounts is FROZEN or CLOSED. */
    ACCOUNT_NOT_ACTIVE(422),
    /** The source and destination are the same account. */
    SAME_ACCOUNT(422),
    /** The hold was already captured, voided or expired: a hold ends exactly once. */
    HOLD_NOT_ACTIVE(409),
    /** The hold is past its deadline (by the database clock), so it can't be captured; only released. */
    HOLD_EXPIRED(409),
    /** A capture asked for more than the hold reserved. */
    AMOUNT_EXCEEDS_HOLD(422),
    /** The transaction has been reversed already: a transaction is reversed at most once. */
    ALREADY_REVERSED(409),
    /** The transaction is itself a reversal. To move the money again, post a new transfer. */
    NOT_REVERSIBLE(422),

    // ----- answers about the key or the moment, never stored -----

    /** A request with this key was still running after a 2 s wait. Retry later with the same key. */
    REQUEST_IN_PROGRESS(409),
    /** This {@code Idempotency-Key} was used before for a different request. */
    IDEMPOTENCY_KEY_REUSED(422),
    /** Account creation: the tenant already has an account with this {@code external_ref}. */
    EXTERNAL_REF_TAKEN(409),
    /** Webhook registration: the tenant already has an endpoint with this URL. */
    WEBHOOK_URL_TAKEN(409),
    /** A bug, including a CHECK violation: the database caught a rule the code should have enforced. */
    INTERNAL(500),
    /** The database couldn't do it now (retries ran out, a timeout, no connection). Retry with the same key. */
    TRY_AGAIN(503);

    private final int httpStatus;

    ErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}

package io.github.shikharsinha7.ledgercore.domain;

/**
 * The {@code kind} column of {@code transactions}. A transfer's kind is derived from its accounts, never sent by the
 * client: money leaving a system account (one with {@code allow_negative}) is entering the ledger, and money going
 * into one is leaving it. A capture is always {@code HOLD_CAPTURE}, a reversal always {@code REVERSAL}.
 */
public enum TransactionKind {

    TRANSFER,
    DEPOSIT,
    WITHDRAWAL,
    /** Charges a hold: moves the captured amount from the hold's account to another, and ends the hold. */
    HOLD_CAPTURE,
    /** Undoes another transaction with entries that negate it. Never reversed itself. */
    REVERSAL;

    /**
     * System account to customer is a DEPOSIT, customer to system account a WITHDRAWAL, anything else a TRANSFER.
     * (Between two system accounts no money enters or leaves the ledger, so that's a TRANSFER too.)
     */
    public static TransactionKind ofTransfer(boolean fromIsSystemAccount, boolean toIsSystemAccount) {
        if (fromIsSystemAccount && !toIsSystemAccount) {
            return DEPOSIT;
        }
        if (!fromIsSystemAccount && toIsSystemAccount) {
            return WITHDRAWAL;
        }
        return TRANSFER;
    }
}

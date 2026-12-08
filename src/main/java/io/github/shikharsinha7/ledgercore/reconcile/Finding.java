package io.github.shikharsinha7.ledgercore.reconcile;

import java.util.UUID;

/**
 * One thing reconciliation found wrong: a {@code reconciliation_exceptions} row.
 *
 * @param kind          which check found it ({@code BALANCE_MISMATCH}, {@code CHAIN_BREAK}, ...)
 * @param accountId     the account it's about, or null
 * @param transactionId the transaction it's about, or null
 * @param storedValue   what the ledger has stored (a balance, a version), or null
 * @param derivedValue  what it should be, worked out from the journal, or null
 */
public record Finding(String kind, Long accountId, UUID transactionId, Long storedValue, Long derivedValue,
                      String detail) {
}

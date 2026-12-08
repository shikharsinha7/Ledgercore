package io.github.shikharsinha7.ledgercore.holds;

import java.time.Instant;
import java.util.UUID;

/**
 * A {@code holds} row as the hold code reads it.
 *
 * @param status        ACTIVE, CAPTURED, VOIDED or EXPIRED. Only ACTIVE can change, and only once
 * @param capturedMinor how much was captured; null unless CAPTURED
 * @param expiresAt     after this moment (by the database clock) the hold can't be captured, and the sweeper may
 *                      expire it
 */
public record HoldRow(UUID id, long accountId, String currency, long amountMinor, String status, Long capturedMinor,
                      Instant expiresAt) {

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}

package io.github.shikharsinha7.ledgercore.holds;

import io.github.shikharsinha7.ledgercore.posting.KeyedRequest;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;

/**
 * A request to charge a hold: move money from the hold's account to {@code toAccountId}.
 *
 * @param amountMinor how much to charge, at most the hold's amount; null to charge the whole hold
 */
public record CaptureHold(UUID tenantId, String idempotencyKey, UUID holdId, long toAccountId, Long amountMinor) {

    public KeyedRequest keyed() {
        return new KeyedRequest(tenantId, idempotencyKey, RequestHasher.HOLD_CAPTURE,
                RequestHasher.captureHold(holdId, toAccountId, amountMinor));
    }
}

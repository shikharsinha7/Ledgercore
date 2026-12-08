package io.github.shikharsinha7.ledgercore.holds;

import io.github.shikharsinha7.ledgercore.posting.KeyedRequest;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;

/** A request to release a hold without charging it. */
public record VoidHold(UUID tenantId, String idempotencyKey, UUID holdId) {

    public KeyedRequest keyed() {
        return new KeyedRequest(tenantId, idempotencyKey, RequestHasher.HOLD_VOID, RequestHasher.voidHold(holdId));
    }
}

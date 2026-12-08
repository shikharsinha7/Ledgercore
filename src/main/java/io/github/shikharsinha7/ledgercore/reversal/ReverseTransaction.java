package io.github.shikharsinha7.ledgercore.reversal;

import io.github.shikharsinha7.ledgercore.posting.KeyedRequest;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;

/**
 * A request to undo a posted transaction with a new one that negates it.
 *
 * @param description optional free text for the reversal; null if absent
 */
public record ReverseTransaction(UUID tenantId, String idempotencyKey, UUID originalId, String description) {

    public KeyedRequest keyed() {
        return new KeyedRequest(tenantId, idempotencyKey, RequestHasher.REVERSE,
                RequestHasher.reverse(originalId, description));
    }
}

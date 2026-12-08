package io.github.shikharsinha7.ledgercore.holds;

import io.github.shikharsinha7.ledgercore.posting.KeyedRequest;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;

/**
 * A request to reserve {@code amountMinor} on one of the tenant's accounts for {@code expiresInSeconds}. The API
 * builds it after validating the input (amount and expiry in range, currency format).
 */
public record AuthorizeHold(UUID tenantId, String idempotencyKey, long accountId, long amountMinor, String currency,
                            long expiresInSeconds) {

    /** The key, and the hash of exactly these values. */
    public KeyedRequest keyed() {
        return new KeyedRequest(tenantId, idempotencyKey, RequestHasher.HOLDS,
                RequestHasher.authorizeHold(accountId, amountMinor, currency, expiresInSeconds));
    }
}

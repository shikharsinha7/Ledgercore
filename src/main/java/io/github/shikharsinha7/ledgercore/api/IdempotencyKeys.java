package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.MISSING_IDEMPOTENCY_KEY;

/**
 * The {@code Idempotency-Key} header, which every money-moving POST requires: transfers, holds, captures, voids and
 * reversals. Checked before anything else touches the database, so a missing or oversized key is a {@code 400} that
 * stores nothing.
 */
final class IdempotencyKeys {

    static final int MAX_KEY_LENGTH = 255;

    private IdempotencyKeys() {
    }

    static void require(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isEmpty()) {
            throw new ApiException(MISSING_IDEMPOTENCY_KEY,
                    "send an Idempotency-Key header (a UUID works): it makes retrying this request safe");
        }
        if (idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw new ApiException(INVALID_REQUEST, "Idempotency-Key must be 1 to " + MAX_KEY_LENGTH + " characters");
        }
    }
}

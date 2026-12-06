package io.github.shikharsinha7.ledgercore.posting;

import java.util.UUID;

/**
 * One request to move money: {@code amountMinor} from one account to another, both of the tenant's. The API builds it
 * after validating the input (amount in range, currency format), so the posting code can trust those.
 *
 * @param idempotencyKey the client's {@code Idempotency-Key}: one key, at most one effect, always the same answer
 * @param requestHash    SHA-256 of the request ({@link RequestHasher}), stored with the key to tell a retry of the same
 *                       request from a key reused for a different one
 * @param description    optional free text, stored on the transaction; {@code null} if absent
 */
public record TransferCommand(UUID tenantId, String idempotencyKey, byte[] requestHash, long fromAccountId,
                              long toAccountId, long amountMinor, String currency, String description) {
}

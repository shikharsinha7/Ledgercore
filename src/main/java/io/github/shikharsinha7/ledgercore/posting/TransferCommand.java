package io.github.shikharsinha7.ledgercore.posting;

import java.util.UUID;

/**
 * One request to move money: {@code amountMinor} from one account to another, both of the tenant's. The API builds it
 * after validating the input (amount in range, currency format), so the posting code can trust those.
 *
 * @param description optional free text, stored on the transaction; {@code null} if absent
 */
public record TransferCommand(UUID tenantId, long fromAccountId, long toAccountId, long amountMinor, String currency,
                              String description) {
}

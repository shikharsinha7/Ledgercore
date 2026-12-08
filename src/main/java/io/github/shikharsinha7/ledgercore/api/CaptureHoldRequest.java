package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_AMOUNT;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.domain.Money;
import io.github.shikharsinha7.ledgercore.holds.CaptureHold;
import java.util.Set;
import java.util.UUID;

/**
 * The body of {@code POST /v1/holds/{id}/capture}:
 * <pre>{"to_account_id": 3, "amount_minor": 30000}</pre>
 * {@code amount_minor} is optional: without it the whole hold is captured. Whether the amount fits the hold depends on
 * the hold, so that's checked (and the answer stored) by the service, not here.
 *
 * @param amountMinor null when the body leaves it out
 */
public record CaptureHoldRequest(long toAccountId, Long amountMinor) {

    private static final Set<String> FIELDS = Set.of("to_account_id", "amount_minor");

    public static CaptureHoldRequest parse(String body) {
        JsonBody json = JsonBody.parse(body, FIELDS);

        Long amount = null;
        if (json.has("amount_minor")) {
            amount = json.requiredLong("amount_minor", INVALID_AMOUNT, "a whole number of minor units from 1 to 10^12");
            if (amount < Money.MIN_AMOUNT_MINOR || amount > Money.MAX_AMOUNT_MINOR) {
                throw new ApiException(INVALID_AMOUNT,
                        "amount_minor must be a whole number of minor units from 1 to 10^12");
            }
        }
        long to = json.requiredLong("to_account_id", INVALID_REQUEST, "a positive whole number");
        if (to < 1) {
            throw new ApiException(INVALID_REQUEST, "to_account_id must be a positive whole number");
        }
        return new CaptureHoldRequest(to, amount);
    }

    public CaptureHold toCommand(UUID tenantId, String idempotencyKey, UUID holdId) {
        return new CaptureHold(tenantId, idempotencyKey, holdId, toAccountId, amountMinor);
    }
}

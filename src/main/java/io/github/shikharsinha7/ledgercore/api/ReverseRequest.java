package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.reversal.ReverseTransaction;
import java.util.Set;
import java.util.UUID;

/**
 * The body of {@code POST /v1/transactions/{id}/reverse}, which may be left out:
 * <pre>{"description": "refund: order cancelled"}</pre>
 */
public record ReverseRequest(String description) {

    private static final Set<String> FIELDS = Set.of("description");

    /** No body, or a blank one, is a reversal without a description. */
    public static ReverseRequest parse(String body) {
        if (body == null || body.isBlank()) {
            return new ReverseRequest(null);
        }
        String description = JsonBody.parse(body, FIELDS).optionalString("description", "a string");
        if (description != null && description.length() > TransferRequest.MAX_DESCRIPTION_LENGTH) {
            throw new ApiException(INVALID_REQUEST,
                    "description must be at most " + TransferRequest.MAX_DESCRIPTION_LENGTH + " characters");
        }
        return new ReverseRequest(description);
    }

    public ReverseTransaction toCommand(UUID tenantId, String idempotencyKey, UUID originalId) {
        return new ReverseTransaction(tenantId, idempotencyKey, originalId, description);
    }
}

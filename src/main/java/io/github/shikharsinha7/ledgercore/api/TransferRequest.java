package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_AMOUNT;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.domain.Money;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.Set;
import java.util.UUID;

/**
 * The body of {@code POST /v1/transfers}, parsed and validated:
 * <pre>{"from_account_id": 2, "to_account_id": 3, "amount_minor": 30000, "currency": "INR", "description": "rent"}</pre>
 * {@code description} is optional; nothing else is allowed. Everything checked here is about the request alone, so a
 * failure is a {@code 400} and nothing is stored. Rules that depend on the accounts are the posting code's.
 */
public record TransferRequest(long fromAccountId, long toAccountId, long amountMinor, String currency,
                              String description) {

    static final int MAX_DESCRIPTION_LENGTH = 500;

    private static final Set<String> FIELDS =
            Set.of("from_account_id", "to_account_id", "amount_minor", "currency", "description");

    public static TransferRequest parse(String body) {
        JsonBody json = JsonBody.parse(body, FIELDS);

        long amount = json.requiredLong("amount_minor", INVALID_AMOUNT, "a whole number of minor units from 1 to 10^12");
        if (amount < Money.MIN_AMOUNT_MINOR || amount > Money.MAX_AMOUNT_MINOR) {
            throw new ApiException(INVALID_AMOUNT, "amount_minor must be a whole number of minor units from 1 to 10^12");
        }
        long from = accountId(json, "from_account_id");
        long to = accountId(json, "to_account_id");
        String currency = json.requiredString("currency", "three capital letters, like INR");
        if (!Money.CURRENCY.matcher(currency).matches()) {
            throw new ApiException(INVALID_REQUEST, "currency must be three capital letters, like INR");
        }
        String description = json.optionalString("description", "a string");
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new ApiException(INVALID_REQUEST, "description must be at most " + MAX_DESCRIPTION_LENGTH + " characters");
        }
        return new TransferRequest(from, to, amount, currency, description);
    }

    /** The command for the posting code, with the hash of exactly these values. */
    public TransferCommand toCommand(UUID tenantId, String idempotencyKey) {
        byte[] hash = RequestHasher.transfer(fromAccountId, toAccountId, amountMinor, currency, description);
        return new TransferCommand(tenantId, idempotencyKey, hash, fromAccountId, toAccountId, amountMinor, currency,
                description);
    }

    private static long accountId(JsonBody json, String field) {
        long id = json.requiredLong(field, INVALID_REQUEST, "a positive whole number");
        if (id < 1) {
            throw new ApiException(INVALID_REQUEST, field + " must be a positive whole number");
        }
        return id;
    }
}

package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_AMOUNT;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.domain.Money;
import io.github.shikharsinha7.ledgercore.holds.AuthorizeHold;
import java.util.Set;
import java.util.UUID;

/**
 * The body of {@code POST /v1/holds}, parsed and validated with the same strict rules as a transfer:
 * <pre>{"account_id": 2, "amount_minor": 50000, "currency": "INR", "expires_in_seconds": 3600}</pre>
 * All four fields are required. A hold lasts from one minute to seven days.
 */
public record AuthorizeHoldRequest(long accountId, long amountMinor, String currency, long expiresInSeconds) {

    static final long MIN_EXPIRES_IN_SECONDS = 60;
    static final long MAX_EXPIRES_IN_SECONDS = 604_800;

    private static final Set<String> FIELDS = Set.of("account_id", "amount_minor", "currency", "expires_in_seconds");

    public static AuthorizeHoldRequest parse(String body) {
        JsonBody json = JsonBody.parse(body, FIELDS);

        long amount = json.requiredLong("amount_minor", INVALID_AMOUNT, "a whole number of minor units from 1 to 10^12");
        if (amount < Money.MIN_AMOUNT_MINOR || amount > Money.MAX_AMOUNT_MINOR) {
            throw new ApiException(INVALID_AMOUNT, "amount_minor must be a whole number of minor units from 1 to 10^12");
        }
        long account = json.requiredLong("account_id", INVALID_REQUEST, "a positive whole number");
        if (account < 1) {
            throw new ApiException(INVALID_REQUEST, "account_id must be a positive whole number");
        }
        String currency = json.requiredString("currency", "three capital letters, like INR");
        if (!Money.CURRENCY.matcher(currency).matches()) {
            throw new ApiException(INVALID_REQUEST, "currency must be three capital letters, like INR");
        }
        String rule = "a whole number of seconds from " + MIN_EXPIRES_IN_SECONDS + " to " + MAX_EXPIRES_IN_SECONDS;
        long expiresIn = json.requiredLong("expires_in_seconds", INVALID_REQUEST, rule);
        if (expiresIn < MIN_EXPIRES_IN_SECONDS || expiresIn > MAX_EXPIRES_IN_SECONDS) {
            throw new ApiException(INVALID_REQUEST, "expires_in_seconds must be " + rule);
        }
        return new AuthorizeHoldRequest(account, amount, currency, expiresIn);
    }

    public AuthorizeHold toCommand(UUID tenantId, String idempotencyKey) {
        return new AuthorizeHold(tenantId, idempotencyKey, accountId, amountMinor, currency, expiresInSeconds);
    }
}

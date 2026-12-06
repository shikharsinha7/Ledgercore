package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.domain.Money;
import java.util.Set;

/**
 * The body of {@code POST /v1/accounts}: {@code {"currency": "INR", "external_ref": "cust-42"}}.
 *
 * <p>{@code external_ref} is optional: the client's own id for the account, unique per tenant. {@code allow_negative}
 * is accepted only as {@code false}: system accounts, which may go negative, are created by an admin script running
 * as the database owner, never through the API.
 */
public record CreateAccountRequest(String currency, String externalRef) {

    static final int MAX_EXTERNAL_REF_LENGTH = 255;

    private static final Set<String> FIELDS = Set.of("currency", "external_ref", "allow_negative");

    public static CreateAccountRequest parse(String body) {
        JsonBody json = JsonBody.parse(body, FIELDS);

        String currency = json.requiredString("currency", "three capital letters, like INR");
        if (!Money.CURRENCY.matcher(currency).matches()) {
            throw new ApiException(INVALID_REQUEST, "currency must be three capital letters, like INR");
        }
        String externalRef = json.optionalString("external_ref", "a string");
        if (externalRef != null && (externalRef.isEmpty() || externalRef.length() > MAX_EXTERNAL_REF_LENGTH)) {
            throw new ApiException(INVALID_REQUEST, "external_ref must be 1 to " + MAX_EXTERNAL_REF_LENGTH + " characters");
        }
        if (json.optionalBoolean("allow_negative", false)) {
            throw new ApiException(INVALID_REQUEST,
                    "system accounts (allow_negative) are created by the admin script, not through the API");
        }
        return new CreateAccountRequest(currency, externalRef);
    }
}

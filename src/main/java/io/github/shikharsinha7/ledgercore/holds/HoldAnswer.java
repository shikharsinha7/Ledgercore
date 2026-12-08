package io.github.shikharsinha7.ledgercore.holds;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.UUID;

/**
 * The JSON answer about a hold, and the payload of its {@code hold.*} events:
 *
 * <pre>
 * {"hold_id":"5b0c…","status":"ACTIVE","account_id":2,"amount_minor":50000,"currency":"INR",
 *  "expires_at":"2026-12-07T10:30:00.123456Z"}
 * </pre>
 *
 * @param expiresAt ISO-8601 in UTC, as text, so the stored answer doesn't depend on how a JSON library writes times
 */
@JsonPropertyOrder({"hold_id", "status", "account_id", "amount_minor", "currency", "expires_at"})
public record HoldAnswer(
        @JsonProperty("hold_id") UUID holdId,
        @JsonProperty("status") String status,
        @JsonProperty("account_id") long accountId,
        @JsonProperty("amount_minor") long amountMinor,
        @JsonProperty("currency") String currency,
        @JsonProperty("expires_at") String expiresAt) {

    public static HoldAnswer of(HoldRow hold) {
        return new HoldAnswer(hold.id(), hold.status(), hold.accountId(), hold.amountMinor(), hold.currency(),
                hold.expiresAt().toString());
    }
}

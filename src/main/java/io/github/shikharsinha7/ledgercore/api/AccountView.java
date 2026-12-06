package io.github.shikharsinha7.ledgercore.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.Account;

/**
 * An account as the API shows it:
 * <pre>
 * {"id":3,"external_ref":"cust-42","currency":"INR","balance_minor":130000,"held_minor":30000,
 *  "available_minor":100000,"version":17,"status":"ACTIVE","allow_negative":false}
 * </pre>
 *
 * @param availableMinor what can be spent now: the balance minus what holds have reserved
 * @param version        how many postings the account has had (also the last entry's {@code account_seq})
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AccountView(
        @JsonProperty("id") long id,
        @JsonProperty("external_ref") String externalRef,
        @JsonProperty("currency") String currency,
        @JsonProperty("balance_minor") long balanceMinor,
        @JsonProperty("held_minor") long heldMinor,
        @JsonProperty("available_minor") long availableMinor,
        @JsonProperty("version") long version,
        @JsonProperty("status") String status,
        @JsonProperty("allow_negative") boolean allowNegative) {

    public static AccountView of(Account account) {
        return new AccountView(account.id(), account.externalRef(), account.currency(), account.balanceMinor(),
                account.heldMinor(), account.balanceMinor() - account.heldMinor(), account.version(), account.status(),
                account.allowNegative());
    }
}

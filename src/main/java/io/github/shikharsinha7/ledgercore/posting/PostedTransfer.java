package io.github.shikharsinha7.ledgercore.posting;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import java.util.List;
import java.util.UUID;

/**
 * The JSON answer to a posted transfer, and the payload of its {@code transaction.posted} event:
 *
 * <pre>
 * {"transaction_id":"b1f7…","status":"POSTED","kind":"TRANSFER","amount_minor":30000,"currency":"INR",
 *  "entries":[{"account_id":2,"account_seq":41,"amount_minor":-30000,"balance_after_minor":70000},
 *             {"account_id":3,"account_seq":17,"amount_minor":30000,"balance_after_minor":130000}]}
 * </pre>
 *
 * @param description left out of the JSON when there is none
 * @param entries     one per account, in account id order (the order they were locked and posted in)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PostedTransfer(
        @JsonProperty("transaction_id") UUID transactionId,
        @JsonProperty("status") String status,
        @JsonProperty("kind") TransactionKind kind,
        @JsonProperty("amount_minor") long amountMinor,
        @JsonProperty("currency") String currency,
        @JsonProperty("description") String description,
        @JsonProperty("entries") List<Entry> entries) {

    public static PostedTransfer of(UUID transactionId, TransactionKind kind, TransferCommand command,
                                    List<Entry> entries) {
        return new PostedTransfer(transactionId, "POSTED", kind, command.amountMinor(), command.currency(),
                command.description(), List.copyOf(entries));
    }

    /** One journal line, as written. */
    public record Entry(
            @JsonProperty("account_id") long accountId,
            @JsonProperty("account_seq") long accountSeq,
            @JsonProperty("amount_minor") long amountMinor,
            @JsonProperty("balance_after_minor") long balanceAfterMinor) {
    }
}

package io.github.shikharsinha7.ledgercore.posting;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import java.util.List;
import java.util.UUID;

/**
 * The JSON answer to a posted transaction (a transfer, a hold capture or a reversal), and the payload of its
 * {@code transaction.posted} event:
 *
 * <pre>
 * {"transaction_id":"b1f7…","status":"POSTED","kind":"TRANSFER","amount_minor":30000,"currency":"INR",
 *  "entries":[{"account_id":2,"account_seq":41,"amount_minor":-30000,"balance_after_minor":70000},
 *             {"account_id":3,"account_seq":17,"amount_minor":30000,"balance_after_minor":130000}]}
 * </pre>
 *
 * A capture adds {@code hold_id}, a reversal {@code reverses_transaction_id}. Fields that don't apply are left out of
 * the JSON.
 *
 * @param amountMinor how much moved: what left the source account
 * @param description left out of the JSON when there is none
 * @param holdId      the hold a {@code HOLD_CAPTURE} charged; null for any other kind
 * @param reversesTransactionId the transaction a {@code REVERSAL} undoes; null for any other kind
 * @param entries     one per account, in account id order (the order they were locked and posted in)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PostedTransaction(
        @JsonProperty("transaction_id") UUID transactionId,
        @JsonProperty("status") String status,
        @JsonProperty("kind") TransactionKind kind,
        @JsonProperty("amount_minor") long amountMinor,
        @JsonProperty("currency") String currency,
        @JsonProperty("description") String description,
        @JsonProperty("hold_id") UUID holdId,
        @JsonProperty("reverses_transaction_id") UUID reversesTransactionId,
        @JsonProperty("entries") List<Entry> entries) {

    public static PostedTransaction ofTransfer(UUID transactionId, TransactionKind kind, TransferCommand command,
                                               List<Entry> entries) {
        return new PostedTransaction(transactionId, "POSTED", kind, command.amountMinor(), command.currency(),
                command.description(), null, null, List.copyOf(entries));
    }

    public static PostedTransaction ofCapture(UUID transactionId, UUID holdId, long capturedMinor, String currency,
                                              List<Entry> entries) {
        return new PostedTransaction(transactionId, "POSTED", TransactionKind.HOLD_CAPTURE, capturedMinor, currency,
                null, holdId, null, List.copyOf(entries));
    }

    public static PostedTransaction ofReversal(UUID transactionId, UUID originalId, long movedMinor, String currency,
                                               String description, List<Entry> entries) {
        return new PostedTransaction(transactionId, "POSTED", TransactionKind.REVERSAL, movedMinor, currency,
                description, null, originalId, List.copyOf(entries));
    }

    /** One journal line, as written. */
    public record Entry(
            @JsonProperty("account_id") long accountId,
            @JsonProperty("account_seq") long accountSeq,
            @JsonProperty("amount_minor") long amountMinor,
            @JsonProperty("balance_after_minor") long balanceAfterMinor) {
    }
}

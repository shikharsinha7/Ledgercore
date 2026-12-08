package io.github.shikharsinha7.ledgercore.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository.Header;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository.Line;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code GET /v1/transactions/{id}}: the header, its entries, and whether it has been reversed. {@code reversed} is
 * derived from the existence of a reversal, never stored on the transaction: the journal is append-only, so nothing on
 * a posted transaction ever changes.
 *
 * @param reversedBy the reversal's id when {@code reversed} is true; left out otherwise
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TransactionView(
        @JsonProperty("transaction_id") UUID transactionId,
        @JsonProperty("kind") TransactionKind kind,
        @JsonProperty("description") String description,
        @JsonProperty("hold_id") UUID holdId,
        @JsonProperty("reverses_transaction_id") UUID reversesTransactionId,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("entries") List<Entry> entries,
        @JsonProperty("reversed") boolean reversed,
        @JsonProperty("reversed_by") UUID reversedBy) {

    static TransactionView of(Header header, List<Line> lines, Optional<UUID> reversal) {
        return new TransactionView(header.id(), header.kind(), header.description(), header.holdId(),
                header.reversesTransactionId(), header.createdAt().toString(),
                lines.stream().map(Entry::of).toList(), reversal.isPresent(), reversal.orElse(null));
    }

    public record Entry(
            @JsonProperty("account_id") long accountId,
            @JsonProperty("currency") String currency,
            @JsonProperty("account_seq") long accountSeq,
            @JsonProperty("amount_minor") long amountMinor,
            @JsonProperty("balance_after_minor") long balanceAfterMinor) {

        static Entry of(Line line) {
            return new Entry(line.accountId(), line.currency(), line.accountSeq(), line.amountMinor(),
                    line.balanceAfterMinor());
        }
    }
}

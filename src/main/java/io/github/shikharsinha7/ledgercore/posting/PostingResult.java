package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import java.util.UUID;

/**
 * What happened to a transfer. Sealed, so a {@code switch} over it must handle every case, and adding a case later
 * breaks every place that forgot it at compile time.
 */
public sealed interface PostingResult {

    /** The money moved. {@code body} is the JSON answer, the same document written to the outbox. */
    record Posted(UUID transactionId, String body) implements PostingResult {
    }

    /** A business rule refused the transfer and nothing was written. {@code body} is the problem+json answer. */
    record Rejected(ErrorCode code, String body) implements PostingResult {
    }
}

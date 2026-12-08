package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import java.util.UUID;

/**
 * What happened to a money-moving request: a transfer, a hold or a reversal. Sealed, so a {@code switch} over it must
 * handle every case, and adding a case later breaks every place that forgot it at compile time.
 *
 * <p>The first three are stored with the idempotency key; the others leave no trace.
 */
public sealed interface PostingResult {

    /** The money moved (201). {@code body} is the JSON answer, also stored with the key and written to the outbox. */
    record Posted(UUID transactionId, String body) implements PostingResult {
    }

    /**
     * A hold or reversal request did what it was asked: authorized, captured or voided a hold, or reversed a
     * transaction. {@code status} is the HTTP status (201, or 200 for a void), {@code resourceId} the hold or the new
     * transaction, {@code body} the JSON answer, also stored with the key.
     */
    record Succeeded(int status, UUID resourceId, String body) implements PostingResult {
    }

    /** A business rule refused the request. The problem+json {@code body} is stored with the key and replayed. */
    record Rejected(ErrorCode code, String body) implements PostingResult {
    }

    /** The key was used before for the same request: its stored answer, exactly as stored. Nothing moved now. */
    record Replayed(int status, String body) implements PostingResult {
    }

    /** The key was used before for a different request (422). Nothing ran. */
    record KeyReused() implements PostingResult {
    }

    /** Another request with this key was still running after the wait (409). Nothing ran. */
    record Busy() implements PostingResult {
    }

    /** The database couldn't do it now: retries ran out, a statement timed out, or no connection (503). */
    record TryAgain(String reason) implements PostingResult {
    }
}

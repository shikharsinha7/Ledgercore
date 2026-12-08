package io.github.shikharsinha7.ledgercore.api;

import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Busy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.TryAgain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns a {@link PostingResult} into the HTTP response, for every money-moving endpoint: transfers, holds and
 * reversals. The {@code switch} covers every result type; because {@code PostingResult} is sealed, a new type that
 * isn't handled here fails to compile.
 *
 * <p>Outcomes stored with the key (posted, succeeded, rejected, replayed) are answered with the stored body, as is. The others
 * get a problem+json body made here. Every response carries the {@code Idempotency-Key} back.
 */
@Component
public class TransferResponses {

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String IDEMPOTENT_REPLAY = "Idempotent-Replay";

    private final JsonMapper json;

    public TransferResponses(JsonMapper json) {
        this.json = json;
    }

    public ResponseEntity<String> toResponse(PostingResult result, String idempotencyKey) {
        return switch (result) {
            case Posted posted -> stored(201, posted.body(), idempotencyKey, false);
            case Succeeded succeeded -> stored(succeeded.status(), succeeded.body(), idempotencyKey, false);
            case Rejected rejected -> stored(rejected.code().httpStatus(), rejected.body(), idempotencyKey, false);
            case Replayed replayed -> stored(replayed.status(), replayed.body(), idempotencyKey, true);
            case KeyReused ignored -> problem(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "this Idempotency-Key was already used for a different request", idempotencyKey, false);
            case Busy ignored -> problem(ErrorCode.REQUEST_IN_PROGRESS,
                    "a request with this Idempotency-Key is still running; retry with the same key", idempotencyKey, true);
            case TryAgain ignored -> problem(ErrorCode.TRY_AGAIN,
                    "the ledger couldn't complete this now; retry with the same key", idempotencyKey, true);
        };
    }

    /** A stored answer. Its status says whether the body is a success or a problem. */
    private static ResponseEntity<String> stored(int status, String body, String idempotencyKey, boolean replay) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status)
                .header(IDEMPOTENCY_KEY, idempotencyKey)
                .contentType(status >= 400 ? APPLICATION_PROBLEM_JSON : APPLICATION_JSON);
        if (replay) {
            response.header(IDEMPOTENT_REPLAY, "true");
        }
        return response.body(body);
    }

    /** An answer that isn't stored. {@code retryLater} adds {@code Retry-After: 1}. */
    private ResponseEntity<String> problem(ErrorCode code, String detail, String idempotencyKey, boolean retryLater) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(code.httpStatus())
                .header(IDEMPOTENCY_KEY, idempotencyKey)
                .contentType(APPLICATION_PROBLEM_JSON);
        if (retryLater) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(json.writeValueAsString(new Problem(code, detail)));
    }
}

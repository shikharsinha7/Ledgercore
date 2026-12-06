package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.MISSING_IDEMPOTENCY_KEY;

import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/transfers}: move money between two of the tenant's accounts.
 *
 * <p>Checks, in this order: the tenant ({@link TenantInterceptor}, before this runs), the {@code Idempotency-Key} header,
 * the body ({@link TransferRequest}). Any of those failing is a {@code 400} that touches nothing. Then the
 * {@link TransferService} does the rest, and {@link TransferResponses} turns its result into the response.
 */
@RestController
public class TransferController {

    static final int MAX_KEY_LENGTH = 255;

    private final TransferService transfers;
    private final TransferResponses responses;

    public TransferController(TransferService transfers, TransferResponses responses) {
        this.transfers = transfers;
        this.responses = responses;
    }

    @PostMapping(path = "/v1/transfers", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> transfer(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId,
                                           @RequestHeader(name = TransferResponses.IDEMPOTENCY_KEY, required = false)
                                           String idempotencyKey,
                                           @RequestBody(required = false) String body) {
        if (idempotencyKey == null || idempotencyKey.isEmpty()) {
            throw new ApiException(MISSING_IDEMPOTENCY_KEY,
                    "send an Idempotency-Key header (a UUID works): it makes retrying this request safe");
        }
        if (idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw new ApiException(INVALID_REQUEST, "Idempotency-Key must be 1 to " + MAX_KEY_LENGTH + " characters");
        }
        TransferRequest request = TransferRequest.parse(body);

        PostingResult result = transfers.transfer(request.toCommand(tenantId, idempotencyKey));
        return responses.toResponse(result, idempotencyKey);
    }
}

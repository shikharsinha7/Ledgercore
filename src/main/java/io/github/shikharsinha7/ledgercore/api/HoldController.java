package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.holds.HoldService;
import io.github.shikharsinha7.ledgercore.holds.VoidHold;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Holds over HTTP: authorize ({@code POST /v1/holds}), capture ({@code POST /v1/holds/{id}/capture}) and void
 * ({@code POST /v1/holds/{id}/void}). Every one needs an
 * {@code Idempotency-Key}, like a transfer, and gets the same answers for a replay, a reused key or a duplicate still
 * running ({@link TransferResponses}).
 */
@RestController
public class HoldController {

    private final HoldService holds;
    private final TransferResponses responses;

    public HoldController(HoldService holds, TransferResponses responses) {
        this.holds = holds;
        this.responses = responses;
    }

    @PostMapping(path = "/v1/holds", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> authorize(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId,
                                            @RequestHeader(name = TransferResponses.IDEMPOTENCY_KEY, required = false)
                                            String idempotencyKey,
                                            @RequestBody(required = false) String body) {
        IdempotencyKeys.require(idempotencyKey);
        AuthorizeHoldRequest request = AuthorizeHoldRequest.parse(body);
        return responses.toResponse(holds.authorize(request.toCommand(tenantId, idempotencyKey)), idempotencyKey);
    }

    @PostMapping(path = "/v1/holds/{id}/capture", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> capture(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId,
                                          @RequestHeader(name = TransferResponses.IDEMPOTENCY_KEY, required = false)
                                          String idempotencyKey,
                                          @PathVariable UUID id,
                                          @RequestBody(required = false) String body) {
        IdempotencyKeys.require(idempotencyKey);
        CaptureHoldRequest request = CaptureHoldRequest.parse(body);
        return responses.toResponse(holds.capture(request.toCommand(tenantId, idempotencyKey, id)), idempotencyKey);
    }

    /** No body is needed. One may be sent, but it must be an empty JSON object: there's nothing to say. */
    @PostMapping("/v1/holds/{id}/void")
    public ResponseEntity<String> voidHold(@RequestAttribute(TenantInterceptor.TENANT) UUID tenantId,
                                           @RequestHeader(name = TransferResponses.IDEMPOTENCY_KEY, required = false)
                                           String idempotencyKey,
                                           @PathVariable UUID id,
                                           @RequestBody(required = false) String body) {
        IdempotencyKeys.require(idempotencyKey);
        if (body != null && !body.isBlank()) {
            JsonBody.parse(body, Set.of());
        }
        return responses.toResponse(holds.voidHold(new VoidHold(tenantId, idempotencyKey, id)), idempotencyKey);
    }
}

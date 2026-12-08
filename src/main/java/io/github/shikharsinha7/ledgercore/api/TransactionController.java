package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.TRANSACTION_NOT_FOUND;

import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.reversal.ReversalService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Posted transactions: read one ({@code GET /v1/transactions/{id}}) and reverse one. */
@RestController
public class TransactionController {

    private final JournalRepository journal;
    private final ReversalService reversals;
    private final TransferResponses responses;

    public TransactionController(JournalRepository journal, ReversalService reversals, TransferResponses responses) {
        this.journal = journal;
        this.reversals = reversals;
        this.responses = responses;
    }

    /** A plain read: no transaction needed, and a reversal committing a moment later is simply not seen yet. */
    @GetMapping("/v1/transactions/{id}")
    public TransactionView get(@RequestAttribute(ApiKeyInterceptor.TENANT) UUID tenantId, @PathVariable UUID id) {
        return journal.findHeader(tenantId, id)
                .map(header -> TransactionView.of(header, journal.lines(id), journal.reversalOf(id)))
                .orElseThrow(() -> new ApiException(TRANSACTION_NOT_FOUND, "transaction " + id + " was not found"));
    }

    /** The body is optional; it may carry a {@code description} for the reversal. */
    @PostMapping("/v1/transactions/{id}/reverse")
    public ResponseEntity<String> reverse(@RequestAttribute(ApiKeyInterceptor.TENANT) UUID tenantId,
                                          @RequestHeader(name = TransferResponses.IDEMPOTENCY_KEY, required = false)
                                          String idempotencyKey,
                                          @PathVariable UUID id,
                                          @RequestBody(required = false) String body) {
        IdempotencyKeys.require(idempotencyKey);
        ReverseRequest request = ReverseRequest.parse(body);
        return responses.toResponse(reversals.reverse(request.toCommand(tenantId, idempotencyKey, id)), idempotencyKey);
    }
}

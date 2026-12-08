package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Parsing the optional body of {@code POST /v1/transactions/{id}/reverse}. No database, no Spring. */
class ReverseRequestTest {

    @Test
    void theBodyMayBeLeftOutOrCarryADescription() {
        assertThat(ReverseRequest.parse(null)).isEqualTo(new ReverseRequest(null));
        assertThat(ReverseRequest.parse("")).isEqualTo(new ReverseRequest(null));
        assertThat(ReverseRequest.parse("{}")).isEqualTo(new ReverseRequest(null));
        assertThat(ReverseRequest.parse("{\"description\": \"refund\"}")).isEqualTo(new ReverseRequest("refund"));
    }

    @Test
    void nothingElseIsAllowed() {
        assertThat(refusal("{\"amount_minor\": 100}")).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal("{\"description\": 5}")).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal("{\"description\": \"" + "x".repeat(501) + "\"}")).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    /** Reversing another transaction, or with another description, is another request. */
    @Test
    void theHashCoversTheTransactionAndTheDescription() {
        UUID original = UUID.randomUUID();
        byte[] plain = RequestHasher.reverse(original, null);

        assertThat(ReverseRequest.parse(null).toCommand(UUID.randomUUID(), "k", original).keyed().requestHash())
                .isEqualTo(plain);
        assertThat(RequestHasher.reverse(UUID.randomUUID(), null)).isNotEqualTo(plain);
        assertThat(RequestHasher.reverse(original, "refund")).isNotEqualTo(plain);
    }

    private static ErrorCode refusal(String body) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> ReverseRequest.parse(body));
        assertThat(refused).as("refused: " + body).isNotNull();
        return refused.problem().code();
    }
}

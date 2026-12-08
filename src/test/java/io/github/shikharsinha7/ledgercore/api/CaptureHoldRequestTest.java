package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parsing the body of {@code POST /v1/holds/{id}/capture}. No database, no Spring. */
class CaptureHoldRequestTest {

    @Test
    void theAmountIsOptional() {
        assertThat(CaptureHoldRequest.parse("{\"to_account_id\": 3}")).isEqualTo(new CaptureHoldRequest(3, null));
        assertThat(CaptureHoldRequest.parse("{\"to_account_id\": 3, \"amount_minor\": null}"))
                .isEqualTo(new CaptureHoldRequest(3, null));
        assertThat(CaptureHoldRequest.parse("{\"to_account_id\": 3, \"amount_minor\": 250}"))
                .isEqualTo(new CaptureHoldRequest(3, 250L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1000000000001", "\"250\"", "2.5"})
    void anAmountGivenMustBeAWholeNumberFromOneToTenToTheTwelfth(String amount) {
        assertThat(refusal("{\"to_account_id\": 3, \"amount_minor\": " + amount + "}")).isEqualTo(ErrorCode.INVALID_AMOUNT);
    }

    @Test
    void theDestinationIsRequiredAndNothingElseIsAllowed() {
        assertThat(refusal("{\"amount_minor\": 250}")).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal("{\"to_account_id\": 0}")).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal("{\"to_account_id\": 3, \"currency\": \"INR\"}")).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    /** The hold is in the path, the rest in the body: each is part of what the hash says the request is. */
    @Test
    void theHashCoversTheHoldTheDestinationAndTheAmount() {
        UUID hold = UUID.randomUUID();
        byte[] whole = RequestHasher.captureHold(hold, 3, null);

        assertThat(CaptureHoldRequest.parse("{\"to_account_id\": 3}").toCommand(UUID.randomUUID(), "k", hold)
                .keyed().requestHash()).isEqualTo(whole);
        assertThat(RequestHasher.captureHold(UUID.randomUUID(), 3, null)).isNotEqualTo(whole);
        assertThat(RequestHasher.captureHold(hold, 4, null)).isNotEqualTo(whole);
        assertThat(RequestHasher.captureHold(hold, 3, 250L)).isNotEqualTo(whole);
    }

    private static ErrorCode refusal(String body) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> CaptureHoldRequest.parse(body));
        assertThat(refused).as("refused: " + body).isNotNull();
        return refused.problem().code();
    }
}

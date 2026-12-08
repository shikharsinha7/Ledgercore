package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.holds.AuthorizeHold;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parsing and validating the body of {@code POST /v1/holds}. No database, no Spring. */
class AuthorizeHoldRequestTest {

    @Test
    void parsesAValidBody() {
        assertThat(AuthorizeHoldRequest.parse(body("2", "50000", "\"INR\"", "3600")))
                .isEqualTo(new AuthorizeHoldRequest(2, 50_000, "INR", 3_600));
    }

    @ParameterizedTest
    @ValueSource(strings = {"60", "604800"})
    void aHoldLastsFromOneMinuteToSevenDays(String seconds) {
        assertThat(AuthorizeHoldRequest.parse(body("2", "100", "\"INR\"", seconds)).expiresInSeconds())
                .isEqualTo(Long.parseLong(seconds));
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "604801", "0", "-1", "\"3600\"", "3600.0", "null"})
    void anExpiryOutsideTheRangeOrNotAWholeNumberIsRefused(String seconds) {
        assertThat(refusal(body("2", "100", "\"INR\"", seconds))).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "1000000000001", "\"100\""})
    void anAmountOutsideTheRangeIsInvalidAmount(String amount) {
        assertThat(refusal(body("2", amount, "\"INR\"", "3600"))).isEqualTo(ErrorCode.INVALID_AMOUNT);
    }

    @Test
    void everyFieldIsRequiredAndNoOtherIsAllowed() {
        assertThat(refusal("{\"account_id\": 2, \"amount_minor\": 100, \"currency\": \"INR\"}"))
                .isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal("{\"account_id\": 2, \"amount_minor\": 100, \"currency\": \"INR\", \"expires_in_seconds\": 60, \"note\": \"x\"}"))
                .isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal(body("0", "100", "\"INR\"", "3600"))).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refusal(body("2", "100", "\"inr\"", "3600"))).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    /** The hash is over the values, so the same request always hashes the same and any change is a new request. */
    @Test
    void theCommandsHashCoversEveryValue() {
        UUID tenant = UUID.randomUUID();
        AuthorizeHold command = AuthorizeHoldRequest.parse(body("2", "100", "\"INR\"", "3600")).toCommand(tenant, "k");

        assertThat(command.keyed().requestHash()).isEqualTo(RequestHasher.authorizeHold(2, 100, "INR", 3_600));
        assertThat(command.keyed().endpoint()).isEqualTo(RequestHasher.HOLDS);
        assertThat(RequestHasher.authorizeHold(2, 100, "INR", 3_601)).isNotEqualTo(command.keyed().requestHash());
        assertThat(RequestHasher.authorizeHold(2, 101, "INR", 3_600)).isNotEqualTo(command.keyed().requestHash());
    }

    @Test
    void voidingADifferentHoldIsADifferentRequest() {
        UUID one = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        assertThat(RequestHasher.voidHold(one)).isEqualTo(RequestHasher.voidHold(one))
                .isNotEqualTo(RequestHasher.voidHold(other));
    }

    private static String body(String account, String amount, String currency, String seconds) {
        return "{\"account_id\": " + account + ", \"amount_minor\": " + amount + ", \"currency\": " + currency
                + ", \"expires_in_seconds\": " + seconds + "}";
    }

    private static ErrorCode refusal(String body) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> AuthorizeHoldRequest.parse(body));
        assertThat(refused).as("refused: " + body).isNotNull();
        return refused.problem().code();
    }
}

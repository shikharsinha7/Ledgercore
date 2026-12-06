package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parsing the body of {@code POST /v1/accounts}. */
class CreateAccountRequestTest {

    @Test
    void currencyIsRequiredAndExternalRefIsOptional() {
        assertThat(CreateAccountRequest.parse("{\"currency\": \"INR\"}")).isEqualTo(new CreateAccountRequest("INR", null));
        assertThat(CreateAccountRequest.parse("{\"currency\": \"USD\", \"external_ref\": \"cust-42\"}"))
                .isEqualTo(new CreateAccountRequest("USD", "cust-42"));
    }

    @Test
    void allowNegativeFalseIsAcceptedTrueIsRefused() {
        assertThat(CreateAccountRequest.parse("{\"currency\": \"INR\", \"allow_negative\": false}").currency())
                .isEqualTo("INR");

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> CreateAccountRequest.parse("{\"currency\": \"INR\", \"allow_negative\": true}"));
        assertThat(refused.problem().code()).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refused.problem().detail()).contains("admin script");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "{}",
            "{\"currency\": \"inr\"}",
            "{\"currency\": \"INR\", \"external_ref\": \"\"}",
            "{\"currency\": \"INR\", \"external_ref\": 42}",
            "{\"currency\": \"INR\", \"allow_negative\": \"no\"}",
            "{\"currency\": \"INR\", \"balance_minor\": 1000000}"
    })
    void refusesAnythingElse(String body) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> CreateAccountRequest.parse(body));

        assertThat(refused).as("refused: %s", body).isNotNull();
        assertThat(refused.problem().code()).isEqualTo(ErrorCode.INVALID_REQUEST);
    }

    @Test
    void externalRefIsAtMost255Characters() {
        assertThat(CreateAccountRequest.parse("{\"currency\": \"INR\", \"external_ref\": \"" + "r".repeat(255) + "\"}")
                .externalRef()).hasSize(255);
        assertThat(catchThrowableOfType(ApiException.class, () -> CreateAccountRequest.parse(
                "{\"currency\": \"INR\", \"external_ref\": \"" + "r".repeat(256) + "\"}"))).isNotNull();
    }
}

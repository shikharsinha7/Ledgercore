package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parsing and validating the transfer body. No database, no Spring. */
class TransferRequestTest {

    private static final String VALID =
            "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 30000, \"currency\": \"INR\", \"description\": \"rent\"}";

    @Test
    void parsesAValidBody() {
        assertThat(TransferRequest.parse(VALID)).isEqualTo(new TransferRequest(2, 3, 30_000, "INR", "rent"));
    }

    @Test
    void descriptionIsOptionalAndNullMeansAbsent() {
        String withoutDescription = "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 30000, \"currency\": \"INR\"}";
        String withNull = "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 30000, \"currency\": \"INR\", \"description\": null}";

        assertThat(TransferRequest.parse(withoutDescription)).isEqualTo(new TransferRequest(2, 3, 30_000, "INR", null));
        assertThat(TransferRequest.parse(withNull)).isEqualTo(TransferRequest.parse(withoutDescription));
    }

    /** Same meaning, same hash: key order and whitespace in the body don't reach the hash. */
    @Test
    void bodiesThatMeanTheSameThingGiveTheSameHash() {
        String reordered = "{ \"currency\":\"INR\",\n \"description\":\"rent\", \"amount_minor\":30000, "
                + "\"to_account_id\":3, \"from_account_id\":2 }";
        UUID tenant = UUID.randomUUID();

        TransferCommand one = TransferRequest.parse(VALID).toCommand(tenant, "k");
        TransferCommand other = TransferRequest.parse(reordered).toCommand(tenant, "k");

        assertThat(one.requestHash()).isEqualTo(other.requestHash())
                .isEqualTo(RequestHasher.transfer(2, 3, 30_000, "INR", "rent"));
    }

    @Test
    void theCommandCarriesTheTenantKeyAndValues() {
        UUID tenant = UUID.randomUUID();

        TransferCommand command = TransferRequest.parse(VALID).toCommand(tenant, "key-1");

        assertThat(command.tenantId()).isEqualTo(tenant);
        assertThat(command.idempotencyKey()).isEqualTo("key-1");
        assertThat(command.fromAccountId()).isEqualTo(2);
        assertThat(command.toAccountId()).isEqualTo(3);
        assertThat(command.amountMinor()).isEqualTo(30_000);
        assertThat(command.currency()).isEqualTo("INR");
        assertThat(command.description()).isEqualTo("rent");
    }

    @ParameterizedTest(name = "amount_minor {0}")
    @ValueSource(strings = {"0", "-1", "1000000000001", "9223372036854775807", "99999999999999999999999",
            "100.0", "1e3", "\"100\"", "null", "true"})
    void anAmountThatIsNotAWholeNumberFromOneToTenToTheTwelfthIsInvalid(String amount) {
        assertRefused(body(amount, "2", "3", "\"INR\""), ErrorCode.INVALID_AMOUNT);
    }

    @Test
    void amountBoundariesAreAccepted() {
        assertThat(TransferRequest.parse(body("1", "2", "3", "\"INR\"")).amountMinor()).isEqualTo(1);
        assertThat(TransferRequest.parse(body("1000000000000", "2", "3", "\"INR\"")).amountMinor())
                .isEqualTo(1_000_000_000_000L);
    }

    @Test
    void aMissingAmountIsInvalid() {
        assertRefused("{\"from_account_id\": 2, \"to_account_id\": 3, \"currency\": \"INR\"}", ErrorCode.INVALID_AMOUNT);
    }

    @ParameterizedTest(name = "account id {0}")
    @ValueSource(strings = {"0", "-5", "\"2\"", "2.0", "null"})
    void anAccountIdMustBeAPositiveWholeNumber(String id) {
        assertRefused(body("100", id, "3", "\"INR\""), ErrorCode.INVALID_REQUEST);
        assertRefused(body("100", "2", id, "\"INR\""), ErrorCode.INVALID_REQUEST);
    }

    @ParameterizedTest(name = "currency {0}")
    @ValueSource(strings = {"\"inr\"", "\"INRR\"", "\"IN\"", "\"\"", "356", "null"})
    void aCurrencyMustBeThreeCapitalLetters(String currency) {
        assertRefused(body("100", "2", "3", currency), ErrorCode.INVALID_REQUEST);
    }

    @Test
    void aDescriptionMustBeAShortString() {
        String number = "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"currency\": \"INR\", \"description\": 7}";
        String tooLong = "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"currency\": \"INR\", \"description\": \""
                + "x".repeat(501) + "\"}";
        String longest = tooLong.replace("x".repeat(501), "x".repeat(500));

        assertRefused(number, ErrorCode.INVALID_REQUEST);
        assertRefused(tooLong, ErrorCode.INVALID_REQUEST);
        assertThat(TransferRequest.parse(longest).description()).hasSize(500);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "",                                                    // empty body
            "[]",                                                  // not an object
            "null",
            "{\"from_account_id\": 2,",                            // broken JSON
            "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"currency\": \"INR\"} {}",  // trailing
            "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"currency\": \"INR\", \"memo\": \"x\"}"
    })
    void anythingButOneObjectWithKnownFieldsIsInvalid(String body) {
        assertRefused(body, ErrorCode.INVALID_REQUEST);
    }

    /** Otherwise valid, so the only thing wrong is the repeated key: which of the two amounts was meant? */
    @Test
    void aKeyGivenTwiceIsInvalid() {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> TransferRequest.parse(
                "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"amount_minor\": 2, \"currency\": \"INR\"}"));

        assertThat(refused.problem().code()).isEqualTo(ErrorCode.INVALID_REQUEST);
        assertThat(refused.problem().detail()).contains("Duplicate Object property \"amount_minor\"");
    }

    @Test
    void anUnknownFieldIsNamedInTheAnswer() {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> TransferRequest.parse(
                "{\"from_account_id\": 2, \"to_account_id\": 3, \"amount_minor\": 1, \"currency\": \"INR\", \"fee\": 5}"));

        assertThat(refused.problem().detail()).isEqualTo("unknown field \"fee\"");
    }

    private static String body(String amount, String from, String to, String currency) {
        return "{\"from_account_id\": " + from + ", \"to_account_id\": " + to + ", \"amount_minor\": " + amount
                + ", \"currency\": " + currency + "}";
    }

    private static void assertRefused(String body, ErrorCode expected) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> TransferRequest.parse(body));
        assertThat(refused).as("refused: %s", body).isNotNull();
        assertThat(refused.problem().code()).isEqualTo(expected);
    }
}

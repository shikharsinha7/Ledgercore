package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.Http;
import io.github.shikharsinha7.ledgercore.support.Http.Response;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The hold endpoints (authorize, capture, void) over real HTTP, as a client sees them. */
@LedgerIntegrationTest
class HoldApiTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Http http;
    private UUID tenant;
    private long alice;

    @BeforeEach
    void aliceHasAThousand() {
        http = new Http(port);
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        alice = ledger.newCustomer(tenant);
        ledger.deposit(tenant, ledger.newFunding(tenant), alice, 1_000);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void authorizingAnswers201WithTheHoldAndReducesAvailableMoney() {
        String key = UUID.randomUUID().toString();

        Response response = authorize(key, alice, 600, 3_600);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.contentType()).isEqualTo("application/json");
        assertThat(response.header("Idempotency-Key")).contains(key);
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(body.get("amount_minor").asLong()).isEqualTo(600);
        JsonNode account = account(alice);
        assertThat(account.get("balance_minor").asLong()).isEqualTo(1_000);
        assertThat(account.get("held_minor").asLong()).isEqualTo(600);
        assertThat(account.get("available_minor").asLong()).isEqualTo(400);
    }

    @Test
    void retryingWithTheSameKeyReplaysTheAnswer() {
        String key = UUID.randomUUID().toString();
        Response first = authorize(key, alice, 600, 3_600);

        Response retry = authorize(key, alice, 600, 3_600);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotent-Replay")).contains("true");
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(account(alice).get("held_minor").asLong()).isEqualTo(600);
    }

    @Test
    void aBadRequestIs400AndReservesNothing() {
        Response noKey = http.post("/v1/holds", body(alice, 600, 3_600), "X-Tenant-Id", tenant.toString());
        Response tooShort = authorize(UUID.randomUUID().toString(), alice, 600, 59);
        Response tooLong = authorize(UUID.randomUUID().toString(), alice, 600, 604_801);

        assertThat(noKey.status()).isEqualTo(400);
        assertThat(code(noKey)).isEqualTo("MISSING_IDEMPOTENCY_KEY");
        assertThat(tooShort.status()).isEqualTo(400);
        assertThat(code(tooShort)).isEqualTo("INVALID_REQUEST");
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(account(alice).get("held_minor").asLong()).isZero();
    }

    @Test
    void notEnoughAvailableMoneyIs422() {
        Response response = authorize(UUID.randomUUID().toString(), alice, 1_001, 3_600);

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.contentType()).isEqualTo("application/problem+json");
        assertThat(code(response)).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void aRequestWithoutATenantIs401() {
        Response response = http.post("/v1/holds", body(alice, 600, 3_600),
                "Idempotency-Key", UUID.randomUUID().toString());

        assertThat(response.status()).isEqualTo(401);
    }

    @Test
    void voidingAnswers200WithTheVoidedHoldAndASecondVoidIs409() {
        String holdId = holdId(authorize(UUID.randomUUID().toString(), alice, 600, 3_600));

        Response voided = voidHold(holdId, UUID.randomUUID().toString(), null);
        Response again = voidHold(holdId, UUID.randomUUID().toString(), null);

        assertThat(voided.status()).isEqualTo(200);
        assertThat(json.readTree(voided.body()).get("status").asString()).isEqualTo("VOIDED");
        assertThat(account(alice).get("available_minor").asLong()).isEqualTo(1_000);
        assertThat(again.status()).isEqualTo(409);
        assertThat(code(again)).isEqualTo("HOLD_NOT_ACTIVE");
    }

    @Test
    void voidTakesNoBodyOrAnEmptyObjectOnly() {
        String holdId = holdId(authorize(UUID.randomUUID().toString(), alice, 600, 3_600));

        Response withField = voidHold(holdId, UUID.randomUUID().toString(), "{\"reason\": \"x\"}");
        Response emptyObject = voidHold(holdId, UUID.randomUUID().toString(), "{}");

        assertThat(withField.status()).isEqualTo(400);
        assertThat(code(withField)).isEqualTo("INVALID_REQUEST");
        assertThat(emptyObject.status()).isEqualTo(200);
    }

    @Test
    void anUnknownHoldIs404AndAMalformedIdIs400() {
        Response unknown = voidHold(UUID.randomUUID().toString(), UUID.randomUUID().toString(), null);
        Response malformed = voidHold("not-a-uuid", UUID.randomUUID().toString(), null);

        assertThat(unknown.status()).isEqualTo(404);
        assertThat(code(unknown)).isEqualTo("HOLD_NOT_FOUND");
        assertThat(malformed.status()).isEqualTo(400);
        assertThat(code(malformed)).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void capturingAnswers201WithTheTransactionAndMovesTheMoney() {
        long bob = new LedgerFixtures(Db.asOwner(postgres)).newCustomer(tenant);
        String holdId = holdId(authorize(UUID.randomUUID().toString(), alice, 600, 3_600));

        Response captured = http.post("/v1/holds/" + holdId + "/capture", "{\"to_account_id\": " + bob + ", \"amount_minor\": 250}",
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());
        Response again = http.post("/v1/holds/" + holdId + "/capture", "{\"to_account_id\": " + bob + "}",
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertThat(captured.status()).isEqualTo(201);
        JsonNode body = json.readTree(captured.body());
        assertThat(body.get("kind").asString()).isEqualTo("HOLD_CAPTURE");
        assertThat(body.get("hold_id").asString()).isEqualTo(holdId);
        assertThat(account(alice).get("available_minor").asLong()).isEqualTo(750);
        assertThat(account(bob).get("balance_minor").asLong()).isEqualTo(250);
        assertThat(again.status()).isEqualTo(409);
        assertThat(code(again)).isEqualTo("HOLD_NOT_ACTIVE");
    }

    @Test
    void capturingMoreThanTheHoldIs422AndABadBodyIs400() {
        long bob = new LedgerFixtures(Db.asOwner(postgres)).newCustomer(tenant);
        String holdId = holdId(authorize(UUID.randomUUID().toString(), alice, 600, 3_600));

        Response tooMuch = http.post("/v1/holds/" + holdId + "/capture", "{\"to_account_id\": " + bob + ", \"amount_minor\": 601}",
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());
        Response noDestination = http.post("/v1/holds/" + holdId + "/capture", "{}",
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(code(tooMuch)).isEqualTo("AMOUNT_EXCEEDS_HOLD");
        assertThat(noDestination.status()).isEqualTo(400);
        assertThat(account(alice).get("held_minor").asLong()).isEqualTo(600);
    }

    private Response authorize(String key, long account, long amount, long seconds) {
        return http.post("/v1/holds", body(account, amount, seconds),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", key);
    }

    private Response voidHold(String holdId, String key, String body) {
        String path = "/v1/holds/" + holdId + "/void";
        if (body == null) {
            return http.postAs("application/json", path, "", "X-Tenant-Id", tenant.toString(), "Idempotency-Key", key);
        }
        return http.post(path, body, "X-Tenant-Id", tenant.toString(), "Idempotency-Key", key);
    }

    private static String body(long account, long amount, long seconds) {
        return "{\"account_id\": %d, \"amount_minor\": %d, \"currency\": \"INR\", \"expires_in_seconds\": %d}"
                .formatted(account, amount, seconds);
    }

    private String holdId(Response authorized) {
        assertThat(authorized.status()).isEqualTo(201);
        return json.readTree(authorized.body()).get("hold_id").asString();
    }

    private JsonNode account(long id) {
        Response response = http.get("/v1/accounts/" + id, "X-Tenant-Id", tenant.toString());
        assertThat(response.status()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private String code(Response response) {
        return json.readTree(response.body()).get("code").asString();
    }
}

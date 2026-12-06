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

/** {@code POST /v1/transfers} over real HTTP: status codes, headers and bodies, as a client sees them. */
@LedgerIntegrationTest
class TransferApiTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Http http;
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        http = new Http(port);
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(transfer(UUID.randomUUID().toString(), funding, alice, 1_000).status()).isEqualTo(201);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void postsATransfer() {
        String key = UUID.randomUUID().toString();

        Response response = transfer(key, alice, bob, 300);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.contentType()).isEqualTo("application/json");
        assertThat(response.header("Idempotency-Key")).contains(key);
        assertThat(response.header("Idempotent-Replay")).isEmpty();
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("status").asString()).isEqualTo("POSTED");
        assertThat(body.get("amount_minor").asLong()).isEqualTo(300);
        assertThat(availableMinor(alice)).isEqualTo(700);
        assertThat(availableMinor(bob)).isEqualTo(300);
    }

    @Test
    void retryingWithTheSameKeyReturnsTheOriginalAnswerMarkedAsAReplay() {
        String key = UUID.randomUUID().toString();
        Response first = transfer(key, alice, bob, 300);

        Response retry = transfer(key, alice, bob, 300);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotent-Replay")).contains("true");
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(availableMinor(alice)).isEqualTo(700);
    }

    @Test
    void aRetryWithFieldsInAnotherOrderIsStillTheSameRequest() {
        String key = UUID.randomUUID().toString();
        transfer(key, alice, bob, 300);

        Response retry = http.post("/v1/transfers", """
                        {
                          "currency": "INR",
                          "amount_minor": 300,
                          "to_account_id": %d,
                          "from_account_id": %d
                        }""".formatted(bob, alice),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", key);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotent-Replay")).contains("true");
    }

    @Test
    void theSameKeyForADifferentAmountIs422() {
        String key = UUID.randomUUID().toString();
        transfer(key, alice, bob, 300);

        Response reused = transfer(key, alice, bob, 301);

        assertProblem(reused, 422, "IDEMPOTENCY_KEY_REUSED");
        assertThat(availableMinor(alice)).isEqualTo(700);
    }

    @Test
    void aMissingIdempotencyKeyIs400() {
        Response response = http.post("/v1/transfers", body(alice, bob, 300), "X-Tenant-Id", tenant.toString());

        assertProblem(response, 400, "MISSING_IDEMPOTENCY_KEY");
    }

    @Test
    void aKeyLongerThan255CharactersIs400() {
        assertProblem(transfer("k".repeat(256), alice, bob, 300), 400, "INVALID_REQUEST");
        assertThat(transfer("k".repeat(255), alice, bob, 300).status()).isEqualTo(201);
    }

    @Test
    void anAmountSentAsAStringIs400AndMovesNothing() {
        Response response = http.post("/v1/transfers", """
                        {"from_account_id": %d, "to_account_id": %d, "amount_minor": "300", "currency": "INR"}
                        """.formatted(alice, bob),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertProblem(response, 400, "INVALID_AMOUNT");
        assertThat(availableMinor(alice)).isEqualTo(1_000);
    }

    @Test
    void anUnknownFieldIs400() {
        Response response = http.post("/v1/transfers", """
                        {"from_account_id": %d, "to_account_id": %d, "amount_minor": 300, "currency": "INR", "fee": 1}
                        """.formatted(alice, bob),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertProblem(response, 400, "INVALID_REQUEST");
        assertThat(json.readTree(response.body()).get("detail").asString()).isEqualTo("unknown field \"fee\"");
    }

    @Test
    void notJsonIs415() {
        Response response = http.postAs("text/plain", "/v1/transfers", body(alice, bob, 300),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertThat(response.status()).isEqualTo(415);
        assertThat(response.contentType()).isEqualTo("application/problem+json");
    }

    @Test
    void withoutAKnownTenantIs401() {
        Response noHeader = http.post("/v1/transfers", body(alice, bob, 300),
                "Idempotency-Key", UUID.randomUUID().toString());
        Response notAUuid = http.post("/v1/transfers", body(alice, bob, 300),
                "X-Tenant-Id", "acme", "Idempotency-Key", UUID.randomUUID().toString());
        Response unknown = http.post("/v1/transfers", body(alice, bob, 300),
                "X-Tenant-Id", UUID.randomUUID().toString(), "Idempotency-Key", UUID.randomUUID().toString());

        assertProblem(noHeader, 401, "UNAUTHENTICATED");
        assertProblem(notAUuid, 401, "UNAUTHENTICATED");
        assertProblem(unknown, 401, "UNAUTHENTICATED");
        assertThat(json.readTree(unknown.body())).isEqualTo(json.readTree(noHeader.body()));
    }

    @Test
    void anotherTenantsAccountIs404() {
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        long theirs = ledger.newCustomer(ledger.newTenant());

        Response response = transfer(UUID.randomUUID().toString(), alice, theirs, 100);

        assertProblem(response, 404, "ACCOUNT_NOT_FOUND");
        assertThat(json.readTree(response.body()).get("detail").asString())
                .isEqualTo("account " + theirs + " was not found");
    }

    @Test
    void notEnoughMoneyIs422() {
        Response response = transfer(UUID.randomUUID().toString(), alice, bob, 1_001);

        assertProblem(response, 422, "INSUFFICIENT_FUNDS");
        assertThat(json.readTree(response.body()).get("detail").asString())
                .isEqualTo("account " + alice + " has 1000 available; the transfer needs 1001");
    }

    /** A business rejection is stored with the key: the retry gets the same 422, even once the money is there. */
    @Test
    void aStoredRejectionIsReplayedWithItsStatusEvenAfterTheMoneyArrives() {
        String key = UUID.randomUUID().toString();
        Response first = transfer(key, alice, bob, 1_500);
        assertProblem(first, 422, "INSUFFICIENT_FUNDS");

        assertThat(transfer(UUID.randomUUID().toString(), funding, alice, 1_000).status()).isEqualTo(201);
        Response retry = transfer(key, alice, bob, 1_500);

        assertProblem(retry, 422, "INSUFFICIENT_FUNDS");
        assertThat(retry.header("Idempotent-Replay")).contains("true");
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(availableMinor(alice)).isEqualTo(2_000);
    }

    @Test
    void problemsFollowRfc9457() {
        JsonNode problem = json.readTree(transfer(UUID.randomUUID().toString(), alice, bob, 1_001).body());

        assertThat(problem.propertyNames()).containsExactly("type", "title", "status", "detail", "code");
        assertThat(problem.get("type").asString()).isEqualTo("about:blank");
        assertThat(problem.get("title").asString()).isEqualTo("Unprocessable Content");
        assertThat(problem.get("status").asInt()).isEqualTo(422);
    }

    private Response transfer(String key, long from, long to, long amount) {
        return http.post("/v1/transfers", body(from, to, amount),
                "X-Tenant-Id", tenant.toString(), "Idempotency-Key", key);
    }

    private static String body(long from, long to, long amount) {
        return "{\"from_account_id\": %d, \"to_account_id\": %d, \"amount_minor\": %d, \"currency\": \"INR\"}"
                .formatted(from, to, amount);
    }

    private long availableMinor(long account) {
        Response response = http.get("/v1/accounts/" + account, "X-Tenant-Id", tenant.toString());
        assertThat(response.status()).isEqualTo(200);
        return json.readTree(response.body()).get("available_minor").asLong();
    }

    private void assertProblem(Response response, int status, String code) {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(response.contentType()).isEqualTo("application/problem+json");
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }
}

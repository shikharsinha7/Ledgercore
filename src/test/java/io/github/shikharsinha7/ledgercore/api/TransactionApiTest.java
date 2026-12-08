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

/** {@code GET /v1/transactions/{id}} and {@code POST /v1/transactions/{id}/reverse} over real HTTP. */
@LedgerIntegrationTest
class TransactionApiTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Http http;
    private LedgerFixtures ledger;
    private UUID tenant;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        http = new Http(port);
        ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        ledger.deposit(tenant, ledger.newFunding(tenant), alice, 1_000);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void aTransactionShowsItsEntriesAndWhetherItWasReversed() {
        String original = transfer(300);

        JsonNode before = json.readTree(get(original).body());
        Response reversed = reverse(original, UUID.randomUUID().toString(), "{\"description\": \"refund\"}");
        JsonNode after = json.readTree(get(original).body());

        assertThat(before.get("kind").asString()).isEqualTo("TRANSFER");
        assertThat(before.get("entries")).hasSize(2);
        assertThat(before.get("reversed").asBoolean()).isFalse();
        assertThat(before.has("reversed_by")).isFalse();
        assertThat(reversed.status()).isEqualTo(201);
        String reversalId = json.readTree(reversed.body()).get("transaction_id").asString();
        assertThat(after.get("reversed").asBoolean()).isTrue();
        assertThat(after.get("reversed_by").asString()).isEqualTo(reversalId);
        JsonNode reversal = json.readTree(get(reversalId).body());
        assertThat(reversal.get("kind").asString()).isEqualTo("REVERSAL");
        assertThat(reversal.get("reverses_transaction_id").asString()).isEqualTo(original);
        assertThat(reversal.get("description").asString()).isEqualTo("refund");
    }

    @Test
    void aSecondReversalIs409AndARetryReplays() {
        String original = transfer(300);
        String key = UUID.randomUUID().toString();
        Response first = reverse(original, key, null);

        Response retry = reverse(original, key, null);
        Response second = reverse(original, UUID.randomUUID().toString(), null);

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.header("Idempotent-Replay")).contains("true");
        assertThat(json.readTree(retry.body())).isEqualTo(json.readTree(first.body()));
        assertThat(second.status()).isEqualTo(409);
        assertThat(code(second)).isEqualTo("ALREADY_REVERSED");
    }

    @Test
    void anUnknownOrForeignTransactionIs404AndAMalformedIdIs400() {
        UUID otherTenant = ledger.newTenant();
        UUID strangers = ledger.deposit(otherTenant, ledger.newFunding(otherTenant), ledger.newCustomer(otherTenant), 5);

        assertThat(get(UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(code(get(strangers.toString()))).isEqualTo("TRANSACTION_NOT_FOUND");
        assertThat(code(reverse(strangers.toString(), UUID.randomUUID().toString(), null))).isEqualTo("TRANSACTION_NOT_FOUND");
        assertThat(get("not-a-uuid").status()).isEqualTo(400);
    }

    @Test
    void aReverseBodyMayOnlyCarryADescriptionAndTheKeyIsRequired() {
        String original = transfer(300);

        Response unknownField = reverse(original, UUID.randomUUID().toString(), "{\"amount_minor\": 100}");
        Response noKey = http.postAs("application/json", "/v1/transactions/" + original + "/reverse", "",
                "Authorization", ledger.bearer(tenant));

        assertThat(unknownField.status()).isEqualTo(400);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(code(noKey)).isEqualTo("MISSING_IDEMPOTENCY_KEY");
        assertThat(json.readTree(get(original).body()).get("reversed").asBoolean()).isFalse();
    }

    private String transfer(long amount) {
        Response response = http.post("/v1/transfers",
                "{\"from_account_id\": %d, \"to_account_id\": %d, \"amount_minor\": %d, \"currency\": \"INR\"}"
                        .formatted(alice, bob, amount),
                "Authorization", ledger.bearer(tenant), "Idempotency-Key", UUID.randomUUID().toString());
        assertThat(response.status()).isEqualTo(201);
        return json.readTree(response.body()).get("transaction_id").asString();
    }

    private Response get(String id) {
        return http.get("/v1/transactions/" + id, "Authorization", ledger.bearer(tenant));
    }

    private Response reverse(String id, String key, String body) {
        String path = "/v1/transactions/" + id + "/reverse";
        return http.postAs("application/json", path, body == null ? "" : body,
                "Authorization", ledger.bearer(tenant), "Idempotency-Key", key);
    }

    private String code(Response response) {
        return json.readTree(response.body()).get("code").asString();
    }
}

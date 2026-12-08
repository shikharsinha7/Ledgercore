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

/** {@code POST /v1/accounts} and {@code GET /v1/accounts/{id}} over real HTTP. */
@LedgerIntegrationTest
class AccountApiTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Http http;
    private LedgerFixtures ledger;
    private UUID tenant;

    @BeforeEach
    void newTenant() {
        http = new Http(port);
        ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void createsAnEmptyCustomerAccount() {
        Response response = create("{\"currency\": \"INR\", \"external_ref\": \"cust-1\"}");

        assertThat(response.status()).isEqualTo(201);
        JsonNode account = json.readTree(response.body());
        long id = account.get("id").asLong();
        assertThat(response.header("Location")).contains("/v1/accounts/" + id);
        assertThat(account).isEqualTo(json.readTree("""
                {"id": %d, "external_ref": "cust-1", "currency": "INR", "balance_minor": 0, "held_minor": 0,
                 "available_minor": 0, "version": 0, "status": "ACTIVE", "allow_negative": false}
                """.formatted(id)));
    }

    @Test
    void readsAnAccountWithWhatIsAvailable() {
        long funding = ledger.newFunding(tenant);
        long customer = ledger.newCustomer(tenant);
        ledger.deposit(tenant, funding, customer, 1_000);
        ledger.authorizeHold(tenant, customer, 300);

        JsonNode account = json.readTree(get(customer).body());

        assertThat(account.get("balance_minor").asLong()).isEqualTo(1_000);
        assertThat(account.get("held_minor").asLong()).isEqualTo(300);
        assertThat(account.get("available_minor").asLong()).isEqualTo(700);
        assertThat(account.get("version").asLong()).isEqualTo(1);
        assertThat(account.has("external_ref")).as("null fields are left out").isFalse();
    }

    @Test
    void anotherTenantsAccountIsNotFoundExactlyLikeAMissingOne() {
        long theirs = ledger.newCustomer(ledger.newTenant());

        Response response = get(theirs);

        assertThat(response.status()).isEqualTo(404);
        assertThat(response.contentType()).isEqualTo("application/problem+json");
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(json.readTree(get(Long.MAX_VALUE).body()).get("detail").asString())
                .isEqualTo("account " + Long.MAX_VALUE + " was not found");
    }

    @Test
    void anIdThatIsNotANumberIs400() {
        Response response = http.get("/v1/accounts/abc", "Authorization", ledger.bearer(tenant));

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.contentType()).isEqualTo("application/problem+json");
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void systemAccountsCannotBeCreatedThroughTheApi() {
        Response response = create("{\"currency\": \"INR\", \"allow_negative\": true}");

        assertThat(response.status()).isEqualTo(400);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(create("{\"currency\": \"INR\", \"allow_negative\": false}").status()).isEqualTo(201);
    }

    @Test
    void anExternalRefIsUniqueWithinATenant() {
        long first = json.readTree(create("{\"currency\": \"INR\", \"external_ref\": \"cust-7\"}").body()).get("id").asLong();

        Response again = create("{\"currency\": \"INR\", \"external_ref\": \"cust-7\"}");

        assertThat(again.status()).isEqualTo(409);
        JsonNode problem = json.readTree(again.body());
        assertThat(problem.get("code").asString()).isEqualTo("EXTERNAL_REF_TAKEN");
        assertThat(problem.get("detail").asString()).isEqualTo("external_ref \"cust-7\" is already used by account " + first);

        UUID otherTenant = ledger.newTenant();
        Response theirs = http.post("/v1/accounts", "{\"currency\": \"INR\", \"external_ref\": \"cust-7\"}",
                "Authorization", ledger.bearer(otherTenant));
        assertThat(theirs.status()).isEqualTo(201);
    }

    @Test
    void aBadCurrencyIs400() {
        Response response = create("{\"currency\": \"rupees\"}");

        assertThat(response.status()).isEqualTo(400);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("INVALID_REQUEST");
    }

    private Response create(String body) {
        return http.post("/v1/accounts", body, "Authorization", ledger.bearer(tenant));
    }

    private Response get(long id) {
        return http.get("/v1/accounts/" + id, "Authorization", ledger.bearer(tenant));
    }
}

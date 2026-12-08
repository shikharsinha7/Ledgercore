package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.Events;
import io.github.shikharsinha7.ledgercore.support.Http;
import io.github.shikharsinha7.ledgercore.support.Http.Response;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.webhooks.EventIntake;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@code POST /v1/webhook-endpoints} and {@code GET /v1/webhook-deliveries} over real HTTP. */
@LedgerIntegrationTest
class WebhookApiTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    @Autowired
    EventIntake intake;

    private Http http;
    private LedgerFixtures ledger;
    private UUID tenant;
    private final String url = "https://93.184.215.14/hooks/" + UUID.randomUUID();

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
    void registeringAUrlAnswersWithItsSecretOnce() {
        Response response = register(tenant, url);

        assertThat(response.status()).isEqualTo(201);
        JsonNode endpoint = json.readTree(response.body());
        String secret = endpoint.get("secret").stringValue();
        assertThat(secret).startsWith("whsec_").hasSizeGreaterThan(40);
        assertThat(endpoint.get("url").stringValue()).isEqualTo(url);
        assertThat(endpoint.get("active").booleanValue()).isTrue();
        assertThat(Db.asOwner(postgres).jdbc().sql("SELECT secret FROM webhook_endpoints WHERE id = :id")
                .param("id", UUID.fromString(endpoint.get("endpoint_id").stringValue())).query(String.class).single())
                .isEqualTo(secret);
    }

    @Test
    void theSameUrlTwiceIsRefusedNamingTheEndpointThatExistsAndShowsNoSecret() {
        String id = json.readTree(register(tenant, url).body()).get("endpoint_id").stringValue();

        Response again = register(tenant, url);

        assertThat(again.status()).isEqualTo(409);
        JsonNode problem = json.readTree(again.body());
        assertThat(problem.get("code").stringValue()).isEqualTo("WEBHOOK_URL_TAKEN");
        assertThat(problem.get("detail").stringValue()).contains(id);
        assertThat(again.body()).doesNotContain("whsec_");
        assertThat(register(ledger.newTenant(), url).status()).isEqualTo(201);   // another tenant's is separate
    }

    @Test
    void aUrlThatPointsInsideTheNetworkOrIsNotHttpIsRefused() {
        for (String bad : List.of("http://10.0.0.5/hook", "http://169.254.169.254/latest/meta-data/",
                "ftp://93.184.215.14/x", "not a url")) {
            Response response = register(tenant, bad);
            assertThat(response.status()).as(bad).isEqualTo(400);
            assertThat(json.readTree(response.body()).get("code").stringValue()).isEqualTo("INVALID_REQUEST");
        }
        assertThat(http.post("/v1/webhook-endpoints", "{\"url\": \"" + url + "\", \"events\": []}",
                "Authorization", ledger.bearer(tenant)).status()).isEqualTo(400);
        assertThat(Db.asOwner(postgres).jdbc().sql("SELECT count(*) FROM webhook_endpoints WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single()).isZero();
    }

    @Test
    void theDeliveryLogShowsTheTenantsOwnDeliveriesNewestFirst() {
        register(tenant, url);
        String first = Events.posted(tenant);
        String second = Events.posted(tenant);
        intake.record(List.of(first, second));

        JsonNode deliveries = json.readTree(deliveries(tenant, "").body()).get("deliveries");

        assertThat(deliveries).hasSize(2);
        assertThat(deliveries.get(0).get("event_id").stringValue()).isEqualTo(Events.idOf(second).toString());
        assertThat(deliveries.get(0).get("event_type").stringValue()).isEqualTo("transaction.posted");
        assertThat(deliveries.get(0).get("status").stringValue()).isEqualTo("PENDING");
        assertThat(deliveries.get(0).get("attempts").intValue()).isZero();
        assertThat(json.readTree(deliveries(tenant, "?status=DELIVERED").body()).get("deliveries")).isEmpty();
        assertThat(json.readTree(deliveries(ledger.newTenant(), "").body()).get("deliveries")).isEmpty();
        assertThat(deliveries(tenant, "?status=LOST").status()).isEqualTo(400);
    }

    private Response register(UUID who, String endpointUrl) {
        return http.post("/v1/webhook-endpoints", "{\"url\": \"" + endpointUrl + "\"}", "Authorization", ledger.bearer(who));
    }

    private Response deliveries(UUID who, String query) {
        return http.get("/v1/webhook-deliveries" + query, "Authorization", ledger.bearer(who));
    }
}

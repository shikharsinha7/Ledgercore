package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.Http;
import io.github.shikharsinha7.ledgercore.support.Http.Response;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The admin endpoints over real HTTP: the token, starting a run, and reading what it found about one account. The
 * shared test database holds other tests' deliberate damage, so a run here always ends DRIFT_FOUND; the test looks only
 * at its own account (the reconciliation job itself is tested on a database of its own, in
 * {@code ReconciliationJobTest}).
 */
@LedgerIntegrationTest
class AdminApiTest {

    static final String TOKEN = "Bearer " + LedgerIntegrationTest.ADMIN_TOKEN;

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;
    @Autowired
    TransferService transfers;
    @Autowired
    JsonMapper json;

    private Http http;
    private Db owner;
    private UUID tenant;
    private long bob;

    @BeforeEach
    void bobHasAHundred() {
        http = new Http(port);
        owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        tenant = ledger.newTenant();
        bob = ledger.newCustomer(tenant);
        assertThat(transfers.transfer(transfer(tenant, ledger.newFunding(tenant), bob, 100))).isInstanceOf(Posted.class);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void withoutTheAdminTokenEveryAdminRequestIs401() {
        Response none = http.postAs("application/json", "/admin/reconcile", "");
        Response wrong = http.postAs("application/json", "/admin/reconcile", "", "Authorization", "Bearer nope");
        Response tenantsKey = http.get("/admin/reconciliation-runs/1", "Authorization",
                new LedgerFixtures(owner).bearer(tenant));

        assertThat(none.status()).isEqualTo(401);
        assertThat(json.readTree(none.body()).get("code").asString()).isEqualTo("UNAUTHENTICATED");
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(tenantsKey.status()).isEqualTo(401);
    }

    /**
     * Two accounts are damaged, so that narrowing to one is really tested: run alone, this class's database would
     * otherwise hold only Bob's damage, and a filter that did nothing would still return one finding.
     */
    @Test
    void aRunStartsWith202AndNamesTheAccountWhoseBalanceWasChangedByHand() throws InterruptedException {
        owner.jdbc().sql("UPDATE accounts SET balance_minor = balance_minor + 7 WHERE id = :id").param("id", bob).update();
        long carol = new LedgerFixtures(owner).newCustomer(tenant);
        owner.jdbc().sql("UPDATE accounts SET balance_minor = 5 WHERE id = :id").param("id", carol).update();

        Response started = http.postAs("application/json", "/admin/reconcile", "", "Authorization", TOKEN);

        assertThat(started.status()).isEqualTo(202);
        String location = started.header("Location").orElseThrow();
        JsonNode everything = finished(location);
        assertThat(everything.get("exceptions").findValues("account_id")).extracting(JsonNode::asLong)
                .contains(bob, carol);
        JsonNode run = finished(location + "?account_id=" + bob);
        assertThat(run.get("status").asString()).isEqualTo("DRIFT_FOUND");
        assertThat(run.get("exceptions")).hasSize(1);
        JsonNode finding = run.get("exceptions").get(0);
        assertThat(finding.get("kind").asString()).isEqualTo("BALANCE_MISMATCH");
        assertThat(finding.get("account_id").asLong()).isEqualTo(bob);
        assertThat(finding.get("stored_value").asLong()).isEqualTo(107);
        assertThat(finding.get("derived_value").asLong()).isEqualTo(100);
    }

    @Test
    void anUnknownRunIs404() {
        Response response = http.get("/admin/reconciliation-runs/999999999", "Authorization", TOKEN);

        assertThat(response.status()).isEqualTo(404);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("RECONCILIATION_RUN_NOT_FOUND");
    }

    /** Polls the run until it's no longer RUNNING (a run over the shared test database takes a few seconds). */
    private JsonNode finished(String path) throws InterruptedException {
        Instant giveUp = Instant.now().plus(Duration.ofSeconds(60));
        while (Instant.now().isBefore(giveUp)) {
            Response response = http.get(path, "Authorization", TOKEN);
            assertThat(response.status()).isEqualTo(200);
            JsonNode run = json.readTree(response.body());
            if (!run.get("status").asString().equals("RUNNING")) {
                return run;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the run didn't finish in 60 s: " + path);
    }
}

package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.Http;
import io.github.shikharsinha7.ledgercore.support.Http.Response;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.OpsScripts;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * API keys, end to end: made by the admin scripts in {@code ops/} (run as written), then used over real HTTP.
 */
@LedgerIntegrationTest
class ApiKeyTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Http http;
    private Db owner;

    @BeforeEach
    void client() {
        http = new Http(port);
        owner = Db.asOwner(postgres);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    /** ops/new-tenant.sql: a tenant, its FUNDING account and a key that works at once. */
    @Test
    void theNewTenantScriptMakesATenantItsFundingAccountAndAWorkingKey() {
        Map<String, Object> made = OpsScripts.run(owner, "new-tenant.sql", Map.of("name", "acme", "currency", "INR"))
                .getFirst();
        String key = (String) made.get("api_key");
        long funding = ((Number) made.get("funding_account")).longValue();

        assertThat(key).matches("lc_[0-9a-f]{64}");
        Response account = http.get("/v1/accounts/" + funding, "Authorization", "Bearer " + key);
        assertThat(account.status()).isEqualTo(200);
        assertThat(json.readTree(account.body()).get("allow_negative").booleanValue()).isTrue();
        assertThat(json.readTree(account.body()).get("external_ref").stringValue()).isEqualTo("FUNDING");
        // stored: the first 8 characters and the SHA-256, never the key
        Map<String, Object> stored = owner.jdbc().sql("SELECT key_prefix, key_hash FROM api_keys WHERE tenant_id = :t")
                .param("t", made.get("tenant")).query().singleRow();
        assertThat(stored.get("key_prefix")).isEqualTo(key.substring(0, 8));
        assertThat(HexFormat.of().formatHex((byte[]) stored.get("key_hash")))
                .isEqualTo(HexFormat.of().formatHex(ApiKeyInterceptor.sha256(key)));
        assertThat(owner.jdbc().sql("SELECT count(*) FROM api_keys WHERE key_prefix = :key").param("key", key)
                .query(Long.class).single()).isZero();
    }

    /** Rotation: a second key works next to the first; revoking the first leaves only the second. */
    @Test
    void aKeyCanBeAddedAndTheOldOneRevoked() {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        String first = ledger.newApiKey(tenant);
        String second = ledger.newApiKey(tenant);
        assertThat(get(funding, first).status()).isEqualTo(200);
        assertThat(get(funding, second).status()).isEqualTo(200);

        List<Map<String, Object>> revoked = OpsScripts.run(owner, "revoke-api-key.sql",
                Map.of("tenant", tenant.toString(), "prefix", first.substring(0, 8)));

        assertThat(((Number) revoked.getFirst().get("revoked")).intValue()).isEqualTo(1);
        assertUnauthenticated(get(funding, first));
        assertThat(get(funding, second).status()).isEqualTo(200);
    }

    /** A prefix is only 8 characters, so the script also needs the tenant: it never revokes another tenant's key. */
    @Test
    void revokingByPrefixNeverTouchesAnotherTenantsKey() {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        UUID other = ledger.newTenant();
        String key = ledger.newApiKey(tenant);
        owner.jdbc().sql("INSERT INTO api_keys (tenant_id, key_prefix, key_hash) VALUES (:t, :p, sha256('other'::bytea))")
                .param("t", other).param("p", key.substring(0, 8)).update();   // the same prefix, by chance

        OpsScripts.run(owner, "revoke-api-key.sql", Map.of("tenant", tenant.toString(), "prefix", key.substring(0, 8)));

        assertThat(owner.jdbc().sql("SELECT count(*) FROM api_keys WHERE tenant_id = :t AND revoked_at IS NULL")
                .param("t", other).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aMissingMalformedUnknownOrForeignKeyGetsTheSame401() {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        String key = ledger.newApiKey(tenant);

        assertUnauthenticated(http.get("/v1/accounts/" + funding));
        assertUnauthenticated(http.get("/v1/accounts/" + funding, "Authorization", key));   // no "Bearer"
        assertUnauthenticated(http.get("/v1/accounts/" + funding, "Authorization", "Basic " + key));
        assertUnauthenticated(get(funding, "lc_" + "0".repeat(64)));
        assertUnauthenticated(get(funding, key + "x"));
        assertUnauthenticated(get(funding, "x".repeat(ApiKeyInterceptor.MAX_KEY_LENGTH + 1)));
        assertUnauthenticated(http.get("/v1/accounts/" + funding, "X-Tenant-Id", tenant.toString()));   // the old header
        assertUnauthenticated(get(funding, LedgerIntegrationTest.ADMIN_TOKEN));                        // the admin token
    }

    /** A key decides the tenant: another tenant's key sees the account as missing, like any other id. */
    @Test
    void anotherTenantsKeySeesTheAccountAsMissing() {
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        String otherKey = ledger.newApiKey(ledger.newTenant());

        Response response = get(funding, otherKey);

        assertThat(response.status()).isEqualTo(404);
        assertThat(json.readTree(response.body()).get("code").stringValue()).isEqualTo("ACCOUNT_NOT_FOUND");
    }

    private Response get(long account, String key) {
        return http.get("/v1/accounts/" + account, "Authorization", "Bearer " + key);
    }

    private void assertUnauthenticated(Response response) {
        assertThat(response.status()).isEqualTo(401);
        assertThat(json.readTree(response.body()).get("code").stringValue()).isEqualTo("UNAUTHENTICATED");
        assertThat(json.readTree(response.body()).get("detail").stringValue())
                .isEqualTo("send a valid API key: Authorization: Bearer <key>");
    }
}

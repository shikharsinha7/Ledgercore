package io.github.shikharsinha7.ledgercore.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.HeldLock;
import io.github.shikharsinha7.ledgercore.support.Http;
import io.github.shikharsinha7.ledgercore.support.Http.Response;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.Scrape;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@code /actuator/prometheus} as Prometheus reads it, after real requests through the API: the names in the docs
 * exist, and each counter moves for the request that should move it, by exactly that much. Every check reads a
 * before and an after, because the app (and its counters) is shared with every other integration test.
 */
@LedgerIntegrationTest
class MetricsTest {

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer postgres;

    private Http http;
    private UUID tenant;
    private String auth;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        http = new Http(port);
        LedgerFixtures ledger = new LedgerFixtures(Db.asOwner(postgres));
        tenant = ledger.newTenant();
        auth = ledger.bearer(tenant);
        long funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(transfer(UUID.randomUUID().toString(), funding, alice, 1_000).status()).isEqualTo(201);
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    /**
     * Every metric named in the "How it's noticed" column of docs/failure-modes.md and docs/design.md is in the
     * scrape, under exactly that name. A renamed metric, or a doc promising one that doesn't exist, fails here.
     */
    @Test
    void everyMetricTheDocsNameExists() throws IOException {
        List<String> promised = new ArrayList<>();
        promised.addAll(noticedColumn(Path.of("docs/failure-modes.md")));
        promised.addAll(noticedColumn(Path.of("docs/design.md")));

        assertThat(promised).as("the docs name metrics").hasSizeGreaterThan(10);
        assertThat(Scrape.of(http).names()).containsAll(promised);
    }

    @Test
    void aTransferARefusalAReplayAndAReusedKeyAreEachCountedByOutcome() {
        Scrape before = Scrape.of(http);
        String key = UUID.randomUUID().toString();

        assertThat(transfer(key, alice, bob, 300).status()).isEqualTo(201);
        assertThat(transfer(key, alice, bob, 300).status()).isEqualTo(201);              // replay
        assertThat(transfer(key, alice, bob, 301).status()).isEqualTo(422);              // reused key
        assertThat(transfer(UUID.randomUUID().toString(), alice, bob, 5_000).status()).isEqualTo(422);   // no funds

        Scrape after = Scrape.of(http);
        assertThat(moved(before, after, "POSTED")).isEqualTo(1);
        assertThat(moved(before, after, "REPLAYED")).isEqualTo(1);
        assertThat(moved(before, after, "IDEMPOTENCY_KEY_REUSED")).isEqualTo(1);
        assertThat(moved(before, after, "INSUFFICIENT_FUNDS")).isEqualTo(1);
    }

    /** L-F-25 end to end: a real 55P03 from PostgreSQL, twice (one retry fits the 3 s budget), then 503. */
    @Test
    void anAccountLockedElsewhereIsCountedAsAccountLockTimeoutsThenExhausted() {
        Scrape before = Scrape.of(http);

        try (HeldLock ignored = HeldLock.onAccount(postgres, alice)) {
            assertThat(transfer(UUID.randomUUID().toString(), alice, bob, 300).status()).isEqualTo(503);
        }

        Scrape after = Scrape.of(http);
        assertThat(delta(before, after, "ledger_lock_timeout_total", "stage", "account")).isEqualTo(2);
        assertThat(delta(before, after, "ledger_retry_exhausted_total", "request", "transfer")).isEqualTo(1);
        assertThat(moved(before, after, "TRY_AGAIN")).isEqualTo(1);
        assertThat(delta(before, after, "ledger_lock_timeout_total", "stage", "key")).isZero();
    }

    /** L-F-4 end to end: the key claim waits on another transaction holding the same key, and gives up: 409. */
    @Test
    void aDuplicateStillRunningIsCountedAsAKeyLockTimeout() {
        String key = UUID.randomUUID().toString();
        Scrape before = Scrape.of(http);

        try (HeldLock ignored = HeldLock.run(postgres, """
                INSERT INTO idempotency_records (tenant_id, idem_key, endpoint, request_hash)
                VALUES (?, ?, 'POST /v1/transfers', '\\x00'::bytea)
                """, tenant, key)) {
            assertThat(transfer(key, alice, bob, 300).status()).isEqualTo(409);
        }

        Scrape after = Scrape.of(http);
        assertThat(delta(before, after, "ledger_lock_timeout_total", "stage", "key")).isEqualTo(1);
        assertThat(moved(before, after, "REQUEST_IN_PROGRESS")).isEqualTo(1);
    }

    /** The alert counters are in the scrape at 0 from the start, with every label value they can take. */
    @Test
    void theAlertCountersAreThereBeforeAnythingHappens() {
        Scrape scrape = Scrape.of(http);

        for (String request : List.of("transfer", "hold_authorize", "hold_capture", "hold_void", "reversal")) {
            assertThat(scrape.samples("ledger_deadlocks_total"))
                    .anyMatch(s -> request.equals(s.labels().get("request")));
        }
        assertThat(scrape.samples("ledger_check_violation_total")).hasSize(1);
        assertThat(scrape.samples("ledger_webhook_attempts_total")).extracting(s -> s.labels().get("result"))
                .contains("delivered", "failed", "dead");
    }

    /**
     * Latency per endpoint, with the bucket edges from application.yml, and the strategy on every series (set once,
     * for the whole app, by management.metrics.tags.strategy).
     */
    @Test
    void latencyHasTheConfiguredBucketsAndEverySeriesNamesTheStrategy() {
        transfer(UUID.randomUUID().toString(), alice, bob, 1);

        Scrape scrape = Scrape.of(http);
        List<Scrape.Sample> buckets = scrape.samples("http_server_requests_seconds_bucket").stream()
                .filter(s -> "/v1/transfers".equals(s.labels().get("uri"))
                        && "201".equals(s.labels().get("status")))
                .toList();
        assertThat(buckets).extracting(s -> s.labels().get("le"))
                .containsExactly("0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5", "5.0", "+Inf");
        assertThat(scrape.samples("ledger_requests_total"))
                .allMatch(s -> "PESSIMISTIC".equals(s.labels().get("strategy")));
        assertThat(scrape.samples("hikaricp_connections_pending")).isNotEmpty();
    }

    /** With the publisher off in tests, every posting leaves its event waiting: the backlog gauge can't be 0. */
    @Test
    void theOutboxGaugesReportTheBacklog() {
        transfer(UUID.randomUUID().toString(), alice, bob, 1);

        Scrape scrape = Scrape.of(http);
        assertThat(scrape.value("ledger_outbox_unpublished")).isGreaterThanOrEqualTo(1);
        assertThat(scrape.value("ledger_outbox_oldest_age_seconds")).isGreaterThanOrEqualTo(0);
    }

    private Response transfer(String key, long from, long to, long amount) {
        return http.post("/v1/transfers", """
                        {"from_account_id": %d, "to_account_id": %d, "amount_minor": %d, "currency": "INR"}"""
                        .formatted(from, to, amount),
                "Authorization", auth, "Idempotency-Key", key);
    }

    /** How much {@code ledger_requests_total{request="transfer", outcome=...}} went up between the two scrapes. */
    private static double moved(Scrape before, Scrape after, String outcome) {
        return delta(before, after, "ledger_requests_total", "request", "transfer", "outcome", outcome);
    }

    private static double delta(Scrape before, Scrape after, String name, String... labels) {
        return after.value(name, labels) - before.value(name, labels);
    }

    /** The metric names in the backticks of the "How it's noticed" column, label selectors dropped. */
    private static List<String> noticedColumn(Path doc) throws IOException {
        Pattern backticked = Pattern.compile("`([a-z][a-z0-9_]*_[a-z0-9_]+)(?:\\{[^`]*})?`");
        List<String> names = new ArrayList<>();
        int column = -1;
        for (String line : Files.readAllLines(doc)) {
            if (!line.startsWith("|")) {
                column = -1;
                continue;
            }
            List<String> cells = List.of(line.split("\\|", -1));
            if (column < 0) {
                column = indexOfNoticed(cells);
                continue;
            }
            if (cells.size() > column) {
                Matcher name = backticked.matcher(cells.get(column));
                while (name.find()) {
                    names.add(name.group(1));
                }
            }
        }
        return names;
    }

    private static int indexOfNoticed(List<String> headerCells) {
        for (int i = 0; i < headerCells.size(); i++) {
            if (headerCells.get(i).contains("noticed")) {
                return i;
            }
        }
        return Integer.MAX_VALUE;   // a table without the column: nothing to read from it
    }
}

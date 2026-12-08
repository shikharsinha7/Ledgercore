package io.github.shikharsinha7.ledgercore.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.OpsScripts;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The crash test: the app is killed with {@code SIGKILL} while transfers are running, again and again, and afterwards
 * the ledger must be exactly right. It runs from outside the app, against a Compose stack started beforehand, and kills
 * the app's container, not this JVM:
 *
 * <pre>
 *   docker compose --profile events up -d --build
 *   ./mvnw test -Dtest=CrashTest -Dchaos=true
 * </pre>
 *
 * <ol>
 *   <li>A tenant (through {@code ops/new-tenant.sql}), 20 customers with ₹1,000 each, through the API.</li>
 *   <li>16 clients send transfers between random customers, each request with a key of its own (written into the
 *       transfer's description as well, so the journal can be searched by it). An answer is definite (201, or a
 *       business refusal such as 422) or unknown (no answer, a dropped connection, 503, 409 still in flight).</li>
 *   <li>Meanwhile the app's container is killed with {@code SIGKILL} {@code chaos.kills} times (default 4), at random
 *       moments, and started again 2 s later.</li>
 *   <li>Then every request whose answer was unknown is sent again with its original key and body, until each has a
 *       definite answer. The client really can't know whether those committed; the key makes that not matter.</li>
 *   <li>Checks: every request ended with a definite answer; every 201 is exactly one transaction (the one it names),
 *       every refusal none; no key has two transactions and there are no others; the customers' total is unchanged
 *       and nobody is below zero; a reconciliation run is CLEAN; and once Kafka has caught up, every event of the
 *       tenant is published and handled by the webhook consumer exactly once.</li>
 * </ol>
 *
 * Settings (system properties): {@code chaos.url}, {@code chaos.db-url}, {@code chaos.admin-token},
 * {@code chaos.compose} (the command that reaches the stack, default {@code docker compose}), {@code chaos.kills}.
 */
@EnabledIfSystemProperty(named = "chaos", matches = "true")
class CrashTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int CUSTOMERS = 20;
    private static final long OPENING_BALANCE = 100_000;
    private static final int CLIENTS = 16;

    private final String base = System.getProperty("chaos.url", "http://localhost:8080");
    private final String compose = System.getProperty("chaos.compose", "docker compose");
    private final String adminToken = System.getProperty("chaos.admin-token", "dev-admin-token");
    private final int kills = Integer.getInteger("chaos.kills", 4);
    private final Db owner = Db.connect(System.getProperty("chaos.db-url", "jdbc:postgresql://localhost:5432/ledger"),
            "ledger_owner", System.getProperty("chaos.db-password", "ledger_owner_pw"));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
            .version(HttpClient.Version.HTTP_1_1).build();
    private final long seed = Long.getLong("chaos.seed", System.nanoTime());

    /** One transfer request: its key, and the body it's sent with every time. */
    record Request(String key, long from, long to, long amount) {
        String body() {
            return """
                    {"from_account_id": %d, "to_account_id": %d, "amount_minor": %d, "currency": "INR", \
                    "description": "%s"}""".formatted(from, to, amount, key);
        }
    }

    /**
     * What came back: the HTTP status, or {@link #NONE} when no answer came at all (the connection was refused, reset or
     * timed out). With Compose in front, a stopped app's port is still open (Docker's proxy holds it) and closes the
     * connection at once, so "no answer" covers both a request that never reached the app and one cut off mid-flight;
     * only the retry tells them apart (a replay had committed).
     */
    record Answer(int status, String body, boolean replay) {
        static final int NONE = 0;

        String kind() {
            return status == NONE ? "no answer" : "HTTP " + status;
        }
    }

    @Test
    void killedMidRunTheLedgerIsExactlyRightOnceUnknownRequestsAreRetried() throws Exception {
        waitForHealth(Duration.ofSeconds(90));
        Map<String, Object> made = OpsScripts.run(owner, "new-tenant.sql",
                Map.of("name", "crash-test", "currency", "INR")).getFirst();
        UUID tenant = (UUID) made.get("tenant");
        String auth = "Bearer " + made.get("api_key");
        long funding = ((Number) made.get("funding_account")).longValue();
        List<Long> customers = new ArrayList<>();
        for (int i = 0; i < CUSTOMERS; i++) {
            Answer created = definitely(() -> send("POST", "/v1/accounts", "{\"currency\": \"INR\"}", auth, null));
            customers.add(JSON.readTree(created.body()).get("id").longValue());
            Request deposit = new Request("deposit-" + i + "-" + UUID.randomUUID(), funding, customers.getLast(),
                    OPENING_BALANCE);
            assertThat(definitely(() -> transfer(deposit, auth)).status()).isEqualTo(201);
        }
        System.out.printf("crash test: seed %d, tenant %s, %d customers, %d kills%n", seed, tenant, CUSTOMERS, kills);

        // ----- load, with the app killed underneath it -----
        List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        Map<String, Answer> answers = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        Map<String, String> firstUnknown = new java.util.concurrent.ConcurrentHashMap<>();
        ExecutorService clients = Executors.newFixedThreadPool(CLIENTS);
        for (int c = 0; c < CLIENTS; c++) {
            Random random = new Random(seed + c);
            clients.submit(() -> {
                while (!stop.get()) {
                    long from = customers.get(random.nextInt(CUSTOMERS));
                    long to = customers.get(random.nextInt(CUSTOMERS));
                    if (from == to) {
                        continue;
                    }
                    Request request = new Request(UUID.randomUUID().toString(), from, to, 1 + random.nextInt(500));
                    requests.add(request);
                    Answer answer = transfer(request, auth);
                    if (isDefinite(answer)) {
                        answers.put(request.key(), answer);
                    } else {
                        firstUnknown.put(request.key(), answer.kind());
                        sleep(200);   // the app is probably down or restarting: don't pile up requests meanwhile
                    }
                }
            });
        }
        Random killer = new Random(seed);
        for (int k = 1; k <= kills; k++) {
            sleep(2_000 + killer.nextInt(3_000));
            run(compose + " kill -s SIGKILL app");
            System.out.printf("crash test: kill %d at %s, %d requests so far%n", k, Instant.now(), requests.size());
            sleep(2_000);
            run(compose + " start app");
            waitForHealth(Duration.ofSeconds(120));
        }
        sleep(3_000);
        stop.set(true);
        clients.shutdown();
        assertThat(clients.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        // ----- every unknown answer, asked again with the same key -----
        Map<String, int[]> retried = new java.util.TreeMap<>();   // kind -> {replays, fresh runs}
        for (Request request : requests) {
            if (answers.containsKey(request.key())) {
                continue;
            }
            Answer answer = definitely(() -> transfer(request, auth));
            answers.put(request.key(), answer);
            retried.computeIfAbsent(firstUnknown.get(request.key()), kind -> new int[2])[answer.replay() ? 0 : 1]++;
        }
        System.out.printf("crash test: %d requests; %d had no definite answer the first time%n", requests.size(),
                firstUnknown.size());
        retried.forEach((kind, counts) -> System.out.printf(
                "crash test:   %s: %d, sent again with the same key: %d replays (it had committed), %d fresh runs%n",
                kind, counts[0] + counts[1], counts[0], counts[1]));

        // ----- the checks -----
        assertThat(answers.keySet()).as("every request has a definite answer")
                .containsAll(requests.stream().map(Request::key).toList());
        Map<String, List<UUID>> posted = new HashMap<>();
        owner.jdbc().sql("SELECT description, id FROM transactions WHERE tenant_id = :t AND kind = 'TRANSFER'")
                .param("t", tenant).query((rs, row) -> posted.computeIfAbsent(rs.getString(1), d -> new ArrayList<>())
                        .add(rs.getObject(2, UUID.class))).list();
        long postedCount = 0;
        for (Request request : requests) {
            Answer answer = answers.get(request.key());
            List<UUID> transactions = posted.getOrDefault(request.key(), List.of());
            if (answer.status() == 201) {
                postedCount++;
                assertThat(transactions).as("a 201 is exactly the one transaction it names, key " + request.key())
                        .containsExactly(UUID.fromString(JSON.readTree(answer.body()).get("transaction_id").stringValue()));
            } else {
                assertThat(transactions).as("a refusal posted nothing, key " + request.key()).isEmpty();
            }
        }
        Set<String> keys = requests.stream().map(Request::key).collect(Collectors.toSet());
        assertThat(posted.keySet()).as("no transfer the clients didn't send").allMatch(keys::contains);
        assertThat(customerTotal(tenant)).as("the customers' money is unchanged").isEqualTo(CUSTOMERS * OPENING_BALANCE);
        assertThat(owner.jdbc().sql("SELECT count(*) FROM accounts WHERE tenant_id = :t AND balance_minor < 0 AND NOT allow_negative")
                .param("t", tenant).query(Long.class).single()).isZero();
        assertThat(reconcile()).as("reconciliation over the whole ledger").isEqualTo("CLEAN");
        waitUntil(Duration.ofSeconds(120), () -> count("""
                SELECT count(*) FROM outbox_events WHERE tenant_id = :t AND published_at IS NULL""", tenant) == 0);
        long events = count("SELECT count(*) FROM outbox_events WHERE tenant_id = :t", tenant);
        waitUntil(Duration.ofSeconds(120), () -> count("""
                SELECT count(*) FROM processed_events p JOIN outbox_events o ON o.event_id = p.event_id
                WHERE o.tenant_id = :t AND p.consumer = 'webhooks'""", tenant) == events);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE tenant_id = :t AND published_at IS NULL", tenant))
                .as("every event published").isZero();
        assertThat(count("""
                SELECT count(*) FROM processed_events p JOIN outbox_events o ON o.event_id = p.event_id
                WHERE o.tenant_id = :t AND p.consumer = 'webhooks'""", tenant))
                .as("every event handled by the consumer, once").isEqualTo(events);
        System.out.printf("crash test: %d transfers posted, %d refused; %d events, all published and handled once;"
                + " reconciliation CLEAN%n", postedCount, requests.size() - postedCount, events);
    }

    // ----- HTTP -----

    private Answer transfer(Request request, String auth) {
        return send("POST", "/v1/transfers", request.body(), auth, request.key());
    }

    private Answer send(String method, String path, String body, String auth, String key) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").header("Authorization", auth)
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body(),
                    response.headers().firstValue("Idempotent-Replay").isPresent());
        } catch (IOException noAnswer) {
            return new Answer(Answer.NONE, null, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Answer(Answer.NONE, null, false);
        }
    }

    /** 201, or a refusal the API stores and replays. Not: no answer, 503 TRY_AGAIN, 409 REQUEST_IN_PROGRESS, 500. */
    private static boolean isDefinite(Answer answer) {
        return answer.status() == 201 || answer.status() == 404 || answer.status() == 422;
    }

    /** Sends until the answer is definite, for up to two minutes. */
    private Answer definitely(java.util.function.Supplier<Answer> attempt) {
        Instant giveUp = Instant.now().plus(Duration.ofMinutes(2));
        while (true) {
            Answer answer = attempt.get();
            if (isDefinite(answer)) {
                return answer;
            }
            assertThat(Instant.now()).as("no definite answer within two minutes; last: " + answer.kind())
                    .isBefore(giveUp);
            sleep(250);
        }
    }

    private String reconcile() {
        try {
            HttpResponse<String> started = http.send(HttpRequest.newBuilder(URI.create(base + "/admin/reconcile"))
                    .header("Authorization", "Bearer " + adminToken)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(started.statusCode()).isEqualTo(202);
            long runId = JSON.readTree(started.body()).get("run_id").longValue();
            Instant giveUp = Instant.now().plus(Duration.ofMinutes(2));
            while (Instant.now().isBefore(giveUp)) {
                JsonNode run = JSON.readTree(http.send(HttpRequest.newBuilder(
                                URI.create(base + "/admin/reconciliation-runs/" + runId))
                        .header("Authorization", "Bearer " + adminToken).build(), HttpResponse.BodyHandlers.ofString())
                        .body());
                String status = run.get("status").stringValue();
                if (!status.equals("RUNNING")) {
                    if (!status.equals("CLEAN")) {
                        System.out.println("crash test: reconciliation found " + run);
                    }
                    return status;
                }
                sleep(500);
            }
            return "STILL RUNNING";
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("reconciliation request failed", e);
        }
    }

    // ----- the stack -----

    private void waitForHealth(Duration timeout) {
        Instant giveUp = Instant.now().plus(timeout);
        while (Instant.now().isBefore(giveUp)) {
            try {
                HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create(base + "/actuator/health"))
                        .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
                if (health.statusCode() == 200 && health.body().contains("\"UP\"")) {
                    return;
                }
            } catch (IOException notYet) {
                // still starting
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            sleep(500);
        }
        throw new AssertionError("the app at " + base + " isn't UP. Start the stack first: "
                + "docker compose --profile events up -d --build");
    }

    private static void run(String command) {
        try {
            Process process = new ProcessBuilder("sh", "-c", command).inheritIO().start();
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as(command).isTrue();
            assertThat(process.exitValue()).as(command).isZero();
        } catch (IOException e) {
            throw new IllegalStateException("could not run: " + command, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long customerTotal(UUID tenant) {
        return count("SELECT COALESCE(sum(balance_minor), 0) FROM accounts WHERE tenant_id = :t AND NOT allow_negative",
                tenant);
    }

    private long count(String sql, UUID tenant) {
        return owner.jdbc().sql(sql).param("t", tenant).query(Long.class).single();
    }

    private static void waitUntil(Duration timeout, java.util.function.BooleanSupplier done) {
        Instant giveUp = Instant.now().plus(timeout);
        while (!done.getAsBoolean() && Instant.now().isBefore(giveUp)) {
            sleep(1_000);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

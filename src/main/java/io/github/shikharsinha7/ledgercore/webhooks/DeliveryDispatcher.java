package io.github.shikharsinha7.ledgercore.webhooks;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.LedgerMetrics.AttemptResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Sends due webhook deliveries to their endpoints and records how each attempt went.
 *
 * <p><b>No database transaction is open during an HTTP call.</b> A slow endpoint could otherwise keep a row lock and a
 * connection busy for the whole HTTP timeout. Instead:
 * <ol>
 *   <li>{@link #CLAIM}, one short statement: pick up to {@code batchSize} due deliveries ({@code FOR UPDATE SKIP
 *       LOCKED}, so two dispatchers never pick the same row) and move their {@code next_attempt_at} a lease into the
 *       future, so nobody picks them again while they are being sent. It commits at once.</li>
 *   <li>The HTTP calls, in parallel, outside any transaction, each bounded by {@code requestTimeout}.</li>
 *   <li>One short statement per delivery records the result: {@code DELIVERED}; or one more failed attempt, the next
 *       one scheduled by {@link DeliverySchedule}; or {@code DEAD} after the 10th failure.</li>
 * </ol>
 * If a dispatcher dies mid-call, the lease runs out and the delivery is tried again: at-least-once, which receivers
 * handle by {@code X-Ledger-Event-Id}. The result statement only applies if {@code attempts} is still what the claim
 * saw, so a result that arrives after its lease ran out and another dispatcher already recorded an attempt changes
 * nothing.
 *
 * <p>Every request carries {@code X-Ledger-Signature} ({@link Signer}) and {@code X-Ledger-Event-Id}. Redirects are
 * not followed (a redirect could point anywhere), the URL is checked against {@link WebhookUrls} before each attempt,
 * and the response body is read and thrown away, never kept.
 */
public class DeliveryDispatcher {

    private static final Logger log = LoggerFactory.getLogger(DeliveryDispatcher.class);

    static final String CLAIM = """
            UPDATE webhook_deliveries d
            SET next_attempt_at = clock_timestamp() + make_interval(secs => :lease_seconds)
            FROM webhook_endpoints e
            WHERE e.id = d.endpoint_id
              AND d.id IN (SELECT id FROM webhook_deliveries
                           WHERE status = 'PENDING' AND next_attempt_at <= clock_timestamp()
                           ORDER BY next_attempt_at, id
                           LIMIT :batch
                           FOR UPDATE SKIP LOCKED)
            RETURNING d.id, d.event_id, d.payload::text AS payload, d.attempts, e.url, e.secret
            """;

    /** One delivery picked up by {@link #CLAIM}, with what's needed to send it. */
    record Due(long id, UUID eventId, String payload, int attempts, String url, String secret) {
    }

    /** How one attempt went. {@code statusCode} is null when no HTTP answer came back. */
    record Attempt(boolean delivered, Integer statusCode, String error) {
    }

    private final JdbcClient jdbc;
    private final WebhookUrls urls;
    private final HttpClient http;
    private final int batchSize;
    private final Duration requestTimeout;
    private final Duration lease;
    private final LedgerMetrics metrics;

    public DeliveryDispatcher(JdbcClient jdbc, WebhookUrls urls, int batchSize, Duration requestTimeout,
                              Duration lease, LedgerMetrics metrics) {
        this.jdbc = jdbc;
        this.urls = urls;
        this.batchSize = batchSize;
        this.requestTimeout = requestTimeout;
        this.lease = lease;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /** Claims due deliveries, sends them, records each result. Returns how many it attempted. */
    public int dispatchDue() {
        List<Due> due = jdbc.sql(CLAIM).param("lease_seconds", lease.toSeconds()).param("batch", batchSize)
                .query(Due.class).list();
        if (due.isEmpty()) {
            return 0;
        }
        // One virtual thread per delivery: a slow endpoint doesn't hold up the others, and the batch finishes within
        // about one requestTimeout, well inside the lease.
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Due delivery : due) {
                calls.submit(() -> record(delivery, attempt(delivery)));
            }
        }
        return due.size();
    }

    /** One HTTP attempt. Never throws: every way it can go wrong is an {@link Attempt} that failed. */
    Attempt attempt(Due delivery) {
        Optional<String> refusal = urls.refusal(delivery.url());
        if (refusal.isPresent()) {
            return new Attempt(false, null, "not sent: the URL " + refusal.get());
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(delivery.url()))
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_1_1)   // plain HTTP/1.1: no attempt to upgrade an http:// connection
                .header("Content-Type", "application/json")
                .header("User-Agent", "LedgerCore-Webhooks")
                .header("X-Ledger-Event-Id", delivery.eventId().toString())
                .header(Signer.HEADER, Signer.header(delivery.secret(), Instant.now().getEpochSecond(),
                        delivery.payload()))
                .POST(HttpRequest.BodyPublishers.ofString(delivery.payload()))
                .build();
        CompletableFuture<HttpResponse<Void>> call = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            int status = call.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            return status >= 200 && status < 300 ? new Attempt(true, status, null)
                    : new Attempt(false, status, "HTTP " + status);
        } catch (TimeoutException slow) {
            call.cancel(true);
            return new Attempt(false, null, "no complete answer within " + requestTimeout.toMillis() + " ms");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof java.net.http.HttpTimeoutException) {
                // the client's own timeout, the same limit as above: whichever fires first, one message
                return new Attempt(false, null, "no complete answer within " + requestTimeout.toMillis() + " ms");
            }
            return new Attempt(false, null, String.valueOf(failed.getCause()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            call.cancel(true);
            return new Attempt(false, null, "interrupted");
        }
    }

    /**
     * Records the attempt, if the delivery still has the attempt count the claim saw. Returns false when it didn't (the
     * lease ran out and another dispatcher recorded an attempt first): this result is then dropped, and not counted.
     */
    boolean record(Due delivery, Attempt attempt) {
        int failures = delivery.attempts() + 1;
        int updated;
        AttemptResult result;
        if (attempt.delivered()) {
            result = AttemptResult.DELIVERED;
            updated = jdbc.sql("""
                            UPDATE webhook_deliveries
                            SET status = 'DELIVERED', attempts = attempts + 1, delivered_at = clock_timestamp(),
                                last_status_code = :code, last_error = NULL
                            WHERE id = :id AND status = 'PENDING' AND attempts = :attempts
                            """)
                    .param("code", attempt.statusCode()).param("id", delivery.id())
                    .param("attempts", delivery.attempts()).update();
        } else {
            Optional<Duration> wait = DeliverySchedule.waitAfter(failures);
            result = wait.isPresent() ? AttemptResult.FAILED : AttemptResult.DEAD;
            updated = jdbc.sql("""
                            UPDATE webhook_deliveries
                            SET attempts = attempts + 1, status = :status, last_status_code = :code,
                                last_error = :error, next_attempt_at = clock_timestamp() + make_interval(secs => :wait)
                            WHERE id = :id AND status = 'PENDING' AND attempts = :attempts
                            """)
                    .param("status", wait.isPresent() ? "PENDING" : "DEAD")
                    .param("code", attempt.statusCode(), java.sql.Types.INTEGER)
                    .param("error", attempt.error().length() > 500 ? attempt.error().substring(0, 500) : attempt.error())
                    .param("wait", wait.map(Duration::toSeconds).orElse(0L))
                    .param("id", delivery.id()).param("attempts", delivery.attempts()).update();
            if (wait.isEmpty() && updated == 1) {
                log.warn("webhook delivery {} (event {}) is DEAD after {} failed attempts; last: {}", delivery.id(),
                        delivery.eventId(), failures, attempt.error());
            }
        }
        if (updated == 1) {
            metrics.webhookAttempt(result);
        }
        return updated == 1;
    }
}

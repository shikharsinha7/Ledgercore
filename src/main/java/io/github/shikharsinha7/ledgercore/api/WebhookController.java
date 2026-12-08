package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.WEBHOOK_URL_TAKEN;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.shikharsinha7.ledgercore.webhooks.WebhookRepository;
import io.github.shikharsinha7.ledgercore.webhooks.WebhookRepository.Delivery;
import io.github.shikharsinha7.ledgercore.webhooks.WebhookRepository.Endpoint;
import io.github.shikharsinha7.ledgercore.webhooks.WebhookUrls;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Register a webhook endpoint, and read the delivery log.
 *
 * <p>Registering takes no {@code Idempotency-Key}: a replay would have to keep the answer, signing secret included, in
 * {@code idempotency_records}, and show it again. Instead a tenant has at most one endpoint per URL, so a retried
 * registration gets {@code 409 WEBHOOK_URL_TAKEN} naming the endpoint that exists. The secret is shown once, in the
 * answer to the registration that created it.
 */
@RestController
public class WebhookController {

    /** At most this many deliveries in one answer, newest first. */
    static final int MAX_DELIVERIES_SHOWN = 100;

    private static final Set<String> STATUSES = Set.of("PENDING", "DELIVERED", "DEAD");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final WebhookRepository webhooks;
    private final WebhookUrls urls;

    public WebhookController(WebhookRepository webhooks, WebhookUrls urls) {
        this.webhooks = webhooks;
        this.urls = urls;
    }

    @PostMapping(path = "/v1/webhook-endpoints", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<EndpointView> register(@RequestAttribute(ApiKeyInterceptor.TENANT) UUID tenantId,
                                                 @RequestBody(required = false) String body) {
        String url = RegisterWebhookRequest.parse(body).url();
        urls.refusal(url).ifPresent(why -> {
            throw new ApiException(INVALID_REQUEST, "url " + why);
        });
        Optional<Endpoint> created = webhooks.register(tenantId, url, newSecret());
        if (created.isEmpty()) {
            UUID existing = webhooks.findIdByUrl(tenantId, url).orElseThrow();
            throw new ApiException(WEBHOOK_URL_TAKEN, "this URL is already registered, as endpoint " + existing);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(EndpointView.of(created.get()));
    }

    @GetMapping("/v1/webhook-deliveries")
    public DeliveriesView deliveries(@RequestAttribute(ApiKeyInterceptor.TENANT) UUID tenantId,
                                     @RequestParam(name = "status", required = false) String status) {
        if (status != null && !STATUSES.contains(status)) {
            throw new ApiException(INVALID_REQUEST, "status must be PENDING, DELIVERED or DEAD");
        }
        return new DeliveriesView(webhooks.deliveries(tenantId, status, MAX_DELIVERIES_SHOWN).stream()
                .map(DeliveryView::of).toList());
    }

    /** 32 random bytes: the HMAC key the tenant uses to check signatures. */
    private static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The answer to a registration, the only place the secret ever appears. */
    public record EndpointView(
            @JsonProperty("endpoint_id") UUID endpointId,
            @JsonProperty("url") String url,
            @JsonProperty("secret") String secret,
            @JsonProperty("active") boolean active,
            @JsonProperty("created_at") String createdAt) {

        static EndpointView of(Endpoint e) {
            return new EndpointView(e.id(), e.url(), e.secret(), e.active(), e.createdAt().toString());
        }
    }

    public record DeliveriesView(@JsonProperty("deliveries") List<DeliveryView> deliveries) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeliveryView(
            @JsonProperty("delivery_id") long deliveryId,
            @JsonProperty("endpoint_id") UUID endpointId,
            @JsonProperty("event_id") UUID eventId,
            @JsonProperty("event_type") String eventType,
            @JsonProperty("status") String status,
            @JsonProperty("attempts") int attempts,
            @JsonProperty("next_attempt_at") String nextAttemptAt,
            @JsonProperty("last_status_code") Integer lastStatusCode,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("created_at") String createdAt,
            @JsonProperty("delivered_at") String deliveredAt) {

        static DeliveryView of(Delivery d) {
            return new DeliveryView(d.id(), d.endpointId(), d.eventId(), d.eventType(), d.status(), d.attempts(),
                    "PENDING".equals(d.status()) ? d.nextAttemptAt().toString() : null, d.lastStatusCode(),
                    d.lastError(), d.createdAt().toString(),
                    d.deliveredAt() == null ? null : d.deliveredAt().toString());
        }
    }
}

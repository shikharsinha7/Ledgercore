package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import java.util.Set;

/** The body of {@code POST /v1/webhook-endpoints}: {@code {"url": "https://example.com/hooks/ledger"}}. */
public record RegisterWebhookRequest(String url) {

    static final int MAX_URL_LENGTH = 2048;

    private static final Set<String> FIELDS = Set.of("url");

    public static RegisterWebhookRequest parse(String body) {
        JsonBody json = JsonBody.parse(body, FIELDS);
        String url = json.requiredString("url", "an http or https URL");
        if (url.isEmpty() || url.length() > MAX_URL_LENGTH) {
            throw new ApiException(INVALID_REQUEST, "url must be 1 to " + MAX_URL_LENGTH + " characters");
        }
        return new RegisterWebhookRequest(url);
    }
}

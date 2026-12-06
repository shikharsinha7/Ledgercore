package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Every posting result, as the HTTP response it becomes. No database, no Spring context. */
class TransferResponsesTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final TransferResponses responses = new TransferResponses(json);

    @Test
    void postedIs201WithTheBodyAsIs() {
        ResponseEntity<String> response = responses.toResponse(new PostingResult.Posted(UUID.randomUUID(), "{\"a\":1}"), "k1");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(response.getHeaders().getFirst("Idempotency-Key")).isEqualTo("k1");
        assertThat(response.getHeaders().containsHeader("Idempotent-Replay")).isFalse();
        assertThat(response.getBody()).isEqualTo("{\"a\":1}");
    }

    @Test
    void rejectedUsesTheCodesStatusAndProblemJson() {
        ResponseEntity<String> response = responses.toResponse(
                new PostingResult.Rejected(ErrorCode.ACCOUNT_NOT_FOUND, "{\"code\":\"ACCOUNT_NOT_FOUND\"}"), "k1");

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody()).isEqualTo("{\"code\":\"ACCOUNT_NOT_FOUND\"}");
    }

    @Test
    void aReplayKeepsTheOriginalStatusAndBodyAndSaysItIsAReplay() {
        ResponseEntity<String> success = responses.toResponse(new PostingResult.Replayed(201, "{\"a\": 1}"), "k1");
        ResponseEntity<String> rejection = responses.toResponse(new PostingResult.Replayed(422, "{\"b\": 2}"), "k1");

        assertThat(success.getStatusCode().value()).isEqualTo(201);
        assertThat(success.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(success.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
        assertThat(success.getBody()).isEqualTo("{\"a\": 1}");
        assertThat(rejection.getStatusCode().value()).isEqualTo(422);
        assertThat(rejection.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(rejection.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
    }

    @Test
    void aReusedKeyIs422WithoutRetryAfter() {
        ResponseEntity<String> response = responses.toResponse(new PostingResult.KeyReused(), "k1");

        assertProblem(response, 422, ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(response.getHeaders().containsHeader("Retry-After")).isFalse();
    }

    @Test
    void busyIs409AndTryAgainIs503BothWithRetryAfter() {
        ResponseEntity<String> busy = responses.toResponse(new PostingResult.Busy(), "k1");
        ResponseEntity<String> tryAgain = responses.toResponse(new PostingResult.TryAgain("test"), "k1");

        assertProblem(busy, 409, ErrorCode.REQUEST_IN_PROGRESS);
        assertThat(busy.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertProblem(tryAgain, 503, ErrorCode.TRY_AGAIN);
        assertThat(tryAgain.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }

    private void assertProblem(ResponseEntity<String> response, int status, ErrorCode code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getHeaders().getFirst("Idempotency-Key")).isEqualTo("k1");
        JsonNode body = json.readTree(response.getBody());
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("code").asString()).isEqualTo(code.name());
        assertThat(body.get("type").asString()).isEqualTo("about:blank");
        assertThat(body.get("detail").asString()).isNotBlank();
    }
}

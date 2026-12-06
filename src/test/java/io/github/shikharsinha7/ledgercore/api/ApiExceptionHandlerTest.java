package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;

/** A bug, including a CHECK violation, becomes a plain 500 that tells the client nothing about the internals. */
class ApiExceptionHandlerTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final ApiExceptionHandler handler = new ApiExceptionHandler(json);

    @Test
    void aCheckViolationIsA500WithNothingInternalInTheBody() {
        var checkViolation = new DataIntegrityViolationException("PreparedStatementCallback; SQL [UPDATE accounts ...]",
                new SQLException("new row for relation \"accounts\" violates check constraint \"accounts_no_overdraft\"",
                        "23514"));

        ResponseEntity<String> response = handler.bug(checkViolation);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json.readTree(response.getBody())).isEqualTo(json.readTree("""
                {"type": "about:blank", "title": "Internal Server Error", "status": 500, "detail": "internal error",
                 "code": "INTERNAL"}
                """));
    }

    @Test
    void anyOtherBugLooksTheSame() {
        ResponseEntity<String> response = handler.bug(new IllegalStateException("secret internal detail"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).doesNotContain("secret");
    }
}

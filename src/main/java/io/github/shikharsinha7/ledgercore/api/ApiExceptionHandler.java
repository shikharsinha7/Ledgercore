package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.posting.SqlState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every error leaves the API as {@code application/problem+json}.
 * <ul>
 *   <li>{@link ApiException}: the API refused the request; its problem is the body.</li>
 *   <li>Spring's own errors (wrong content type, a path id that isn't a number, an unknown URL) are handled by the
 *       {@link ResponseEntityExceptionHandler} this extends, which already writes problem+json. A {@code 400} from
 *       there also gets {@code "code": "INVALID_REQUEST"}, so clients can branch on it like on ours.</li>
 *   <li>Anything else is a bug: {@code 500 INTERNAL}, logged with its stack trace, and nothing internal in the
 *       body.</li>
 * </ul>
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** SQLSTATE of a CHECK violation. */
    private static final String CHECK_VIOLATION = "23514";

    private final JsonMapper json;

    public ApiExceptionHandler(JsonMapper json) {
        this.json = json;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<String> refused(ApiException refused) {
        return problem(refused.problem());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<String> bug(Exception bug) {
        if (SqlState.is(bug, CHECK_VIOLATION)) {
            // A canary: the database refused a write the code should never have attempted (for example an overdraft
            // that the funds check missed). The data is safe, because the transaction rolled back, but the code has
            // a bug.
            log.error("a CHECK constraint refused a write: the code missed a rule the database enforces", bug);
        } else {
            log.error("unexpected error", bug);
        }
        return problem(new Problem(ErrorCode.INTERNAL, "internal error"));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail detail && statusCode.value() == 400) {
            detail.setProperty("code", ErrorCode.INVALID_REQUEST.name());
        }
        return response;
    }

    private ResponseEntity<String> problem(Problem problem) {
        return ResponseEntity.status(problem.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(json.writeValueAsString(problem));
    }
}

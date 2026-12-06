package io.github.shikharsinha7.ledgercore.api;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;

/**
 * A request the API refuses before any money logic runs: bad input, a missing header, an unknown tenant, a missing
 * account on a read. {@link ApiExceptionHandler} turns it into a problem+json response. Never stored for replay.
 */
public class ApiException extends RuntimeException {

    private final Problem problem;

    public ApiException(ErrorCode code, String detail) {
        super(code + ": " + detail);
        this.problem = new Problem(code, detail);
    }

    public Problem problem() {
        return problem;
    }
}

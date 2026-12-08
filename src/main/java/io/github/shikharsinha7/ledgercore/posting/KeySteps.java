package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository.StoredKey;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * The steps every money-moving transaction starts and ends with, whatever it does in between: a transfer, a hold, a
 * capture or a reversal. Bound the waits, claim the key first, replay or refuse when the key is taken, and store the
 * answer with the key before COMMIT.
 *
 * <p>One copy of these steps for every endpoint means one place where idempotency can go wrong. Each method runs on
 * the caller's transaction.
 */
public final class KeySteps {

    private final JdbcClient jdbc;
    private final IdempotencyRepository keys;
    private final JsonMapper json;

    public KeySteps(JdbcClient jdbc, IdempotencyRepository keys, JsonMapper json) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.json = json;
    }

    /**
     * SET LOCAL lasts until this transaction ends. {@code lock_timeout} bounds each wait for a lock, so a request
     * stuck behind a slow transaction fails with SQLSTATE 55P03 instead of hanging. {@code statement_timeout} is a
     * second guard against any statement running long (SQLSTATE 57014).
     */
    public void boundWaits() {
        jdbc.sql("SET LOCAL lock_timeout = '2s'").update();
        jdbc.sql("SET LOCAL statement_timeout = '5s'").update();
    }

    /**
     * The first statement after {@link #boundWaits}. True when this transaction now owns the key.
     *
     * <p>A lock timeout here means a duplicate of this request still holds the key, which is a different situation
     * from a lock timeout on an account later on, though PostgreSQL reports both as 55P03. So it's turned into its own
     * exception right here, where it's certain which statement was waiting.
     */
    public boolean claim(UUID tenantId, String key, String endpoint, byte[] requestHash) {
        try {
            return keys.claim(tenantId, key, endpoint, requestHash);
        } catch (DataAccessException failure) {
            if (SqlState.is(failure, SqlState.LOCK_NOT_AVAILABLE)) {
                throw new KeyInFlightException(failure);
            }
            throw failure;
        }
    }

    /**
     * The key was taken (and, if its transaction was still running, the claim waited for it to commit). The same
     * request gets the stored answer; a different request with the same key gets nothing. The caller rolls back:
     * nothing was written.
     */
    public PostingResult replayOrRefuse(UUID tenantId, String key, byte[] requestHash) {
        StoredKey stored = keys.read(tenantId, key);
        if (!Arrays.equals(stored.requestHash(), requestHash)) {
            return new KeyReused();
        }
        if (stored.responseStatus() == null) {
            throw new IllegalStateException("an idempotency key was committed without an answer");
        }
        return new Replayed(stored.responseStatus(), stored.responseBody());
    }

    /** Stores the problem as the key's answer. The transaction then commits: the key and its answer are kept. */
    public Rejected refuse(UUID tenantId, String key, Problem problem) {
        String body = json.writeValueAsString(problem);
        keys.finish(tenantId, key, problem.status(), body, null);
        return new Rejected(problem.code(), body);
    }

    /** Stores a success as the key's answer: {@code status}, the JSON {@code body}, and the id of what was made. */
    public void succeed(UUID tenantId, String key, int status, String body, UUID resourceId) {
        keys.finish(tenantId, key, status, body, resourceId.toString());
    }
}

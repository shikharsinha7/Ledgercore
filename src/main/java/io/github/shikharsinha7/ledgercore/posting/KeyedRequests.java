package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Succeeded;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs a hold or reversal request the way a transfer runs: in a {@link RetryLoop}, each attempt one READ COMMITTED
 * transaction that starts by claiming the key and ends by storing the answer with it ({@link KeySteps}). In between,
 * the request's own work takes its locks (accounts lowest id first, then the hold row: one order everywhere) and
 * decides an {@link Outcome}: done, or refused by a business rule.
 *
 * <p>Holds and reversals always lock their rows, whatever {@code ledger.strategy} says. The strategy setting chooses
 * how transfers handle concurrency, which is what the benchmark compares. The other requests are rarer, and row locks
 * keep them simple. They still work next to any strategy: a capture or reversal bumps {@code version} like any
 * posting, so OPTIMISTIC sees it; authorizing a hold changes {@code held_minor} but not {@code version} (version is
 * the entry sequence), so OPTIMISTIC's funds guard is what sees that.
 */
@Component
public class KeyedRequests {

    private final Transactions transactions;
    private final KeySteps keySteps;
    private final RetryLoop retries;

    public KeyedRequests(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys, RetryPolicy retryPolicy,
                         JsonMapper json, LedgerMetrics metrics) {
        this.transactions = transactions;
        this.keySteps = new KeySteps(jdbc, keys, json);
        this.retries = new RetryLoop(retryPolicy, metrics);
    }

    /**
     * @param kind  which request this is, for the log and the metrics
     * @param work  runs inside the attempt's transaction, after the key claim; may run again on a retry, each time in
     *              a fresh transaction
     */
    public PostingResult run(KeyedRequest request, RequestKind kind, Supplier<Outcome> work) {
        return retries.run(kind, () -> transactions.readCommitted().execute(transaction -> {
            keySteps.boundWaits();

            if (!keySteps.claim(request.tenantId(), request.idempotencyKey(), request.endpoint(),
                    request.requestHash())) {
                transaction.setRollbackOnly();   // nothing was written; a replay changes nothing
                return keySteps.replayOrRefuse(request.tenantId(), request.idempotencyKey(), request.requestHash());
            }

            return switch (work.get()) {
                case Outcome.Refused refused ->
                        keySteps.refuse(request.tenantId(), request.idempotencyKey(), refused.problem());
                case Outcome.Done done -> {
                    keySteps.succeed(request.tenantId(), request.idempotencyKey(), done.status(), done.body(),
                            done.resourceId());
                    yield new Succeeded(done.status(), done.resourceId(), done.body());
                }
            };
        }));
    }

    /** What a request's work decided. Both are stored with the key, and the transaction commits. */
    public sealed interface Outcome {

        /** It did what was asked. {@code body} is the JSON answer, already written (the outbox may need it too). */
        record Done(int status, UUID resourceId, String body) implements Outcome {
        }

        /**
         * A business rule refused it. Nothing may have been written before this is returned, because the transaction
         * commits: every check that can refuse runs before the first write.
         */
        record Refused(Problem problem) implements Outcome {
        }

        static Outcome refused(ErrorCode code, String detail) {
            return new Refused(new Problem(code, detail));
        }
    }
}

package io.github.shikharsinha7.ledgercore.holds;

import io.github.shikharsinha7.ledgercore.config.LedgerMetrics;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.SqlState;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Expires holds whose deadline has passed, which releases the money they reserved. {@link ExpirySweepSchedule} runs
 * a pass every few seconds.
 *
 * <p>A pass finds candidates with a plain read (no lock: locking the hold rows here would lock a hold before its
 * account, the opposite of every other path, and could deadlock with a capture). Then each candidate gets its own
 * transaction that does what a void does: lock the account, flip the hold with a conditional update, and release the
 * hold only if the flip returned it. The flip re-checks the deadline with {@code clock_timestamp()}, the time it
 * runs, so a candidate that was captured or voided after the read, or a hold whose transaction waited on a lock across
 * its deadline, is judged on what's true at the flip.
 *
 * <p>The sweeper doesn't race the clock for correctness: capture refuses a hold past its deadline on its own, so a
 * late sweep only means reserved money is released a little later.
 */
@Component
public class ExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(ExpirySweeper.class);

    private final Transactions transactions;
    private final JdbcClient jdbc;
    private final AccountRepository accounts;
    private final HoldRepository holds;
    private final OutboxRepository outbox;
    private final JsonMapper json;
    private final LedgerMetrics metrics;
    private final int batchSize;

    public ExpirySweeper(Transactions transactions, JdbcClient jdbc, AccountRepository accounts, HoldRepository holds,
                         OutboxRepository outbox, JsonMapper json, LedgerMetrics metrics,
                         @Value("${ledger.holds.sweep-batch:100}") int batchSize) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.holds = holds;
        this.outbox = outbox;
        this.json = json;
        this.metrics = metrics;
        this.batchSize = batchSize;
    }

    /**
     * One pass: up to {@code ledger.holds.sweep-batch} ACTIVE holds past their deadline, oldest deadline first, each
     * in its own transaction. A hold that fails (say its account stayed locked past {@code lock_timeout}) is logged and
     * left for the next pass; the others go on.
     *
     * @return how many holds this pass expired
     */
    public int sweep() {
        int expired = 0;
        for (ExpiryCandidate candidate : holds.expiryCandidates(batchSize)) {
            try {
                if (expire(candidate)) {
                    expired++;
                }
            } catch (RuntimeException failure) {
                if (SqlState.is(failure, SqlState.CHECK_VIOLATION)) {
                    metrics.checkViolation();   // a release the CHECK refused: a bug, not bad luck
                }
                log.warn("could not expire hold {} in this pass; the next pass tries again: {}", candidate.id(),
                        failure.getMessage());
            }
        }
        return expired;
    }

    /** Expires this one hold if, when the flip runs, it is ACTIVE and past its deadline. True if this call did. */
    public boolean expire(UUID holdId) {
        return holds.findForExpiry(holdId).map(this::expire).orElse(false);
    }

    private boolean expire(ExpiryCandidate hold) {
        boolean done = Boolean.TRUE.equals(transactions.readCommitted().execute(transaction -> {
            jdbc.sql("SET LOCAL lock_timeout = '2s'").update();      // as every request: see KeySteps.boundWaits
            jdbc.sql("SET LOCAL statement_timeout = '5s'").update();
            accounts.lockInIdOrder(hold.tenantId(), List.of(hold.accountId()));   // the account first, as everywhere

            Optional<HoldRow> expired = holds.expireIfDue(hold.id());
            if (expired.isEmpty()) {
                return false;   // captured, voided or expired meanwhile, or not due yet: nothing to do
            }
            holds.release(expired.get().accountId(), expired.get().amountMinor());
            outbox.insert(hold.tenantId(), "hold", hold.id().toString(), OutboxRepository.HOLD_EXPIRED,
                    json.writeValueAsString(HoldAnswer.of(expired.get())));
            return true;
        }));
        if (done) {
            metrics.holdExpired();   // after COMMIT: a transaction that rolled back expired nothing
        }
        return done;
    }
}

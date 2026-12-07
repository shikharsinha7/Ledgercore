package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository.StoredKey;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The flow every strategy shares: claim the key, read the accounts, check, post, store the answer
 * (docs/design.md, section 7). Subclasses decide the three things that differ between strategies: the transaction
 * (its isolation level), how the accounts are read, and how a balance is changed.
 *
 * <p>One call is one database transaction:
 * <ol>
 *   <li>bound every wait: {@code lock_timeout} 2 s, {@code statement_timeout} 5 s;</li>
 *   <li>claim the idempotency key. If it's taken: replay its stored answer, or refuse a different request with the
 *       same key, and roll back;</li>
 *   <li>refuse a transfer to the same account;</li>
 *   <li>{@link #loadAccounts}: read both accounts, lowest id first (PESSIMISTIC locks them here);</li>
 *   <li>check the business rules on what was read;</li>
 *   <li>write the journal header, then for each account, lowest id first, {@link #applyLine} (change its balance
 *       relative to itself; OPTIMISTIC only if nobody changed the account since the read) and write its entry;</li>
 *   <li>write the {@code transaction.posted} outbox event;</li>
 *   <li>store the answer with the key;</li>
 *   <li>COMMIT. The deferred triggers check here that the transaction has two entries that sum to zero.</li>
 * </ol>
 * A rejected transfer stores its answer with the key and commits, so the same key always gets the same answer.
 *
 * <p>The steps are protected so a test can replace one and see what the rest of the system does about it: an injected
 * database error, a missing check, or a deliberately wrong version of the step (the mutants in {@code src/test}).
 */
public abstract class AbstractPostingStrategy implements PostingStrategy {

    protected final Transactions transactions;
    protected final AccountRepository accounts;
    private final JdbcClient jdbc;
    private final IdempotencyRepository keys;
    private final JournalRepository journal;
    private final OutboxRepository outbox;
    private final JsonMapper json;

    protected AbstractPostingStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                                      AccountRepository accounts, JournalRepository journal, OutboxRepository outbox,
                                      JsonMapper json) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.keys = keys;
        this.accounts = accounts;
        this.journal = journal;
        this.outbox = outbox;
        this.json = json;
    }

    /** The transaction one attempt runs in: this decides the isolation level. */
    protected abstract TransactionTemplate transaction();

    /**
     * Reads the command's two accounts, lowest id first, and returns them in that order. An id that doesn't exist, or
     * belongs to another tenant, is missing from the result.
     */
    protected abstract List<AccountRow> loadAccounts(TransferCommand command);

    /**
     * Changes one account's balance by {@code delta}, relative to whatever it is now, and returns the new balance and
     * version for the entry. {@code account} is the row as {@link #loadAccounts} returned it.
     */
    protected abstract BalanceChange applyLine(AccountRow account, long delta);

    @Override
    public PostingResult postOnce(TransferCommand command) {
        return transaction().execute(transaction -> {
            boundWaits();

            if (!claimKey(command)) {
                transaction.setRollbackOnly();   // nothing was written; a replay changes nothing
                return replayOrRefuse(command);
            }

            Optional<Problem> rejection = TransferRules.sameAccount(command);
            if (rejection.isPresent()) {
                return reject(command, rejection.get());
            }

            List<AccountRow> read = loadAccounts(command);
            rejection = findRejection(command, read);
            if (rejection.isPresent()) {
                return reject(command, rejection.get());
            }

            Posted posted = post(command, read);
            keys.finish(command.tenantId(), command.idempotencyKey(), 201, posted.body(),
                    posted.transactionId().toString());
            return posted;
        });
    }

    /**
     * SET LOCAL lasts until this transaction ends. {@code lock_timeout} bounds each wait for a lock, so a request
     * stuck behind a slow transaction fails with SQLSTATE 55P03 instead of hanging. {@code statement_timeout} is a
     * second guard against any statement running long (SQLSTATE 57014).
     */
    private void boundWaits() {
        jdbc.sql("SET LOCAL lock_timeout = '2s'").update();
        jdbc.sql("SET LOCAL statement_timeout = '5s'").update();
    }

    /**
     * The first statement. A lock timeout here means a duplicate of this request still holds the key, which is a
     * different situation from a lock timeout on an account later on, though PostgreSQL reports both as 55P03. So it's
     * turned into its own exception right here, where it's certain which statement was waiting.
     */
    private boolean claimKey(TransferCommand command) {
        try {
            return keys.claim(command.tenantId(), command.idempotencyKey(), RequestHasher.TRANSFERS,
                    command.requestHash());
        } catch (DataAccessException failure) {
            if (SqlState.is(failure, SqlState.LOCK_NOT_AVAILABLE)) {
                throw new KeyInFlightException(failure);
            }
            throw failure;
        }
    }

    /** The key was taken (and, if its transaction was still running, the claim waited for it to commit). */
    private PostingResult replayOrRefuse(TransferCommand command) {
        StoredKey stored = keys.read(command.tenantId(), command.idempotencyKey());
        if (!Arrays.equals(stored.requestHash(), command.requestHash())) {
            return new KeyReused();
        }
        if (stored.responseStatus() == null) {
            throw new IllegalStateException("an idempotency key was committed without an answer");
        }
        return new Replayed(stored.responseStatus(), stored.responseBody());
    }

    /** The business rules, checked on the accounts as read. */
    protected Optional<Problem> findRejection(TransferCommand command, List<AccountRow> accountsRead) {
        return TransferRules.check(command, accountsRead);
    }

    /** Stores the problem as the key's answer. The transaction then commits: the key and its answer are kept. */
    private Rejected reject(TransferCommand command, Problem problem) {
        String body = json.writeValueAsString(problem);
        keys.finish(command.tenantId(), command.idempotencyKey(), problem.status(), body, null);
        return new Rejected(problem.code(), body);
    }

    /** The rules passed. {@code accountsRead} is in id order. */
    private Posted post(TransferCommand command, List<AccountRow> accountsRead) {
        AccountRow from = accountsRead.stream().filter(a -> a.id() == command.fromAccountId()).findFirst().orElseThrow();
        AccountRow to = accountsRead.stream().filter(a -> a.id() == command.toAccountId()).findFirst().orElseThrow();
        TransactionKind kind = TransactionKind.ofTransfer(from.allowNegative(), to.allowNegative());

        UUID transactionId = UUID.randomUUID();
        journal.insertTransaction(transactionId, command.tenantId(), kind, command.description());

        List<PostedTransfer.Entry> entries = new ArrayList<>();
        for (AccountRow account : accountsRead) {
            long amount = account.id() == from.id() ? -command.amountMinor() : command.amountMinor();
            BalanceChange change = applyLine(account, amount);
            journal.insertEntry(transactionId, account.id(), command.currency(), change.version(), amount,
                    change.balanceMinor());
            entries.add(new PostedTransfer.Entry(account.id(), change.version(), amount, change.balanceMinor()));
        }

        String body = json.writeValueAsString(PostedTransfer.of(transactionId, kind, command, entries));
        outbox.insert(command.tenantId(), "transaction", transactionId.toString(), OutboxRepository.TRANSACTION_POSTED,
                body);
        return new Posted(transactionId, body);
    }
}

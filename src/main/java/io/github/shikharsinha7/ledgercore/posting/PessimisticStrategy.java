package io.github.shikharsinha7.ledgercore.posting;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

/**
 * The PESSIMISTIC strategy: lock both accounts, then check and post (docs/design.md, section 7).
 *
 * <p>One call is one READ COMMITTED transaction:
 * <ol>
 *   <li>bound every wait: {@code lock_timeout} 2 s, {@code statement_timeout} 5 s;</li>
 *   <li>refuse a transfer to the same account;</li>
 *   <li>lock both accounts, lowest id first;</li>
 *   <li>check the business rules on the locked rows, which nothing else can change until COMMIT;</li>
 *   <li>write the journal header, then for each account (lowest id first) change its balance relative to itself and
 *       write its entry;</li>
 *   <li>write the {@code transaction.posted} outbox event;</li>
 *   <li>COMMIT. The deferred triggers check here that the transaction has two entries that sum to zero.</li>
 * </ol>
 * A rejected transfer rolls back: nothing is written.
 */
@Component
public class PessimisticStrategy implements PostingStrategy {

    private final Transactions transactions;
    private final JdbcClient jdbc;
    private final AccountRepository accounts;
    private final JournalRepository journal;
    private final OutboxRepository outbox;
    private final JsonMapper json;

    public PessimisticStrategy(Transactions transactions, JdbcClient jdbc, AccountRepository accounts,
                               JournalRepository journal, OutboxRepository outbox, JsonMapper json) {
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.journal = journal;
        this.outbox = outbox;
        this.json = json;
    }

    @Override
    public PostingResult postOnce(TransferCommand command) {
        return transactions.readCommitted().execute(transaction -> {
            boundWaits();

            Optional<Problem> rejection = TransferRules.sameAccount(command);
            if (rejection.isPresent()) {
                return reject(transaction, rejection.get());
            }

            List<AccountRow> locked = accounts.lockInIdOrder(command.tenantId(),
                    List.of(command.fromAccountId(), command.toAccountId()));
            rejection = TransferRules.check(command, locked);
            if (rejection.isPresent()) {
                return reject(transaction, rejection.get());
            }

            return post(command, locked);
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

    private Rejected reject(TransactionStatus transaction, Problem problem) {
        transaction.setRollbackOnly();
        return new Rejected(problem.code(), json.writeValueAsString(problem));
    }

    /** The accounts are locked and the rules passed. {@code lockedAccounts} is in id order. */
    private Posted post(TransferCommand command, List<AccountRow> lockedAccounts) {
        AccountRow from = lockedAccounts.stream().filter(a -> a.id() == command.fromAccountId()).findFirst().orElseThrow();
        AccountRow to = lockedAccounts.stream().filter(a -> a.id() == command.toAccountId()).findFirst().orElseThrow();
        TransactionKind kind = TransactionKind.ofTransfer(from.allowNegative(), to.allowNegative());

        UUID transactionId = UUID.randomUUID();
        journal.insertTransaction(transactionId, command.tenantId(), kind, command.description());

        List<PostedTransfer.Entry> entries = new ArrayList<>();
        for (AccountRow account : lockedAccounts) {
            long amount = account.id() == from.id() ? -command.amountMinor() : command.amountMinor();
            BalanceChange change = accounts.postLine(account.id(), amount);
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

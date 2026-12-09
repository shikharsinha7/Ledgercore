package io.github.shikharsinha7.ledgercore.reversal;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ALREADY_REVERSED;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INSUFFICIENT_FUNDS;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.NOT_REVERSIBLE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.TRANSACTION_NOT_FOUND;

import io.github.shikharsinha7.ledgercore.domain.TransactionKind;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository.Header;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository.Line;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests.Outcome;
import io.github.shikharsinha7.ledgercore.posting.PostedTransaction;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.RequestKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reversals: a posted transaction is never changed (the journal is append-only), so it is undone by a new
 * {@code REVERSAL} transaction whose entries negate the original's, on the same accounts, linked to it by
 * {@code reverses_transaction_id}. A transaction is reversed at most once; a reversal is never reversed itself (to
 * redo the money movement, post it again).
 *
 * <p>A reversal moves money, so it obeys a transfer's rules: every account ACTIVE, and every customer it debits must
 * have the money available. If the receiver has spent it, the reversal is refused with {@code INSUFFICIENT_FUNDS}: a
 * business rule, stated in the README. (Real systems choose otherwise sometimes: let that account go negative and
 * chase the debt, or book the shortfall to a receivable. Out of scope here.)
 */
@Service
public class ReversalService {

    private final KeyedRequests requests;
    private final AccountRepository accounts;
    private final JournalRepository journal;
    private final OutboxRepository outbox;
    private final JsonMapper json;

    public ReversalService(KeyedRequests requests, AccountRepository accounts, JournalRepository journal,
                           OutboxRepository outbox, JsonMapper json) {
        this.requests = requests;
        this.accounts = accounts;
        this.journal = journal;
        this.outbox = outbox;
        this.json = json;
    }

    /**
     * <ol>
     *   <li>Find the original ({@code reversal_check}) and load its lines ({@code reversal_load}), without locks.</li>
     *   <li>Lock its accounts, lowest id first, as a transfer does.</li>
     *   <li>Already reversed? Then {@code 409 ALREADY_REVERSED}. Every reversal of this original locks these same
     *       accounts, so with them locked no other reversal of it can be running, and what this read sees is final.
     *       Asked before the funds rule on purpose: a second reversal should say it's a second reversal, even when
     *       the money has since been spent.</li>
     *   <li>The rules, on the locked rows. Every refusal so far wrote nothing, so it can be stored and committed.</li>
     *   <li>Insert the reversal header with {@code ON CONFLICT (reverses_transaction_id) DO NOTHING RETURNING id}:
     *       {@code UNIQUE (reverses_transaction_id)} is the last word on "at most one". If it returns no row, the
     *       answer is {@code ALREADY_REVERSED} too, without an error: a unique violation would abort the transaction
     *       (25P02) and the answer couldn't be stored.</li>
     *   <li>Per account in id order, the negated line and its entry; the {@code transaction.posted} event.</li>
     * </ol>
     */
    public PostingResult reverse(ReverseTransaction command) {
        return requests.run(command.keyed(), RequestKind.REVERSAL, () -> {
            Optional<Header> found = journal.findHeader(command.tenantId(), command.originalId());
            if (found.isEmpty()) {
                return Outcome.refused(TRANSACTION_NOT_FOUND, "transaction " + command.originalId() + " was not found");
            }
            if (found.get().kind() == TransactionKind.REVERSAL) {
                return Outcome.refused(NOT_REVERSIBLE, "transaction " + command.originalId()
                        + " is itself a reversal; to move the money again, post a new transfer");
            }
            List<Line> original = journal.lines(command.originalId());
            List<AccountRow> locked = accounts.lockInIdOrder(command.tenantId(),
                    original.stream().map(Line::accountId).toList());

            Optional<UUID> earlier = journal.reversalOf(command.originalId());
            if (earlier.isPresent()) {
                return alreadyReversed(command.originalId(), earlier.get());
            }
            Optional<Outcome> refusal = refusal(original, locked);
            if (refusal.isPresent()) {
                return refusal.get();
            }

            UUID reversalId = UUID.randomUUID();
            if (journal.insertReversal(reversalId, command.tenantId(), command.originalId(), command.description())
                    .isEmpty()) {
                return alreadyReversed(command.originalId(), journal.reversalOf(command.originalId()).orElseThrow());
            }
            return post(command, reversalId, original);
        });
    }

    /** The transfer rules, for the negated lines: accounts ACTIVE, and every customer debited can pay. */
    private static Optional<Outcome> refusal(List<Line> original, List<AccountRow> locked) {
        Map<Long, AccountRow> byId = locked.stream().collect(Collectors.toMap(AccountRow::id, Function.identity()));
        for (Line line : original) {
            AccountRow account = byId.get(line.accountId());
            if (!account.isActive()) {
                return Optional.of(Outcome.refused(ACCOUNT_NOT_ACTIVE,
                        "account " + account.id() + " is " + account.status()));
            }
        }
        for (Line line : original) {
            AccountRow account = byId.get(line.accountId());
            long debit = line.amountMinor();   // the reversal debits what the original credited
            if (debit > 0 && !account.allowNegative() && account.availableMinor() < debit) {
                return Optional.of(Outcome.refused(INSUFFICIENT_FUNDS, "account " + account.id() + " has "
                        + account.availableMinor() + " available; the reversal needs " + debit));
            }
        }
        return Optional.empty();
    }

    /** The header is written: now the lines, in account id order (the order {@code reversal_load} returned them). */
    private Outcome post(ReverseTransaction command, UUID reversalId, List<Line> original) {
        List<PostedTransaction.Entry> entries = new ArrayList<>();
        long moved = 0;
        for (Line line : original) {
            long amount = -line.amountMinor();
            BalanceChange change = accounts.postLine(line.accountId(), amount);
            journal.insertEntry(reversalId, line.accountId(), line.currency(), change.version(), amount,
                    change.balanceMinor());
            entries.add(new PostedTransaction.Entry(line.accountId(), change.version(), amount, change.balanceMinor()));
            moved += Math.max(amount, 0);
        }
        String body = json.writeValueAsString(PostedTransaction.ofReversal(reversalId, command.originalId(), moved,
                original.getFirst().currency(), command.description(), entries));
        outbox.insert(command.tenantId(), "transaction", reversalId.toString(), OutboxRepository.TRANSACTION_POSTED,
                body);
        return new Outcome.Done(201, reversalId, body);
    }

    private static Outcome alreadyReversed(UUID originalId, UUID reversalId) {
        return Outcome.refused(ALREADY_REVERSED, "transaction " + originalId + " was already reversed by " + reversalId);
    }
}

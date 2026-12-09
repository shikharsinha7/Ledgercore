package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.AMOUNT_EXCEEDS_HOLD;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.CURRENCY_MISMATCH;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.HOLD_EXPIRED;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.HOLD_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.HOLD_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INSUFFICIENT_FUNDS;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.SAME_ACCOUNT;

import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository.BalanceChange;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests.Outcome;
import io.github.shikharsinha7.ledgercore.posting.PostedTransaction;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.RequestKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Holds: reserve money now, decide later. A hold raises its account's {@code held_minor}, so the money stays in the
 * balance but can't be spent, and then ends exactly once: captured (charged), voided (released) or expired (released
 * by the sweeper after its deadline).
 *
 * <p>Each request runs through {@link KeyedRequests}: one transaction, the key claimed first, the answer stored with
 * it, retried like a transfer. Inside, the order is always the same: read the hold without a lock to learn its
 * account, lock the account, then change the hold only with a conditional update that matches an ACTIVE hold. That
 * conditional update decides every race between capture, void and expiry, and money moves (or {@code held_minor}
 * drops) only if it returned the hold.
 */
@Service
public class HoldService {

    private final KeyedRequests requests;
    private final AccountRepository accounts;
    private final HoldRepository holds;
    private final JournalRepository journal;
    private final OutboxRepository outbox;
    private final JsonMapper json;

    public HoldService(KeyedRequests requests, AccountRepository accounts, HoldRepository holds,
                       JournalRepository journal, OutboxRepository outbox, JsonMapper json) {
        this.requests = requests;
        this.accounts = accounts;
        this.holds = holds;
        this.journal = journal;
        this.outbox = outbox;
        this.json = json;
    }

    /**
     * Reserves money: lock the account, check it can cover the amount from what's available (balance minus what other
     * holds already reserve), raise {@code held_minor}, insert the ACTIVE hold, and write {@code hold.authorized}.
     * 201 with the hold.
     */
    public PostingResult authorize(AuthorizeHold command) {
        return requests.run(command.keyed(), RequestKind.HOLD_AUTHORIZE, () -> {
            List<AccountRow> locked = accounts.lockInIdOrder(command.tenantId(), List.of(command.accountId()));
            if (locked.isEmpty()) {
                return Outcome.refused(ACCOUNT_NOT_FOUND, "account " + command.accountId() + " was not found");
            }
            AccountRow account = locked.getFirst();
            Optional<Outcome> refusal = refusal(command, account);
            if (refusal.isPresent()) {
                return refusal.get();
            }

            holds.reserve(account.id(), command.amountMinor());
            HoldRow hold = holds.insert(UUID.randomUUID(), command.tenantId(), account.id(), command.currency(),
                    command.amountMinor(), command.expiresInSeconds());
            return done(command.tenantId(), 201, hold, OutboxRepository.HOLD_AUTHORIZED);
        });
    }

    /**
     * Charges a hold, all of it or part: moves the captured amount from the hold's account to another account, as a
     * {@code HOLD_CAPTURE} transaction linked to the hold, and ends the hold. A partial capture releases the whole hold,
     * so the rest is available again. 201 with the transaction.
     *
     * <ol>
     *   <li>Read the hold without a lock, to learn its account and amount, and check the request against it.</li>
     *   <li>Lock both accounts, lowest id first: the same order as a transfer, so a capture and a transfer can't
     *       deadlock. Both must be ACTIVE (a capture moves money), and the destination must hold the hold's currency.
     *       Every rule that can refuse runs here, before anything is written.</li>
     *   <li>Flip the hold to CAPTURED, only if it's still ACTIVE and before its deadline. This decides the race with a
     *       void or the sweeper; if it updates nothing, nothing else happens.</li>
     *   <li>Write the transaction and, per account in id order, its line and entry: on the hold's account one statement
     *       that releases the hold and debits the captured amount; on the destination a plain credit.</li>
     * </ol>
     */
    public PostingResult capture(CaptureHold command) {
        return requests.run(command.keyed(), RequestKind.HOLD_CAPTURE, () -> {
            Optional<HoldRow> found = holds.find(command.tenantId(), command.holdId());
            if (found.isEmpty()) {
                return Outcome.refused(HOLD_NOT_FOUND, "hold " + command.holdId() + " was not found");
            }
            HoldRow hold = found.get();
            long captured = command.amountMinor() != null ? command.amountMinor() : hold.amountMinor();
            if (captured > hold.amountMinor()) {
                return Outcome.refused(AMOUNT_EXCEEDS_HOLD, "hold " + hold.id() + " reserves " + hold.amountMinor()
                        + "; the capture asks for " + captured);
            }
            if (command.toAccountId() == hold.accountId()) {
                return Outcome.refused(SAME_ACCOUNT, "a hold can't be captured into the account it is on");
            }

            List<AccountRow> locked = accounts.lockInIdOrder(command.tenantId(),
                    List.of(hold.accountId(), command.toAccountId()));
            Optional<Outcome> refusal = captureRefusal(command, hold, locked);
            if (refusal.isPresent()) {
                return refusal.get();
            }

            if (holds.captureIfActive(command.tenantId(), hold.id(), captured).isEmpty()) {
                return notActiveOrExpired(command.tenantId(), hold.id());
            }
            return postCapture(command.tenantId(), hold, captured, locked);
        });
    }

    /**
     * Releases a hold without charging it. Works on a frozen account too, and on a hold past its deadline that the
     * sweeper hasn't reached: releasing reserved money moves no money, so it harms nobody. 200 with the hold, now
     * VOIDED.
     */
    public PostingResult voidHold(VoidHold command) {
        return requests.run(command.keyed(), RequestKind.HOLD_VOID, () -> {
            Optional<HoldRow> found = holds.find(command.tenantId(), command.holdId());
            if (found.isEmpty()) {
                return Outcome.refused(HOLD_NOT_FOUND, "hold " + command.holdId() + " was not found");
            }
            accounts.lockInIdOrder(command.tenantId(), List.of(found.get().accountId()));   // accounts before holds

            Optional<HoldRow> voided = holds.voidIfActive(command.holdId());
            if (voided.isEmpty()) {
                return notActive(command.tenantId(), command.holdId());
            }
            holds.release(voided.get().accountId(), voided.get().amountMinor());
            return done(command.tenantId(), 200, voided.get(), OutboxRepository.HOLD_VOIDED);
        });
    }

    /** The account rules for authorizing, checked on the locked row. */
    private static Optional<Outcome> refusal(AuthorizeHold command, AccountRow account) {
        if (!account.isActive()) {
            return Optional.of(Outcome.refused(ACCOUNT_NOT_ACTIVE,
                    "account " + account.id() + " is " + account.status()));
        }
        if (!account.currency().equals(command.currency())) {
            return Optional.of(Outcome.refused(CURRENCY_MISMATCH, "account " + account.id() + " holds "
                    + account.currency() + "; the hold is in " + command.currency()));
        }
        if (!account.allowNegative() && account.availableMinor() < command.amountMinor()) {
            return Optional.of(Outcome.refused(INSUFFICIENT_FUNDS, "account " + account.id() + " has "
                    + account.availableMinor() + " available; the hold needs " + command.amountMinor()));
        }
        return Optional.empty();
    }

    /** The account rules for a capture, checked on the locked rows. The hold's own account always exists. */
    private static Optional<Outcome> captureRefusal(CaptureHold command, HoldRow hold, List<AccountRow> locked) {
        Optional<AccountRow> to = locked.stream().filter(a -> a.id() == command.toAccountId()).findFirst();
        if (to.isEmpty()) {
            // The same words whether the id doesn't exist or belongs to another tenant: nothing leaks.
            return Optional.of(Outcome.refused(ACCOUNT_NOT_FOUND, "account " + command.toAccountId() + " was not found"));
        }
        for (AccountRow account : locked) {
            if (!account.isActive()) {
                return Optional.of(Outcome.refused(ACCOUNT_NOT_ACTIVE,
                        "account " + account.id() + " is " + account.status()));
            }
        }
        if (!to.get().currency().equals(hold.currency())) {
            return Optional.of(Outcome.refused(CURRENCY_MISMATCH, "account " + to.get().id() + " holds "
                    + to.get().currency() + "; the hold is in " + hold.currency()));
        }
        return Optional.empty();
    }

    /** The hold is CAPTURED now: write the money side. {@code locked} is in id order. */
    private Outcome postCapture(UUID tenantId, HoldRow hold, long captured, List<AccountRow> locked) {
        UUID transactionId = UUID.randomUUID();
        journal.insertCaptureTransaction(transactionId, tenantId, hold.id());

        List<PostedTransaction.Entry> entries = new ArrayList<>();
        for (AccountRow account : locked) {
            boolean source = account.id() == hold.accountId();
            long amount = source ? -captured : captured;
            BalanceChange change = source
                    ? holds.debitCapture(account.id(), hold.amountMinor(), captured)
                    : accounts.postLine(account.id(), captured);
            journal.insertEntry(transactionId, account.id(), hold.currency(), change.version(), amount,
                    change.balanceMinor());
            entries.add(new PostedTransaction.Entry(account.id(), change.version(), amount, change.balanceMinor()));
        }

        String body = json.writeValueAsString(
                PostedTransaction.ofCapture(transactionId, hold.id(), captured, hold.currency(), entries));
        outbox.insert(tenantId, "transaction", transactionId.toString(), OutboxRepository.TRANSACTION_POSTED, body);
        return new Outcome.Done(201, transactionId, body);
    }

    /**
     * A capture's flip updated nothing: the hold was resolved already, or its deadline has passed. Read under the
     * account lock (see {@link #notActive}), so the answer is final.
     */
    private Outcome notActiveOrExpired(UUID tenantId, UUID holdId) {
        HoldRow now = holds.find(tenantId, holdId).orElseThrow();
        if (!now.isActive()) {
            return Outcome.refused(HOLD_NOT_ACTIVE, "hold " + holdId + " is already " + now.status());
        }
        return Outcome.refused(HOLD_EXPIRED, "hold " + holdId + " expired at " + now.expiresAt());
    }

    /**
     * The conditional update found the hold no longer ACTIVE. The account is locked and every path that ends a hold
     * locks it first, so the status read now can't change under us: it's the final one.
     */
    private Outcome notActive(UUID tenantId, UUID holdId) {
        String status = holds.find(tenantId, holdId).orElseThrow().status();
        return Outcome.refused(HOLD_NOT_ACTIVE, "hold " + holdId + " is already " + status);
    }

    private Outcome done(UUID tenantId, int status, HoldRow hold, String eventType) {
        String body = json.writeValueAsString(HoldAnswer.of(hold));
        outbox.insert(tenantId, "hold", hold.id().toString(), eventType, body);
        return new Outcome.Done(status, hold.id(), body);
    }
}

package io.github.shikharsinha7.ledgercore.holds;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.CURRENCY_MISMATCH;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.HOLD_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.HOLD_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INSUFFICIENT_FUNDS;

import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRow;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests;
import io.github.shikharsinha7.ledgercore.posting.KeyedRequests.Outcome;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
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
    private final OutboxRepository outbox;
    private final JsonMapper json;

    public HoldService(KeyedRequests requests, AccountRepository accounts, HoldRepository holds, OutboxRepository outbox,
                       JsonMapper json) {
        this.requests = requests;
        this.accounts = accounts;
        this.holds = holds;
        this.outbox = outbox;
        this.json = json;
    }

    /**
     * Reserves money: lock the account, check it can cover the amount from what's available (balance minus what other
     * holds already reserve), raise {@code held_minor}, insert the ACTIVE hold, and write {@code hold.authorized}.
     * 201 with the hold.
     */
    public PostingResult authorize(AuthorizeHold command) {
        return requests.run(command.keyed(), "hold authorize", () -> {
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
     * Releases a hold without charging it. Works on a frozen account too, and on a hold past its deadline that the
     * sweeper hasn't reached: releasing reserved money moves no money, so it harms nobody. 200 with the hold, now
     * VOIDED.
     */
    public PostingResult voidHold(VoidHold command) {
        return requests.run(command.keyed(), "hold void", () -> {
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

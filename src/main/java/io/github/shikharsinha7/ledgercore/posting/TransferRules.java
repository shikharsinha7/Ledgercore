package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_ACTIVE;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.ACCOUNT_NOT_FOUND;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.CURRENCY_MISMATCH;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INSUFFICIENT_FUNDS;
import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.SAME_ACCOUNT;

import io.github.shikharsinha7.ledgercore.domain.Problem;
import java.util.List;
import java.util.Optional;

/**
 * The business rules a transfer must pass. Plain functions over values the strategy already read, with no database
 * access, so they read top to bottom and are unit-tested without Docker. When several rules fail, the first one in
 * the order below is reported.
 */
final class TransferRules {

    private TransferRules() {
    }

    /** Checked before any account is locked: there's nothing to look up. */
    static Optional<Problem> sameAccount(TransferCommand command) {
        if (command.fromAccountId() == command.toAccountId()) {
            return Optional.of(new Problem(SAME_ACCOUNT, "the source and destination are the same account"));
        }
        return Optional.empty();
    }

    /**
     * Checked on the locked rows, so nothing can change between the check and the update: both accounts exist (for
     * this tenant), both are ACTIVE, both hold the transfer's currency, and the source has enough available money.
     * System accounts may go negative, so they skip the funds check.
     */
    static Optional<Problem> check(TransferCommand command, List<AccountRow> lockedAccounts) {
        AccountRow from = find(lockedAccounts, command.fromAccountId());
        AccountRow to = find(lockedAccounts, command.toAccountId());
        if (from == null || to == null) {
            long missing = from == null ? command.fromAccountId() : command.toAccountId();
            // The same words whether the id doesn't exist or belongs to another tenant: nothing leaks.
            return Optional.of(new Problem(ACCOUNT_NOT_FOUND, "account " + missing + " was not found"));
        }
        for (AccountRow account : List.of(from, to)) {
            if (!account.isActive()) {
                return Optional.of(new Problem(ACCOUNT_NOT_ACTIVE, "account " + account.id() + " is " + account.status()));
            }
        }
        for (AccountRow account : List.of(from, to)) {
            if (!account.currency().equals(command.currency())) {
                return Optional.of(new Problem(CURRENCY_MISMATCH, "account " + account.id() + " holds "
                        + account.currency() + "; the transfer is in " + command.currency()));
            }
        }
        if (!from.allowNegative() && from.availableMinor() < command.amountMinor()) {
            return Optional.of(new Problem(INSUFFICIENT_FUNDS, "account " + from.id() + " has " + from.availableMinor()
                    + " available; the transfer needs " + command.amountMinor()));
        }
        return Optional.empty();
    }

    private static AccountRow find(List<AccountRow> accounts, long id) {
        return accounts.stream().filter(account -> account.id() == id).findFirst().orElse(null);
    }
}

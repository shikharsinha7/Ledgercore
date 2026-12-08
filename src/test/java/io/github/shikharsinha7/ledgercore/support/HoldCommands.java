package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.holds.AuthorizeHold;
import io.github.shikharsinha7.ledgercore.holds.VoidHold;
import java.util.UUID;

/** Builds hold commands for tests. Without an explicit key, each command gets a fresh one, so it's a new request. */
public final class HoldCommands {

    /** One hour, the expiry tests use unless they need another. */
    public static final long ONE_HOUR = 3_600;

    private HoldCommands() {
    }

    /** A new request (fresh key) to reserve this much in INR for an hour. */
    public static AuthorizeHold authorize(UUID tenant, long account, long amountMinor) {
        return authorize(tenant, TransferCommands.newKey(), account, amountMinor);
    }

    /** A request with this key: send it twice to retry it. */
    public static AuthorizeHold authorize(UUID tenant, String key, long account, long amountMinor) {
        return new AuthorizeHold(tenant, key, account, amountMinor, LedgerFixtures.INR, ONE_HOUR);
    }

    public static VoidHold voidHold(UUID tenant, UUID holdId) {
        return new VoidHold(tenant, TransferCommands.newKey(), holdId);
    }
}

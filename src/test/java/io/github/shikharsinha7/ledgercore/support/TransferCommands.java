package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.posting.RequestHasher;
import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.UUID;

/**
 * Builds transfer commands for tests, the way the API does: a request hash computed by {@link RequestHasher} from the
 * same values. Without an explicit key, each command gets a fresh random one, so it's a new request.
 */
public final class TransferCommands {

    private TransferCommands() {
    }

    /** A new request (fresh key), in INR. */
    public static TransferCommand transfer(UUID tenant, long from, long to, long amountMinor) {
        return transfer(tenant, newKey(), from, to, amountMinor, LedgerFixtures.INR, null);
    }

    /** A new request (fresh key) in this currency. */
    public static TransferCommand transfer(UUID tenant, long from, long to, long amountMinor, String currency) {
        return transfer(tenant, newKey(), from, to, amountMinor, currency, null);
    }

    /** A request with this key, in INR: send it twice to retry it. */
    public static TransferCommand transfer(UUID tenant, String key, long from, long to, long amountMinor) {
        return transfer(tenant, key, from, to, amountMinor, LedgerFixtures.INR, null);
    }

    public static TransferCommand transfer(UUID tenant, String key, long from, long to, long amountMinor,
                                           String currency, String description) {
        byte[] hash = RequestHasher.transfer(from, to, amountMinor, currency, description);
        return new TransferCommand(tenant, key, hash, from, to, amountMinor, currency, description);
    }

    public static String newKey() {
        return UUID.randomUUID().toString();
    }
}

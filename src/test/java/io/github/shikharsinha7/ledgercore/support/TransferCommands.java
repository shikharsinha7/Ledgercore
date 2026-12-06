package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.posting.TransferCommand;
import java.util.UUID;

/** Builds transfer commands for tests, in INR. */
public final class TransferCommands {

    private TransferCommands() {
    }

    public static TransferCommand transfer(UUID tenant, long from, long to, long amountMinor) {
        return transfer(tenant, from, to, amountMinor, LedgerFixtures.INR);
    }

    public static TransferCommand transfer(UUID tenant, long from, long to, long amountMinor, String currency) {
        return new TransferCommand(tenant, from, to, amountMinor, currency, null);
    }
}

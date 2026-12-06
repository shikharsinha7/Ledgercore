package io.github.shikharsinha7.ledgercore.posting;

/**
 * An {@code accounts} row as the posting code reads it. Column names map to components (allow_negative →
 * allowNegative), so {@code JdbcClient} can build it directly.
 *
 * @param allowNegative true only for system accounts (funding, fees): they may go below zero
 * @param status        ACTIVE, FROZEN or CLOSED
 */
public record AccountRow(long id, String currency, boolean allowNegative, long balanceMinor, long heldMinor,
                         long version, String status) {

    /** Money that can be spent now: the balance minus what holds have reserved. */
    public long availableMinor() {
        return balanceMinor - heldMinor;
    }

    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}

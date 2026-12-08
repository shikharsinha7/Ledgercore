package io.github.shikharsinha7.ledgercore.holds;

import java.util.UUID;

/** A hold the sweeper may expire: enough to lock its account the way every path does. */
public record ExpiryCandidate(UUID id, UUID tenantId, long accountId) {
}

package io.github.shikharsinha7.ledgercore.posting;

import java.util.UUID;

/**
 * Who sent a money-moving request and how to recognise it again: what {@link KeySteps} needs, whatever the request
 * does.
 *
 * @param endpoint    the endpoint as stored in {@code idempotency_records.endpoint}, for example
 *                    {@code POST /v1/holds/{id}/capture} (the template, not the path with the id in it)
 * @param requestHash SHA-256 of the request ({@link RequestHasher}), which does include the id from the path
 */
public record KeyedRequest(UUID tenantId, String idempotencyKey, String endpoint, byte[] requestHash) {
}

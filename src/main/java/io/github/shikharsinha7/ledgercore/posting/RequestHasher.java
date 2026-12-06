package io.github.shikharsinha7.ledgercore.posting;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;

/**
 * The fingerprint stored with an idempotency key: SHA-256 over {@code METHOD + " " + path + "\n" + canonical JSON}.
 *
 * <p>Canonical JSON is the parsed request written back out in one fixed form: keys sorted, no whitespace, numbers as
 * plain integers, absent and {@code null} fields left out. Two bodies that mean the same thing get the same hash, and
 * any change in meaning changes it. The API makes this true by accepting exactly one spelling of each value (it
 * refuses unknown fields and numbers sent as strings), so the parsed values are the whole meaning of the request.
 */
public final class RequestHasher {

    /** The endpoint of {@code POST /v1/transfers}, as stored in {@code idempotency_records.endpoint}. */
    public static final String TRANSFERS = "POST /v1/transfers";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private RequestHasher() {
    }

    /** The hash of a {@code POST /v1/transfers} request with these values. {@code description} may be null. */
    public static byte[] transfer(long fromAccountId, long toAccountId, long amountMinor, String currency,
                                  String description) {
        Map<String, Object> fields = new TreeMap<>();
        fields.put("from_account_id", fromAccountId);
        fields.put("to_account_id", toAccountId);
        fields.put("amount_minor", amountMinor);
        fields.put("currency", currency);
        fields.put("description", description);
        return hash(TRANSFERS, fields);
    }

    /** @param endpoint method and path, for example {@code POST /v1/transfers} */
    public static byte[] hash(String endpoint, Map<String, ?> fields) {
        String input = endpoint + "\n" + canonicalJson(fields);
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }

    /** Keys sorted (a TreeMap iterates in key order), null values dropped, no whitespace. */
    static String canonicalJson(Map<String, ?> fields) {
        Map<String, Object> sorted = new TreeMap<>();
        fields.forEach((key, value) -> {
            if (value != null) {
                sorted.put(key, value);
            }
        });
        return JSON.writeValueAsString(sorted);
    }
}

package io.github.shikharsinha7.ledgercore.posting;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The request hash: same meaning, same hash; any change in meaning, a different hash. */
class RequestHasherTest {

    @Test
    void canonicalJsonSortsKeysDropsNullsAndHasNoWhitespace() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("to_account_id", 3L);
        fields.put("description", null);
        fields.put("amount_minor", 30_000L);
        fields.put("currency", "INR");
        fields.put("from_account_id", 2L);

        assertThat(RequestHasher.canonicalJson(fields))
                .isEqualTo("{\"amount_minor\":30000,\"currency\":\"INR\",\"from_account_id\":2,\"to_account_id\":3}");
    }

    /**
     * Pins the exact definition, SHA-256 over "POST /v1/transfers\n" plus the canonical JSON. The expected values were
     * computed outside Java (Python's hashlib) from those exact bytes.
     */
    @Test
    void matchesAHashComputedIndependently() {
        assertThat(hex(RequestHasher.transfer(2, 3, 30_000, "INR", "rent")))
                .isEqualTo("92382c8d0dd61df609fa23ffd915c531585a551df4ecdd414a67bc272ec49ea7");
        assertThat(hex(RequestHasher.transfer(2, 3, 30_000, "INR", null)))
                .isEqualTo("00d2bc4aec3a2b3162a552ffe426e07a0a8abf6c650fdaff0dfbde20023e5b60");
    }

    @Test
    void theOrderFieldsArriveInDoesNotMatter() {
        Map<String, Object> oneOrder = new LinkedHashMap<>();
        oneOrder.put("a", 1L);
        oneOrder.put("b", "x");
        Map<String, Object> otherOrder = new LinkedHashMap<>();
        otherOrder.put("b", "x");
        otherOrder.put("a", 1L);

        assertThat(RequestHasher.hash("POST /x", oneOrder)).isEqualTo(RequestHasher.hash("POST /x", otherOrder));
    }

    @Test
    void anyChangeInMeaningChangesTheHash() {
        byte[] original = RequestHasher.transfer(2, 3, 30_000, "INR", "rent");

        assertThat(RequestHasher.transfer(2, 3, 30_001, "INR", "rent")).isNotEqualTo(original);
        assertThat(RequestHasher.transfer(3, 2, 30_000, "INR", "rent")).isNotEqualTo(original);
        assertThat(RequestHasher.transfer(2, 4, 30_000, "INR", "rent")).isNotEqualTo(original);
        assertThat(RequestHasher.transfer(2, 3, 30_000, "USD", "rent")).isNotEqualTo(original);
        assertThat(RequestHasher.transfer(2, 3, 30_000, "INR", "Rent")).isNotEqualTo(original);
        assertThat(RequestHasher.transfer(2, 3, 30_000, "INR", null)).isNotEqualTo(original);
    }

    @Test
    void theEndpointIsPartOfTheHash() {
        Map<String, Object> fields = Map.of("amount_minor", 100L);

        assertThat(RequestHasher.hash("POST /v1/transfers", fields))
                .isNotEqualTo(RequestHasher.hash("POST /v1/holds", fields));
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}

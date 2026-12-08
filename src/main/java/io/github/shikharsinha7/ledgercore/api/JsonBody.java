package io.github.shikharsinha7.ledgercore.api;

import static io.github.shikharsinha7.ledgercore.domain.ErrorCode.INVALID_REQUEST;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strict reading of a JSON request body: exactly one object, no repeated keys, nothing after it, and only the fields
 * the endpoint knows. Each value must be of exactly one JSON type: an id or amount must be a JSON integer, not
 * {@code "100"} or {@code 100.0}.
 *
 * <p>Why so strict: the idempotency hash is computed from the parsed values. If several spellings of a request were
 * accepted, or an unknown field ignored, "same meaning" and "same hash" could drift apart. Accepting one spelling
 * keeps them the same thing.
 */
final class JsonBody {

    /** Jackson 3 already refuses trailing content by default; duplicate keys need switching on. */
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private final JsonNode object;

    private JsonBody(JsonNode object) {
        this.object = object;
    }

    /** Parses the body and refuses any field not in {@code knownFields}. */
    static JsonBody parse(String body, Set<String> knownFields) {
        if (body == null || body.isBlank()) {
            throw new ApiException(INVALID_REQUEST, "the body must be a JSON object");
        }
        JsonNode parsed;
        try {
            parsed = STRICT.readTree(body);
        } catch (JacksonException e) {
            throw new ApiException(INVALID_REQUEST, "the body is not valid JSON: " + e.getOriginalMessage());
        }
        if (parsed == null || !parsed.isObject()) {
            throw new ApiException(INVALID_REQUEST, "the body must be a JSON object");
        }
        for (String field : parsed.propertyNames()) {
            if (!knownFields.contains(field)) {
                throw new ApiException(INVALID_REQUEST, "unknown field \"" + field + "\"");
            }
        }
        return new JsonBody(parsed);
    }

    /** True when the field is present and not {@code null}. */
    boolean has(String field) {
        JsonNode value = object.get(field);
        return value != null && !value.isNull();
    }

    /** A required JSON integer that fits a {@code long}. Anything else is refused with {@code code}. */
    long requiredLong(String field, ErrorCode code, String rule) {
        JsonNode value = object.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new ApiException(code, field + " must be " + rule);
        }
        return value.longValue();
    }

    /** A required JSON string. */
    String requiredString(String field, String rule) {
        String value = optionalString(field, rule);
        if (value == null) {
            throw new ApiException(INVALID_REQUEST, field + " must be " + rule);
        }
        return value;
    }

    /** A JSON string, or null when the field is absent or {@code null}. */
    String optionalString(String field, String rule) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new ApiException(INVALID_REQUEST, field + " must be " + rule);
        }
        return value.stringValue();
    }

    /** A JSON boolean, or {@code absent} when the field is absent or {@code null}. */
    boolean optionalBoolean(String field, boolean absent) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            return absent;
        }
        if (!value.isBoolean()) {
            throw new ApiException(INVALID_REQUEST, field + " must be true or false");
        }
        return value.booleanValue();
    }
}

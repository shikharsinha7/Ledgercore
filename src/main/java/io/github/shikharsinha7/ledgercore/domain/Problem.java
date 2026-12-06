package io.github.shikharsinha7.ledgercore.domain;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * An error, in the shape of RFC 9457 ({@code application/problem+json}) plus a {@code code} field:
 *
 * <pre>
 * {"type":"about:blank","title":"Unprocessable Content","status":422,
 *  "detail":"account 2 has 500 available; the transfer needs 800","code":"INSUFFICIENT_FUNDS"}
 * </pre>
 *
 * <p>{@code type} is {@code about:blank}, which RFC 9457 defines as "nothing more than the HTTP status", so
 * {@code title} is the status's standard phrase. Clients branch on {@code code}; {@code detail} is for humans.
 */
@JsonPropertyOrder({"type", "title", "status", "detail", "code"})
public record Problem(@JsonProperty("code") ErrorCode code, @JsonProperty("detail") String detail) {

    @JsonProperty("type")
    public String type() {
        return "about:blank";
    }

    @JsonProperty("title")
    public String title() {
        return switch (status()) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            case 422 -> "Unprocessable Content";
            case 500 -> "Internal Server Error";
            case 503 -> "Service Unavailable";
            default -> throw new IllegalStateException("no title for HTTP status " + status());
        };
    }

    @JsonProperty("status")
    public int status() {
        return code.httpStatus();
    }
}

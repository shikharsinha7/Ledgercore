package io.github.shikharsinha7.ledgercore.webhooks;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The signature on every webhook delivery: {@code X-Ledger-Signature: t=<unix seconds>,v1=<hex>}, where the hex is
 * HMAC-SHA256 with the endpoint's secret over {@code t + "." + body}.
 *
 * <ul>
 *   <li>The HMAC proves the sender knows the secret and that the body wasn't changed on the way.</li>
 *   <li>The timestamp is inside the signed text, so a receiver can refuse old requests (a replay of a captured one)
 *       and nobody can change {@code t} without breaking the signature.</li>
 * </ul>
 *
 * {@link #verify} is what a receiver runs; the tests use it, and it documents the receiving side.
 */
public final class Signer {

    public static final String HEADER = "X-Ledger-Signature";

    private Signer() {
    }

    /** The header value for this body, signed at {@code unixSeconds}. */
    public static String header(String secret, long unixSeconds, String body) {
        return "t=" + unixSeconds + ",v1=" + hmacHex(secret, unixSeconds + "." + body);
    }

    /**
     * A receiver's check: the header is well formed, its timestamp is within {@code toleranceSeconds} of
     * {@code nowSeconds}, and its signature matches. The comparison takes the same time however many characters
     * match, so timing gives nothing away.
     */
    public static boolean verify(String header, String secret, String body, long nowSeconds, long toleranceSeconds) {
        if (header == null) {
            return false;
        }
        Long timestamp = null;
        String signature = null;
        for (String part : header.split(",")) {
            if (part.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(part.substring(2));
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (part.startsWith("v1=")) {
                signature = part.substring(3);
            }
        }
        if (timestamp == null || signature == null || Math.abs(nowSeconds - timestamp) > toleranceSeconds) {
            return false;
        }
        byte[] expected = hmacHex(secret, timestamp + "." + body).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hmacHex(String secret, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is always available in the JDK", e);
        }
    }
}

package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SignerTest {

    private static final String SECRET = "whsec_test";
    private static final String BODY = "{\"event_id\":\"e1\"}";

    /** The expected value was computed outside Java: Python's hmac module, HMAC-SHA256("whsec_test", t + "." + body). */
    @Test
    void theSignatureIsHmacSha256OverTheTimestampADotAndTheBody() {
        assertThat(Signer.header(SECRET, 1_700_000_000L, BODY))
                .isEqualTo("t=1700000000,v1=8a9b910184f1d9ed3590e106c991e230a182f3b9356c7c1ed91c013d17ed0775");
    }

    @Test
    void aReceiverAcceptsAFreshSignatureMadeWithItsSecret() {
        String header = Signer.header(SECRET, 1_000, BODY);
        assertThat(Signer.verify(header, SECRET, BODY, 1_000 + 299, 300)).isTrue();
    }

    @Test
    void aChangedBodyTheWrongSecretOrAnOldTimestampIsRefused() {
        String header = Signer.header(SECRET, 1_000, BODY);
        assertThat(Signer.verify(header, SECRET, BODY.replace("e1", "e2"), 1_000, 300)).isFalse();
        assertThat(Signer.verify(header, "whsec_other", BODY, 1_000, 300)).isFalse();
        assertThat(Signer.verify(header, SECRET, BODY, 1_000 + 301, 300)).isFalse();   // a replay, 5 minutes later
        assertThat(Signer.verify(header, SECRET, BODY, 1_000 - 301, 300)).isFalse();   // from the future
    }

    /** Moving the timestamp forward to get past the age check breaks the signature: t is part of what's signed. */
    @Test
    void aTimestampChangedByHandBreaksTheSignature() {
        String header = Signer.header(SECRET, 1_000, BODY);
        String moved = header.replace("t=1000", "t=5000");
        assertThat(Signer.verify(moved, SECRET, BODY, 5_000, 300)).isFalse();
    }

    @Test
    void aMalformedHeaderIsRefused() {
        assertThat(Signer.verify(null, SECRET, BODY, 1_000, 300)).isFalse();
        assertThat(Signer.verify("v1=abc", SECRET, BODY, 1_000, 300)).isFalse();
        assertThat(Signer.verify("t=abc,v1=abc", SECRET, BODY, 1_000, 300)).isFalse();
        assertThat(Signer.verify("t=1000", SECRET, BODY, 1_000, 300)).isFalse();
    }
}
